package fr.pmietlicki.nonetchat

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/** Main thread only. A torch request never opens a camera or asks for permission. */
internal class SosSignalsPlugin : FlutterPlugin, ActivityAware {
    private val handler = Handler(Looper.getMainLooper())
    private var channel: MethodChannel? = null
    private var activity: Activity? = null
    private var owner: Light? = null
    private var soundChannel: MethodChannel? = null
    private var sound: Whistle? = null
    private var shortcutChannel: MethodChannel? = null

    private fun visible(host: Activity) = activity === host &&
        host.hasWindowFocus() && !host.isFinishing && !host.isDestroyed &&
        (host as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    private fun unlocked(host: MainActivity) = visible(host) &&
        host.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    fun windowReady(host: MainActivity) {
        if (unlocked(host) && whistleShortcut.pending(host.lockWindowIdentity)) {
            shortcutChannel?.invokeMethod("available", null)
        }
    }

    private fun claimShortcut(call: MethodCall, result: MethodChannel.Result) {
        if (call.method != "claim") return result.notImplemented()
        val host = activity as? MainActivity
        result.success(if (host == null || !unlocked(host)) null
            else whistleShortcut.claim(host.lockWindowIdentity))
    }

    private inner class Whistle(val token: String, val host: Activity, audio: AudioManager) {
        val player = SosWhistlePlayer(AndroidAlarmVolume(audio))
        private var retired = false

        fun close(): Boolean {
            retired = true
            if (!player.close()) return false
            if (sound === this) sound = null
            return true
        }

        fun lost() {
            val notify = !retired
            close()
            if (notify) soundChannel?.invokeMethod("lost", token)
        }
    }

    private fun whistle(call: MethodCall, result: MethodChannel.Result) {
        val args = call.arguments as? Map<*, *> ?: return result.success(null)
        val token = args["owner"] as? String
        if (token == null || !TOKEN.matches(token)) return result.success(null)
        val current = sound
        if (call.method == "close") {
            result.success(current == null || current.token != token || current.close())
            return
        }
        val host = activity
        val pcm = args["pcm"] as? ByteArray
        if (call.method != "open" || current != null || owner != null ||
            host == null || pcm == null || !visible(host)) return result.success(null)
        val shortcut = args["shortcut"]
        if (host is MainActivity) {
            if ((shortcut != null && !unlocked(host)) ||
                !whistleShortcut.admit(host.lockWindowIdentity, shortcut)) return result.success(null)
        } else if (shortcut != null) return result.success(null)
        val audio = host.getSystemService(AudioManager::class.java) ?: return result.success(null)
        val signal = Whistle(token, host, audio)
        sound = signal
        val confirmed = try {
            signal.player.start(pcm) { sound === signal && visible(host) }
        } catch (_: Exception) {
            signal.close()
            return result.success(null)
        }
        result.success(if (confirmed) "maximum" else "limited")
    }

    private inner class Light(
        val token: String,
        val host: Activity,
        val manager: CameraManager,
        val id: String,
        opening: MethodChannel.Result,
    ) : CameraManager.TorchCallback() {
        var pending: MethodChannel.Result? = opening
        var probing = true
        var lit = false
        var retired = false
        val timeout = Runnable { if (owner === this && pending != null) close() }

        fun visible() = owner === this && !retired && visible(host)

        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId != id || owner !== this) return
            if (probing) {
                // The first callback reports the existing state. Do not take
                // over a torch already switched on by the user or another app.
                if (enabled || !visible()) { close(); return }
                probing = false
                write(true)
            } else if (enabled != lit) {
                // Another writer changed it. We no longer own this light.
                lit = false
                lost()
            } else if (!visible()) {
                close()
            } else {
                reply(true)
            }
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId != id || owner !== this) return
            // CameraManager turns it off before delivering this callback.
            lit = false
            lost()
        }

        fun lost() {
            val notify = !retired && pending == null
            close()
            if (notify) channel?.invokeMethod("lost", token)
        }

        fun reply(ok: Boolean) {
            handler.removeCallbacks(timeout)
            val original = pending
            pending = null
            original?.success(ok)
        }

        fun write(enabled: Boolean) {
            if (!visible()) { close(); return }
            try {
                manager.setTorchMode(id, enabled)
                lit = enabled
                // Wait for the matching hardware state before timing a pulse.
                handler.removeCallbacks(timeout)
                handler.postDelayed(timeout, CALLBACK_TIMEOUT_MS)
            } catch (_: Exception) {
                close()
            }
        }

        fun close(): Boolean {
            retired = true
            reply(false)
            return try {
                if (lit) {
                    manager.setTorchMode(id, false)
                    lit = false
                }
                manager.unregisterTorchCallback(this)
                if (owner === this) owner = null
                true
            } catch (_: Exception) {
                // Leave the original reservation intact so Stop can retry.
                false
            }
        }
    }

    private fun receive(call: MethodCall, result: MethodChannel.Result) {
        val args = call.arguments as? Map<*, *> ?: return result.success(false)
        val token = args["owner"] as? String
        if (token == null || !TOKEN.matches(token)) { result.success(false); return }
        val current = owner
        if (call.method == "close") {
            result.success(current == null || current.token != token || current.close())
            return
        }
        val enabled = args["enabled"] as? Boolean
        if (enabled == null) { result.success(false); return }
        if (call.method == "set") {
            if (current == null || current.token != token || current.pending != null ||
                current.lit == enabled || current.retired) {
                result.success(false)
                return
            }
            current.pending = result
            current.write(enabled)
            return
        }
        val host = activity
        if (call.method != "open" || !enabled || current != null || sound != null || host == null) {
            result.success(false)
            return
        }
        try {
            val manager = host.getSystemService(CameraManager::class.java)
            val id = manager?.cameraIdList?.firstOrNull {
                val info = manager.getCameraCharacteristics(it)
                info[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK &&
                    info[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true
            }
            if (manager == null || id == null) { result.success(false); return }
            val light = Light(token, host, manager, id, result)
            owner = light
            if (!light.visible()) { owner = null; result.success(false); return }
            handler.postDelayed(light.timeout, CALLBACK_TIMEOUT_MS)
            manager.registerTorchCallback(light, handler)
        } catch (_: Exception) {
            owner?.let { it.close() } ?: result.success(false)
        }
    }

    fun windowLost(host: Activity) {
        if (host is MainActivity && activity === host) {
            // Only the normal unlock prompt may borrow focus before claim.
            // A stop, detachment or loss after claim always ends the launch.
            val id = host.lockWindowIdentity
            whistleShortcut.lostFocus(id, whistleShortcut.pending(id) && appScreenLockEnabled(host))
        }
        owner?.takeIf { it.host === host }?.lost()
        sound?.takeIf { it.host === host }?.lost()
    }

    fun retire() {
        (activity as? MainActivity)?.let { whistleShortcut.stop(it.lockWindowIdentity) }
        owner?.close()
        sound?.close()
    }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = MethodChannel(binding.binaryMessenger, "com.nonetchat/sos_torch").also {
            it.setMethodCallHandler(::receive)
        }
        shortcutChannel = MethodChannel(binding.binaryMessenger, "com.nonetchat/whistle_shortcut").also {
            it.setMethodCallHandler(::claimShortcut)
        }
        soundChannel = MethodChannel(binding.binaryMessenger, "com.nonetchat/sos_whistle").also {
            it.setMethodCallHandler(::whistle)
        }
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) { activity = binding.activity }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        onAttachedToActivity(binding)
    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()
    override fun onDetachedFromActivity() {
        (activity as? MainActivity)?.let { whistleShortcut.stop(it.lockWindowIdentity) }
        activity = null
        owner?.lost()
        sound?.lost()
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
        soundChannel?.setMethodCallHandler(null)
        soundChannel = null
        shortcutChannel?.setMethodCallHandler(null)
        shortcutChannel = null
        retire()
    }

    companion object {
        private val TOKEN = Regex("[A-Za-z0-9_-]{24}")
        // Bound a missing initial state or write acknowledgement, never a
        // permission dialog. A timeout falls back to an explicit screen choice.
        private const val CALLBACK_TIMEOUT_MS = 3000L
    }
}

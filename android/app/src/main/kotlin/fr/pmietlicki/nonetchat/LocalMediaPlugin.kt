package fr.pmietlicki.nonetchat

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import fr.pmietlicki.nonetchat.monitor.RecordingPurposeAuthority
import fr.pmietlicki.nonetchat.monitor.SelectedRecordingProgram
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/** Engine-local foreground indicator bridge. None of its methods capture
 * media. The sole caller is the already-authorized local resource owner. */
class LocalMediaPlugin : FlutterPlugin, ActivityAware {
    private lateinit var context: Context
    private var channel: MethodChannel? = null
    private var messenger: BinaryMessenger? = null
    private var receivedPurpose: ReceivedRecordingPurpose? = null
    private var activity: Activity? = null
    private var normalMode = false
    private var claim: LocalMediaOwnership.Claim? = null
    private var presentation: MethodChannel.Result? = null
    private var service: LocalMediaService? = null
    private var title = ""
    private var body = ""
    private var stop = ""
    private var stopping = ""
    private var recordingBody = ""
    private var generation = 0
    private class RecordingPresentation(val owner: LocalMediaOwnership.Claim,
        val token: String, val on: Boolean, val kind: LocalMediaOwnership.RecordingKind)
    private var recordingPresentation: RecordingPresentation? = null
    private val handler = Handler(Looper.getMainLooper())
    private val readback = LocalNotificationReadback(
        { SystemClock.elapsedRealtime() },
        { delay, task -> handler.postDelayed(task, delay); Unit },
        { task -> handler.removeCallbacks(task) },
    )
    private val ownership = LocalMediaOwnership(
        { SystemClock.elapsedRealtime() },
        { normalMode && DiscoverySettings(context).eligible },
        { visible() },
    )
    companion object {
        internal var bound: LocalMediaPlugin? = null
        private const val PURPOSE = "fr.pmietlicki.nonetchat.MEDIA_PURPOSE"
        private const val RECORDING = "fr.pmietlicki.nonetchat.RECORDING_PURPOSE"
        private const val RECORDING_KIND = "fr.pmietlicki.nonetchat.RECORDING_KIND"
        internal fun forMessenger(value: BinaryMessenger): LocalMediaPlugin? =
            bound?.takeIf { it.messenger === value && it.channel != null }
    }

    private fun visible(): Boolean {
        val host = activity ?: return false
        return !host.isFinishing && !host.isDestroyed &&
            (host as? LifecycleOwner)?.lifecycle?.currentState
                ?.isAtLeast(Lifecycle.State.RESUMED) == true
    }
    private fun manager() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun notificationsAllowed(): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 26 ||
                manager().getNotificationChannel(LocalMediaService.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE)
    private fun microphoneAllowed(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun cameraAllowed(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun capturePermissions(owned: LocalMediaOwnership.Claim): Boolean =
        owned.role != LocalMediaOwnership.Role.MONITOR ||
            (microphoneAllowed() && (!owned.camera || cameraAllowed()))

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        messenger = binding.binaryMessenger
        generation++
        // An uncertain old engine's capture may keep its indicator. Keep the
        // rest of the new application usable; it cannot adopt that media owner.
        if (bound == null) bound = this
        channel = MethodChannel(binding.binaryMessenger, "fr.pmietlicki.nonetchat/local_media").also {
            it.setMethodCallHandler { call, result ->
                try { handle(call, result) }
                catch (_: Exception) { result.error("UNAVAILABLE", "Local media indicator unavailable", null) }
            }
        }
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "recordingCapabilities" -> result.success(2)
            "present" -> {
                check(bound === this && claim == null && visible() && notificationsAllowed())
                val role = when (call.argument<String>("role")) {
                    "monitor" -> LocalMediaOwnership.Role.MONITOR
                    "listener" -> LocalMediaOwnership.Role.LISTENER
                    else -> throw IllegalArgumentException("Invalid media role")
                }
                check(role != LocalMediaOwnership.Role.MONITOR || microphoneAllowed())
                val camera = call.argument<Boolean>("camera") == true
                check(!camera || (role == LocalMediaOwnership.Role.MONITOR && cameraAllowed()))
                fun label(key: String): String = (call.argument<String>(key) ?: "").also {
                    require(it.isNotBlank() && it.length <= 256)
                }
                val nextTitle = label("title"); val nextBody = label("body")
                val nextStop = label("stop"); val nextStopping = label("stopping")
                normalMode = call.argument<Boolean>("normalMode") == true
                val fresh = ownership.reserve(call.argument<String>("token") ?: "",
                    call.argument<String>("account") ?: "", role, camera) ?: throw IllegalStateException("Media purpose unavailable")
                claim = fresh
                if (!DiscoveryRuntime.owners.mediaStarted(fresh)) {
                    ownership.released(fresh)
                    claim = null
                    throw IllegalStateException("Media runtime already reserved")
                }
                title = nextTitle; body = nextBody; stop = nextStop; stopping = nextStopping
                presentation = result
                try {
                    ContextCompat.startForegroundService(context,
                        Intent(context, LocalMediaService::class.java).setAction(LocalMediaService.START)
                            .putExtra("token", fresh.token))
                } catch (_: Exception) {
                    failedPresentation(fresh)
                }
            }
            "capture" -> {
                val owned = matching(call)
                check(capturePermissions(owned) && notificationsAllowed() && ownership.reserveCapture(owned))
                result.success(true)
            }
            "active" -> {
                val owned = matching(call)
                check(notificationsAllowed() && capturePermissions(owned) && ownership.activated(owned))
                result.success(true)
            }
            "state" -> {
                val owned = matching(call)
                val current = ownership.current(owned) && notificationsAllowed() &&
                    capturePermissions(owned)
                if (!current) requestStop(owned.token)
                result.success(current)
            }
            "recording" -> recording(call, result)
            "release" -> {
                if (claim == null) { result.success(null); return }
                val owned = matching(call)
                // Only the local resource owner calls this after its SDK/PCM
                // close future succeeds. A peer control can never invoke it.
                presentation?.error("CANCELLED", "Media presentation retired", null)
                presentation = null
                releaseIndicator(owned)
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    private fun recording(call: MethodCall, result: MethodChannel.Result) {
        val owned = matching(call)
        val token = call.argument<String>("recordingToken") ?: ""
        val on = call.argument<Boolean>("on") ?: error("Invalid recording state")
        val kind = when (call.argument<String>("recordingKind")) {
            null, "audio" -> LocalMediaOwnership.RecordingKind.AUDIO
            "audioVideo" -> LocalMediaOwnership.RecordingKind.AUDIO_VIDEO
            else -> error("Invalid recording kind")
        }
        val label = if (on) call.argument<String>("body") ?: "" else ""
        val native = receivedPurpose
        if (native != null && native.authority.held() && native.owned === owned && native.token == token) {
            check(on && native.kind == kind && native.authority.revalidate())
            result.success(true) // Same live disclosure, never a new native loan.
            return
        }
        if (on) {
            check(!readback.pending)
            require(label.isNotBlank() && label.length <= 256)
            check(notificationsAllowed() && ownership.reserveRecording(owned, token, kind))
            recordingBody = label
        } else {
            if (!ownership.ownsRecording(owned, token)) {
                result.success(true) // An old nonce cannot hide its successor.
                return
            }
            val pending = recordingPresentation
            if (pending?.owner === owned && pending.token == token && pending.on) {
                readback.cancel(pending)
            }
            check(!readback.pending)
        }
        // Keep ownership if publication/observation fails after a partial post.
        val request = RecordingPresentation(owned, token, on, kind)
        val issued = generation
        recordingPresentation = request
        try {
            manager().notify(LocalMediaService.ID,
                notification(owned, stopping = owned.retired, hideRecording = !on))
            readback.await(request, current = {
                generation == issued && channel != null && claim === owned &&
                    ownership.ownsRecording(owned, token) && owned.recordingKind == kind && (!on ||
                    (ownership.current(owned) && notificationsAllowed() &&
                    (owned.role == LocalMediaOwnership.Role.MONITOR || visible())))
            }, observed = {
                val posted = manager().activeNotifications.firstOrNull { it.id == LocalMediaService.ID }
                val notice = posted?.notification?.extras?.let {
                    LocalMediaNotice(it.getString(PURPOSE), it.getString(RECORDING),
                        it.getCharSequence(Notification.EXTRA_TEXT), it.getString(RECORDING_KIND))
                }
                recordingNoticeMatches(notice, owned.token, token, on, label, kindLabel(kind))
            }, completed = { confirmed ->
                if (recordingPresentation === request) recordingPresentation = null
                if (generation == issued && channel != null) {
                    if (!confirmed) result.error("CANCELLED", "Recording indicator not confirmed", null)
                    else try {
                        if (on) check(ownership.confirmRecording(owned, token, kind))
                        if (!on) {
                            check(ownership.recordingReleased(owned, token))
                            recordingBody = ""
                        }
                        result.success(true)
                    } catch (_: Exception) {
                        result.error("UNAVAILABLE", "Recording indicator unavailable", null)
                    }
                }
            })
        } catch (error: Exception) {
            if (recordingPresentation === request) recordingPresentation = null
            throw error
        }
    }

    private fun kindLabel(kind: LocalMediaOwnership.RecordingKind): String =
        if (kind == LocalMediaOwnership.RecordingKind.AUDIO_VIDEO) "audioVideo" else "audio"

    private fun retireReceivedPurpose() {
        try { receivedPurpose?.authority?.retire() }
        catch (_: Throwable) { /* Admission is false; the original remains held. */ }
    }

    /** The recording bridge passes its own actual messenger, never a singleton. */
    internal fun prepareReceivedRecording(engine: BinaryMessenger, mediaToken: String,
        account: String, recordingToken: String, kindName: String,
        fileAccount: String): ReceivedRecordingPurpose {
        check(Looper.myLooper() === Looper.getMainLooper() && messenger === engine &&
            channel != null && bound === this && visible())
        val owned = claim ?: error("Missing original media owner")
        check(owned.token == mediaToken && owned.account == account)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(account.toByteArray(Charsets.UTF_8))
        val hash = String.format(java.util.Locale.ROOT, "%064x", java.math.BigInteger(1, digest))
        check(hash == fileAccount)
        val kind = when (kindName) {
            "audio" -> LocalMediaOwnership.RecordingKind.AUDIO
            "audioVideo" -> LocalMediaOwnership.RecordingKind.AUDIO_VIDEO
            else -> error("Invalid original recording kind")
        }
        check(ownership.mayBorrowReceivedRecording(owned, recordingToken, kind))
        check(receivedPurpose?.authority?.held() != true)
        receivedPurpose = null
        return ReceivedRecordingPurpose(owned, recordingToken, kind, engine).also {
            receivedPurpose = it
        }
    }

    internal inner class ReceivedRecordingPurpose(
        val owned: LocalMediaOwnership.Claim, val token: String,
        val kind: LocalMediaOwnership.RecordingKind, val engine: BinaryMessenger,
    ) {
        val issued = generation
        @Volatile private var program: SelectedRecordingProgram? = null
        private val nativeOwner = object : RecordingPurposeAuthority.Owner {
            override fun revoked() { program?.retire(true) }
            override fun released(): Boolean = program?.state()?.released == true
        }
        val authority = RecordingPurposeAuthority(object : RecordingPurposeAuthority.Platform {
            override fun isCurrentThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()
            override fun post(action: Runnable): Boolean = handler.post(action)
            override fun currentOriginalClaim(): Boolean = nativeRecordingCurrent(this@ReceivedRecordingPurpose)
        }, { released ->
            if (authorityIdentity(released) && receivedPurpose === this@ReceivedRecordingPurpose) {
                receivedPurpose = null
                program = null
            }
        })
        private fun authorityIdentity(value: RecordingPurposeAuthority): Boolean = authority === value
        fun bind(original: SelectedRecordingProgram) {
            check(Looper.myLooper() === Looper.getMainLooper() && program == null)
            program = original
            authority.bind(nativeOwner)
        }
        fun released() { authority.released(nativeOwner) }
        fun releaseUnused() { check(program == null); authority.releaseUnused() }
        fun started(): Boolean = program?.state()?.started == true
    }

    /** All Android policy/notification reads stay on the real platform thread. */
    private fun nativeRecordingCurrent(purpose: ReceivedRecordingPurpose): Boolean {
        if (Looper.myLooper() !== Looper.getMainLooper() || purpose.issued != generation ||
            messenger !== purpose.engine || channel == null || bound !== this ||
            claim !== purpose.owned || (receivedPurpose != null && receivedPurpose !== purpose) ||
            !normalMode || !DiscoverySettings(context).eligible ||
            !ownership.currentReceivedRecording(purpose.owned, purpose.token, purpose.kind) ||
            !notificationsAllowed() || (!purpose.started() && !visible())) return false
        val notice = manager().activeNotifications.firstOrNull { it.id == LocalMediaService.ID }
            ?.notification?.extras?.let {
                LocalMediaNotice(it.getString(PURPOSE), it.getString(RECORDING),
                    it.getCharSequence(Notification.EXTRA_TEXT), it.getString(RECORDING_KIND))
            }
        if (!recordingNoticeMatches(notice, purpose.owned.token, purpose.token, true,
                recordingBody, kindLabel(purpose.kind))) return false
        return purpose.issued == generation && messenger === purpose.engine &&
            claim === purpose.owned && channel != null && bound === this &&
            ownership.currentReceivedRecording(purpose.owned, purpose.token, purpose.kind) &&
            (purpose.started() || visible())
    }

    private fun matching(call: MethodCall): LocalMediaOwnership.Claim =
        (claim ?: throw IllegalStateException("No media owner")).also {
            check(call.argument<String>("token") == it.token && call.argument<String>("account") == it.account)
        }
    internal fun pending(token: String?): LocalMediaOwnership.Claim? = claim?.takeIf {
        it.token == token && ownership.current(it) && notificationsAllowed() &&
            capturePermissions(it)
    }
    internal fun presented(owned: LocalMediaOwnership.Claim, host: LocalMediaService): Boolean {
        if (claim !== owned || !ownership.presentationConfirmed(owned)) {
            failedPresentation(owned); return false
        }
        service = host
        val pending = presentation
        presentation = null
        pending?.success(true)
        return true
    }
    internal fun retains(owned: LocalMediaOwnership.Claim) = claim === owned && !owned.released
    private fun releaseIndicator(owned: LocalMediaOwnership.Claim) {
        check(owned.recordingToken == null)
        ownership.requestStop(owned.token)
        service?.releaseFor(owned)
        manager().cancel(LocalMediaService.ID)
        // Keep the claim/engine owner when native cleanup throws above.
        ownership.released(owned)
        claim = null
        service = null
        DiscoveryRuntime.owners.mediaStopped(owned)
        DiscoveryRuntime.sleepIfUnused()
    }
    internal fun failedPresentation(owned: LocalMediaOwnership.Claim) {
        if (claim !== owned) return
        val pending = presentation
        presentation = null
        if (!owned.presented) {
            // SDK admission has never been granted. If notification cleanup
            // fails, leave the claim available to Dart's explicit release retry.
            try { releaseIndicator(owned) } catch (_: Exception) { }
        } else requestStop(owned.token)
        pending?.error("CANCELLED", "Media presentation not confirmed", null)
    }
    internal fun requestStop(token: String?) {
        val owned = ownership.requestStop(token ?: "") ?: return
        if (receivedPurpose?.owned === owned) retireReceivedPurpose()
        recordingPresentation?.takeIf { it.owner === owned && it.on }?.let { readback.cancel(it) }
        if (!owned.presented) {
            // No SDK can start before present succeeds. Complete that pending
            // call now, otherwise its caller would wait for its own stop.
            failedPresentation(owned)
            return
        }
        try { manager().notify(LocalMediaService.ID, notification(owned, stopping = true)) }
        catch (_: Exception) { /* Notification denial must not suppress the stop. */ }
        channel?.invokeMethod("stop", mapOf("token" to owned.token, "account" to owned.account))
    }
    internal fun serviceLost(owned: LocalMediaOwnership.Claim) {
        if (claim === owned) requestStop(owned.token)
    }
    fun stopForPolicy() { retireReceivedPurpose(); claim?.let { requestStop(it.token) } }

    internal fun notification(owned: LocalMediaOwnership.Claim, stopping: Boolean,
        hideRecording: Boolean = false): Notification {
        if (Build.VERSION.SDK_INT >= 26) manager().createNotificationChannel(
            NotificationChannel(LocalMediaService.CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        val stopIntent = Intent(context, LocalMediaService::class.java).setAction(LocalMediaService.STOP)
            .setData(Uri.parse("nonetchat-media:${owned.token}")).putExtra("token", owned.token)
        val stopAction = PendingIntent.getService(context, LocalMediaService.ID, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(context, LocalMediaService.ID,
            Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val hide = hideRecording || recordingPresentation?.let { it.owner === owned && !it.on } == true
        val extras = Bundle().apply {
            putString(PURPOSE, owned.token)
            if (!hide) owned.recordingToken?.let {
                putString(RECORDING, it)
                owned.recordingKind?.let { kind -> putString(RECORDING_KIND, kindLabel(kind)) }
            }
        }
        return NotificationCompat.Builder(context, LocalMediaService.CHANNEL)
            .addExtras(extras)
            .setSmallIcon(R.drawable.ic_discovery).setContentTitle(title)
            .setContentText(if (stopping) this.stopping
                else if (!hide && owned.recordingToken != null) recordingBody else body)
            .setContentIntent(open).setDeleteIntent(stopAction)
            .setOngoing(true).setOnlyAlertOnce(true).setLocalOnly(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, stop, stopAction).build()
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        readback.cancel()
        stopForPolicy()
        generation++
        channel?.setMethodCallHandler(null)
        channel = null
        messenger = null
        activity = null
        // Do not hide an unconfirmed capture on a teardown error. Normal graph
        // disposal releases the resource and indicator before engine disposal.
        if (claim == null && bound === this) bound = null
    }
    override fun onAttachedToActivity(binding: ActivityPluginBinding) { activity = binding.activity }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) { activity = binding.activity }
    override fun onDetachedFromActivityForConfigChanges() { activity = null }
    override fun onDetachedFromActivity() { activity = null }
}

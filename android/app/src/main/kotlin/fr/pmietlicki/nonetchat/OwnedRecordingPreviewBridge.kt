package fr.pmietlicki.nonetchat

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import fr.pmietlicki.nonetchat.monitor.RecordingFragmentTimeline
import fr.pmietlicki.nonetchat.monitor.RecordingOwnedFile
import fr.pmietlicki.nonetchat.monitor.RecordingPreviewSession
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.view.TextureRegistry
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture

/** Manual read authority, never capture/permission/indicator authority. The
 * catalogue supplies its exclusive local read loan; Dart additionally fences
 * route/account/history policy. Native pause/detach permanently retire this read.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class OwnedRecordingPreviewBridge(
    private val context: Context, private val registry: TextureRegistry,
) : DefaultLifecycleObserver {
    // Keep the existing Linux manual-preview contract. The inspection bridge
    // has its own v3 requestToken schema; neither is a mesh/wire version.
    private data class Key(val original: OwnedRecordingReadKey) {
        val nonce get() = original.nonce
        val file get() = original.file
        val video get() = original.video
        fun fields(): Map<String, Any> = mapOf("version" to if (video) 2 else 1,
            "playerToken" to nonce, "fileId" to file) +
            if (video) mapOf("kind" to "audioVideo") else emptyMap()
        companion object {
            fun parse(arguments: Map<*, *>): Key {
                val version = OwnedRecordingReadIntent.integer(arguments, "version")
                require(version == 1L || version == 2L)
                val video = version == 2L
                require(if (video) arguments["kind"] == "audioVideo" else !arguments.containsKey("kind"))
                return Key(OwnedRecordingReadKey.parse(mapOf("version" to 3,
                    "requestToken" to arguments["playerToken"], "fileId" to arguments["fileId"],
                    "recordingKind" to if (video) "audioVideo" else "audio")))
            }
        }
    }
    private data class Intent(val file: OwnedRecordingReadIntent, val durationMs: Long)
    private class Entry(val key: Key) {
        var intent: Intent? = null
        var session: RecordingPreviewSession? = null
        var opening: CompletableFuture<RecordingPreviewSession.State>? = null
        var terminal: Map<String, Any?>? = null
        var failed = false
    }
    companion object { private val retained = IdentityHashMap<OwnedRecordingPreviewBridge, Unit>() }
    private val main = Handler(Looper.getMainLooper())
    private var attached = true
    private var activity: Activity? = null
    private var lifecycle: Lifecycle? = null
    private var generation = 0
    private var active: Entry? = null
    private var lastClosed: Entry? = null

    private fun foreground(issued: Int): Boolean {
        check(Looper.myLooper() === Looper.getMainLooper())
        val host = activity ?: return false
        return attached && generation == issued && !host.isFinishing && !host.isDestroyed &&
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
    }
    fun activity(value: Activity?) {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (activity === value) return
        retireActive()
        generation++
        lifecycle?.removeObserver(this)
        activity = value
        lifecycle = (value as? LifecycleOwner)?.lifecycle
        lifecycle?.addObserver(this)
    }
    override fun onPause(owner: LifecycleOwner) { if (owner.lifecycle === lifecycle) retireActive() }
    override fun onStop(owner: LifecycleOwner) { if (owner.lifecycle === lifecycle) retireActive() }
    override fun onDestroy(owner: LifecycleOwner) { if (owner.lifecycle === lifecycle) activity(null) }

    private fun state(entry: Entry, native: RecordingPreviewSession.State? = entry.session?.state()): Map<String, Any?> {
        entry.terminal?.let { return it }
        val player = native?.playback
        val media = native?.media
        val failed = entry.failed || native?.failed == true
        val ready = !failed && native?.released == false && player?.ready == true && media != null && native.sha256 != null
        val proof = entry.key.fields() + mapOf("released" to (native?.released == true), "failed" to failed,
            "ready" to ready, "playing" to (ready && player?.playing == true),
            "completed" to (ready && player?.completed == true), "imageReady" to (ready && player?.imageReady == true))
        if (!ready) return proof
        return proof + mapOf("bytes" to media.bytes, "sha256" to native.sha256,
            "durationUs" to player.durationUs, "seekLimitUs" to player.seekLimitUs,
            "positionUs" to player.positionUs, "ratePercent" to player.ratePercent) +
            if (entry.key.video) mapOf("textureId" to native.textureId, "width" to media.width, "height" to media.height)
            else emptyMap()
    }
    private fun reject(result: MethodChannel.Result, proof: Map<String, Any?>? = null) {
        if (attached) result.error("UNAVAILABLE", "Original local recording preview unavailable", proof)
    }
    private fun releaseIndex(entry: Entry) {
        if (active === entry) active = null
        lastClosed = entry
        if (active == null) synchronized(retained) { retained.remove(this) }
    }
    private fun noAcquisition(entry: Entry): Map<String, Any?> {
        entry.terminal = entry.key.fields() + mapOf("released" to true, "failed" to true,
            "ready" to false, "playing" to false, "completed" to false, "imageReady" to false)
        releaseIndex(entry)
        return entry.terminal!!
    }
    private fun settle(entry: Entry, native: RecordingPreviewSession.State?) {
        if (entry.terminal != null || native?.released != true) return
        entry.terminal = state(entry, native)
        entry.session = null
        releaseIndex(entry)
    }
    private fun observe(entry: Entry, future: CompletableFuture<RecordingPreviewSession.State>, result: MethodChannel.Result? = null) {
        future.whenComplete { native, error ->
            main.post {
                settle(entry, native)
                if (result != null && attached) {
                    val proof = state(entry)
                    if (error != null || proof["failed"] == true) reject(result, proof)
                    else result.success(proof)
                }
            }
        }
    }
    private fun intent(arguments: Map<*, *>): Intent {
        val file = OwnedRecordingReadIntent.parse(arguments)
        val duration = OwnedRecordingReadIntent.integer(arguments, "durationMs")
        require(duration in 1..RecordingFragmentTimeline.MAX_DURATION_US / 1000)
        return Intent(file, duration)
    }
    fun handle(call: MethodCall, result: MethodChannel.Result): Boolean {
        if (!call.method.startsWith("nonetAndroidPreview")) return false
        check(Looper.myLooper() === Looper.getMainLooper())
        if (call.method == "nonetAndroidPreviewCapabilities") {
            if (attached) result.success(7) // Audio, video and audio rate; no original acquired.
            return true
        }
        if (!attached) return true
        val arguments = call.arguments as? Map<*, *>
        val key = try { Key.parse(arguments ?: error("Missing original preview binding")) }
            catch (_: Exception) { reject(result); return true }
        if (call.method == "nonetAndroidPreviewOpen") { open(key, arguments!!, result); return true }
        val entry = active?.takeIf { it.key == key } ?: lastClosed?.takeIf { it.key == key }
        if (entry == null) { reject(result); return true }
        if (call.method == "nonetAndroidPreviewStop") {
            val session = entry.session
            if (session == null) result.success(state(entry))
            else observe(entry, session.stop(), result)
            return true
        }
        try {
            val session = entry.session ?: error("Original preview already closed")
            when (call.method) {
                "nonetAndroidPreviewState" -> result.success(state(entry, session.poll()))
                "nonetAndroidPreviewPlay" -> result.success(state(entry, session.play()))
                "nonetAndroidPreviewPause" -> result.success(state(entry, session.pause()))
                "nonetAndroidPreviewSeek" -> observe(entry,
                    session.seek(OwnedRecordingReadIntent.integer(arguments!!, "positionUs")), result)
                "nonetAndroidPreviewRate" -> {
                    val percent = OwnedRecordingReadIntent.integer(arguments!!, "ratePercent")
                    require(percent in 50L..200L)
                    observe(entry, session.setRate(percent.toInt()), result)
                }
                else -> result.notImplemented()
            }
        } catch (_: Throwable) {
            entry.failed = true
            val session = entry.session
            if (session != null) observe(entry, session.stop(), result) else reject(result, state(entry))
        }
        return true
    }
    private fun open(key: Key, arguments: Map<*, *>, result: MethodChannel.Result) {
        lastClosed?.takeIf { it.key == key }?.let { reject(result, state(it)); return }
        active?.let { entry ->
            val same = try { entry.key == key && entry.intent == intent(arguments) } catch (_: Exception) { false }
            if (same && entry.opening != null) observe(entry, entry.opening!!, result)
            else if (entry.key.file != key.file) reject(result, noAcquisition(Entry(key)))
            else reject(result)
            return
        }
        val entry = Entry(key)
        active = entry
        synchronized(retained) { retained[this] = Unit }
        try {
            val intent = intent(arguments)
            entry.intent = intent
            val issued = generation
            check(foreground(issued))
            val file = intent.file
            val session = RecordingPreviewSession(context, registry, object : RecordingPreviewSession.Platform {
                override fun isCurrentThread() = Looper.myLooper() === Looper.getMainLooper()
                override fun current() = foreground(issued)
                override fun post(task: Runnable) = main.post(task)
            }, file.path, key.nonce, file.bytes, intent.durationMs, key.video, file.hash())
            entry.session = session
            val opening = session.begin {
                RecordingOwnedFile.borrowInput(context, file.account, key.file, file.binding,
                    key.video, file.budget, file.descriptor, file.bytes, file.voiceMemo)
            }
            entry.opening = opening
            observe(entry, opening, result)
        } catch (_: Throwable) {
            entry.failed = true
            val session = entry.session
            if (session != null) observe(entry, session.stop(), result)
            else reject(result, noAcquisition(entry))
        }
    }
    private fun retireActive() {
        active?.let { entry -> entry.session?.let { observe(entry, it.stop()) } }
    }
    fun detach() {
        attached = false
        activity(null)
        retireActive()
    }
}

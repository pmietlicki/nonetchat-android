package fr.pmietlicki.nonetchat

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.cloudwebrtc.webrtc.NonetReceivedSources
import fr.pmietlicki.nonetchat.monitor.RecordingOwnedFile
import fr.pmietlicki.nonetchat.monitor.SelectedRecordingProgram
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.IdentityHashMap

/** Local engine-scoped IPC only. No network action, track search after await,
 * path reopening or indicator/closure assertion from Dart is accepted here. */
internal class ReceivedRecordingBridge(
    private val context: Context, private val messenger: BinaryMessenger,
) {
    private data class Key(
        val recorder: Int, val nonce: String, val file: String, val kind: String,
        val media: String, val account: String, val recording: String,
    ) {
        fun fields(): Map<String, Any> = mapOf("version" to 4, "recorderId" to recorder,
            "nonetToken" to nonce, "fileId" to file, "recordingKind" to kind,
            "localMediaToken" to media, "localMediaAccount" to account,
            "localRecordingToken" to recording)
    }
    private data class Intent(
        val path: String, val budget: Long, val descriptor: Int,
        val account: String, val binding: String,
        val peer: String, val audioReceiver: String, val audioTrack: String,
        val videoReceiver: String?, val videoTrack: String?,
    )
    private class Entry(val key: Key) {
        var intent: Intent? = null
        var purpose: LocalMediaPlugin.ReceivedRecordingPurpose? = null
        var program: SelectedRecordingProgram? = null
        var opening: java.util.concurrent.CompletableFuture<SelectedRecordingProgram.State>? = null
        var failed = false
        var terminal: Map<String, Any?>? = null
    }
    companion object {
        // Detaching an engine never loses an uncertain original program/file.
        private val retained = IdentityHashMap<ReceivedRecordingBridge, Unit>()
    }
    private val main = Handler(Looper.getMainLooper())
    private var attached = true
    private var active: Entry? = null
    private var lastClosed: Entry? = null

    private fun integer(arguments: Map<*, *>, name: String): Long {
        val value = arguments[name]
        require(value is Int || value is Long)
        return (value as Number).toLong()
    }
    private fun text(arguments: Map<*, *>, name: String, maximum: Int): String {
        val value = arguments[name]
        require(value is String && value.isNotEmpty() && value.length <= maximum && !value.contains('\u0000'))
        return value
    }
    private fun token(arguments: Map<*, *>, name: String): String = text(arguments, name, 24).also {
        require(Regex("^[A-Za-z0-9_-]{24}$").matches(it))
    }
    private fun key(arguments: Map<*, *>): Key {
        require(integer(arguments, "version") == 4L)
        val id = integer(arguments, "recorderId")
        require(id in 0..Int.MAX_VALUE.toLong())
        val kind = text(arguments, "recordingKind", 10)
        require(kind == "audio" || kind == "audioVideo")
        return Key(id.toInt(), token(arguments, "nonetToken"), token(arguments, "fileId"), kind,
            token(arguments, "localMediaToken"), text(arguments, "localMediaAccount", 256),
            token(arguments, "localRecordingToken"))
    }
    private fun intent(arguments: Map<*, *>, key: Key): Intent {
        val video = key.kind == "audioVideo"
        val budget = integer(arguments, "fileBudget")
        require(budget in 1..2000000000L)
        val descriptor = integer(arguments, "fileLock")
        require(descriptor in 0..Int.MAX_VALUE.toLong())
        val account = text(arguments, "fileAccount", 64)
        val binding = text(arguments, "fileBinding", 64)
        require(Regex("^[0-9a-f]{64}$").matches(account) && Regex("^[0-9a-f]{64}$").matches(binding))
        val path = text(arguments, "path", Int.MAX_VALUE)
        require(path.startsWith("/")) // C owner validates the exact Context-derived path.
        return Intent(path, budget, descriptor.toInt(), account, binding,
            text(arguments, "peerConnectionId", 256), text(arguments, "receiverId", 256),
            text(arguments, "trackId", 256),
            if (video) text(arguments, "videoReceiverId", 256) else null,
            if (video) text(arguments, "videoTrackId", 256) else null)
    }
    private fun state(entry: Entry): Map<String, Any?> {
        entry.terminal?.let { return it }
        val value = entry.program?.state()
        return entry.key.fields() + mapOf("started" to (value?.started == true), "released" to (value?.released == true),
            "finalized" to (value?.finalized == true), "active" to (value?.active == true),
            "closing" to (value?.closing == true),
            "failed" to (entry.failed || value?.failure != null), "bytes" to (value?.bytes ?: 0L),
            "completion" to value?.completion)
    }
    private fun deliver(result: MethodChannel.Result, value: Map<String, Any?>) {
        if (attached) result.success(value)
    }
    private fun reject(result: MethodChannel.Result, value: Map<String, Any?>? = null) {
        if (attached) result.error("UNAVAILABLE", "Original local recording unavailable", value)
    }
    private fun retained() { synchronized(retained) { retained[this] = Unit } }
    private fun forgetIfReleased() {
        if (active == null) synchronized(retained) { retained.remove(this) }
    }
    private fun terminalWithoutAcquisition(entry: Entry): Map<String, Any?> {
        entry.terminal = entry.key.fields() + mapOf("started" to false, "released" to true, "finalized" to false,
            "active" to false, "closing" to false, "failed" to true, "bytes" to 0L, "completion" to null)
        if (active === entry) active = null
        lastClosed = entry
        forgetIfReleased()
        return entry.terminal!!
    }
    private fun settle(entry: Entry, value: SelectedRecordingProgram.State?) {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (entry.terminal != null || value?.released != true) return
        // The authority checks this exact original program's cached native proof.
        entry.purpose?.released()
        entry.terminal = state(entry)
        entry.program = null
        entry.purpose = null
        if (active === entry) active = null
        lastClosed = entry
        forgetIfReleased()
    }
    private fun observe(entry: Entry, future: java.util.concurrent.CompletableFuture<SelectedRecordingProgram.State>,
        result: MethodChannel.Result? = null) {
        future.whenComplete { value, error ->
            // This native continuation is retained even after engine detachment.
            main.post {
                try {
                    settle(entry, value)
                    if (result != null) {
                        val proof = state(entry)
                        if (error != null || proof["failed"] == true) reject(result, proof)
                        else deliver(result, proof)
                    }
                } catch (_: Exception) {
                    if (result != null) reject(result, state(entry))
                }
            }
        }
    }
    fun handle(call: MethodCall, result: MethodChannel.Result): Boolean {
        if (!call.method.startsWith("nonetAndroidRecording")) return false
        check(Looper.myLooper() === Looper.getMainLooper())
        if (call.method == "nonetAndroidRecordingCapabilities") {
            if (attached) result.success(4)
            return true
        }
        if (!attached) return true
        val arguments = call.arguments as? Map<*, *>
        val key = try { key(arguments ?: error("Missing local recording binding")) }
            catch (_: Exception) { reject(result); return true }
        when (call.method) {
            "nonetAndroidRecordingStart" -> start(key, arguments!!, result)
            "nonetAndroidRecordingState" -> {
                val entry = active?.takeIf { it.key == key } ?: lastClosed?.takeIf { it.key == key }
                if (entry == null) reject(result)
                else {
                    try { entry.purpose?.authority?.revalidate() }
                    catch (_: Exception) { /* Retired admission and original owner stay indexed. */ }
                    val proof = state(entry)
                    settle(entry, entry.program?.state())
                    deliver(result, proof)
                }
            }
            "nonetAndroidRecordingStop" -> {
                val entry = active?.takeIf { it.key == key } ?: lastClosed?.takeIf { it.key == key }
                if (entry == null) reject(result)
                else if (entry.program == null) deliver(result, state(entry))
                else observe(entry, entry.program!!.stop(), result)
            }
            else -> if (attached) result.notImplemented()
        }
        return true
    }
    private fun start(key: Key, arguments: Map<*, *>, result: MethodChannel.Result) {
        lastClosed?.takeIf { it.key == key }?.let { reject(result, state(it)); return }
        active?.let { existing ->
            // No second native loan or changed path/track binding under a nonce.
            val same = try { existing.key == key && existing.intent == intent(arguments, key) }
                catch (_: Exception) { false }
            if (!same) {
                if (existing.key.file != key.file || existing.key.account != key.account)
                    reject(result, terminalWithoutAcquisition(Entry(key)))
                else reject(result)
                return
            }
            val opening = existing.opening
            if (opening != null) observe(existing, opening, result)
            else reject(result, state(existing))
            return
        }
        val entry = Entry(key)
        active = entry
        retained() // Index before authority, original source, file, EGL or codec.
        try {
            val intent = intent(arguments, key)
            entry.intent = intent
            val indicator = LocalMediaPlugin.forMessenger(messenger) ?: error("Original engine indicator missing")
            val purpose = indicator.prepareReceivedRecording(messenger, key.media, key.account,
                key.recording, key.kind, intent.account)
            entry.purpose = purpose
            val program = SelectedRecordingProgram(purpose.authority, intent.path, intent.budget,
                key.kind == "audioVideo", null)
            entry.program = program
            purpose.bind(program)
            val opening = program.acquireAndStart({ retirement ->
                NonetReceivedSources.borrow(messenger, intent.peer, intent.audioReceiver, intent.audioTrack,
                    intent.videoReceiver, intent.videoTrack, retirement)
            }, {
                RecordingOwnedFile.borrow(context, intent.account, key.file, intent.binding,
                    key.kind == "audioVideo", intent.budget, intent.descriptor)
            })
            entry.opening = opening
            observe(entry, opening, result)
        } catch (_: Throwable) {
            entry.failed = true
            val program = entry.program
            if (program != null) observe(entry, program.stop(), result)
            else {
                entry.purpose?.releaseUnused()
                entry.purpose = null
                reject(result, terminalWithoutAcquisition(entry))
            }
        }
    }
    fun detach() {
        check(Looper.myLooper() === Looper.getMainLooper())
        attached = false
        active?.let { entry ->
            try { entry.purpose?.authority?.retire() }
            catch (_: Throwable) { /* Native admission is already false. */ }
            entry.program?.let { observe(entry, it.stop()) }
        }
        forgetIfReleased()
    }
}

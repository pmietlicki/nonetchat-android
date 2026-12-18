package fr.pmietlicki.nonetchat

import android.content.Context
import android.os.Handler
import android.os.Looper
import fr.pmietlicki.nonetchat.monitor.RecordingInspectionJob
import fr.pmietlicki.nonetchat.monitor.RecordingOwnedFile
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture

/** The indexed original read job outlives a detached Flutter engine. */
internal class OwnedRecordingInspectionBridge(private val context: Context) {
    private class Entry(val key: OwnedRecordingReadKey, val recoverMemo: Boolean = false) {
        var intent: OwnedRecordingReadIntent? = null
        var job: RecordingInspectionJob? = null
        var opening: CompletableFuture<RecordingInspectionJob.State>? = null
        var terminal: Map<String, Any?>? = null
        var failed = false
    }
    companion object { private val retained = IdentityHashMap<OwnedRecordingInspectionBridge, Unit>() }
    private val main = Handler(Looper.getMainLooper())
    private var attached = true
    private var active: Entry? = null
    private var lastClosed: Entry? = null

    private fun state(entry: Entry, native: RecordingInspectionJob.State? = entry.job?.state()): Map<String, Any?> {
        entry.terminal?.let { return it }
        val proof = entry.key.fields() + mapOf("released" to (native?.released == true),
            "failed" to (entry.failed || native?.failed == true))
        val media = native?.media
        if (entry.failed || native?.released != true || native.failed || media == null || native.sha256 == null) return proof
        val metadata = proof + mapOf("codec" to "audio/mp4a-latm", "bytes" to media.bytes,
            "durationUs" to media.durationUs, "sampleRate" to media.sampleRate, "channels" to media.channels,
            "firstSampleUs" to media.firstSampleUs, "secondSampleUs" to media.secondSampleUs,
            "endSampleUs" to media.endSampleUs, "sha256" to native.sha256)
        val recovery = native.memoRecovery
        if (recovery != null) return metadata + mapOf(
            "sourceBytes" to recovery.sourceBytes,
            "recoveredSha256" to recovery.sha256,
            "durationOffsets" to recovery.durationOffsets(),
            "durationBytes" to recovery.durationBytes(),
        )
        if (entry.key.video) return metadata + mapOf("videoCodec" to "video/avc", "videoFrames" to media.videoFrames,
            "firstFrameUs" to media.firstFrameUs, "secondFrameUs" to media.secondFrameUs,
            "endFrameUs" to media.endFrameUs, "width" to media.width, "height" to media.height)
        return metadata
    }
    private fun reject(result: MethodChannel.Result, proof: Map<String, Any?>? = null) {
        if (attached) result.error("INVALID_RECORDING", "Original closed recording unavailable", proof)
    }
    private fun releaseIndex(entry: Entry) {
        if (active === entry) active = null
        lastClosed = entry
        if (active == null) synchronized(retained) { retained.remove(this) }
    }
    private fun noAcquisition(entry: Entry): Map<String, Any?> {
        entry.terminal = entry.key.fields() + mapOf("released" to true, "failed" to true)
        releaseIndex(entry)
        return entry.terminal!!
    }
    private fun settle(entry: Entry, native: RecordingInspectionJob.State?) {
        // A second completion from an old Stop must not replace the current
        // closed proof after the next read has already completed.
        if (entry.terminal != null || native?.released != true) return
        entry.terminal = state(entry, native)
        entry.job = null
        releaseIndex(entry)
    }
    private fun observe(entry: Entry, future: CompletableFuture<RecordingInspectionJob.State>, result: MethodChannel.Result? = null) {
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
    fun handle(call: MethodCall, result: MethodChannel.Result): Boolean {
        if (!call.method.startsWith("nonetAndroidInspect")) return false
        check(Looper.myLooper() === Looper.getMainLooper())
        if (call.method == "nonetAndroidInspectCapabilities") {
            if (attached) result.success(3)
            return true
        }
        if (!attached) return true
        val arguments = call.arguments as? Map<*, *>
        val key = try { OwnedRecordingReadKey.parse(arguments ?: error("Missing original read binding")) }
            catch (_: Exception) { reject(result); return true }
        when (call.method) {
            "nonetAndroidInspectMedia" -> start(key, arguments!!, recoverMemo = false, result)
            "nonetAndroidInspectMemoPrefix" -> start(key, arguments!!, recoverMemo = true, result)
            "nonetAndroidInspectStop" -> {
                val entry = active?.takeIf { it.key == key } ?: lastClosed?.takeIf { it.key == key }
                if (entry == null) reject(result)
                else if (entry.job == null) result.success(state(entry))
                else observe(entry, entry.job!!.stop(), result)
            }
            else -> result.notImplemented()
        }
        return true
    }
    private fun matches(entry: Entry, arguments: Map<*, *>, recoverMemo: Boolean): Boolean =
        entry.recoverMemo == recoverMemo &&
            try { entry.intent == OwnedRecordingReadIntent.parse(arguments) } catch (_: Exception) { false }

    private fun start(key: OwnedRecordingReadKey, arguments: Map<*, *>, recoverMemo: Boolean,
                      result: MethodChannel.Result) {
        lastClosed?.takeIf { it.key == key }?.let { entry ->
            if (matches(entry, arguments, recoverMemo) && entry.terminal?.get("failed") == false) {
                result.success(state(entry))
            } else {
                reject(result, key.fields() + mapOf("released" to true, "failed" to true))
            }
            return
        }
        active?.let { entry ->
            val same = entry.key == key && matches(entry, arguments, recoverMemo)
            if (same && entry.opening != null) observe(entry, entry.opening!!, result)
            else if (entry.key.file != key.file) reject(result, noAcquisition(Entry(key)))
            else reject(result)
            return
        }
        val entry = Entry(key, recoverMemo)
        active = entry
        synchronized(retained) { retained[this] = Unit } // Before even the synchronous descriptor loan.
        try {
            val intent = OwnedRecordingReadIntent.parse(arguments)
            require(!recoverMemo || intent.voiceMemo && !key.video)
            entry.intent = intent
            val job = if (recoverMemo) RecordingInspectionJob.recoverVoiceMemo(intent.path, intent.bytes, intent.hash())
                else RecordingInspectionJob(intent.path, intent.bytes, key.video, intent.hash())
            entry.job = job
            val opening = job.begin {
                RecordingOwnedFile.borrowInput(context, intent.account, key.file, intent.binding,
                    key.video, intent.budget, intent.descriptor, intent.bytes, intent.voiceMemo)
            }
            entry.opening = opening
            observe(entry, opening, result)
        } catch (_: Throwable) {
            entry.failed = true
            val job = entry.job
            if (job != null) observe(entry, job.stop(), result)
            else reject(result, noAcquisition(entry))
        }
    }
    fun detach() {
        check(Looper.myLooper() === Looper.getMainLooper())
        attached = false
        active?.let { entry -> entry.job?.let { observe(entry, it.stop()) } }
    }
}

package fr.pmietlicki.nonetchat

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicReference

/** Read-only inspection of an already closed, locally owned output. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MonitorRecordingMetadataPlugin : FlutterPlugin, ActivityAware {
    private lateinit var context: Context
    private var channel: MethodChannel? = null
    private var ownedPreview: OwnedRecordingPreviewBridge? = null
    private var receivedRecording: ReceivedRecordingBridge? = null
    private var ownedInspection: OwnedRecordingInspectionBridge? = null
    private var executor: ExecutorService? = null
    private val main = Handler(Looper.getMainLooper())
    private val active = AtomicReference<Any?>(null)
    private var generation = 0

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        receivedRecording = ReceivedRecordingBridge(context, binding.binaryMessenger)
        ownedInspection = OwnedRecordingInspectionBridge(context)
        ownedPreview = OwnedRecordingPreviewBridge(context, binding.textureRegistry)
        generation++
        executor = Executors.newSingleThreadExecutor()
        channel = MethodChannel(binding.binaryMessenger,
            "fr.pmietlicki.nonetchat/monitor_recordings").also { bridge ->
            bridge.setMethodCallHandler { call, result ->
                try { handle(call, result) }
                catch (_: Exception) {
                    result.error("INVALID_RECORDING", "Local recording unavailable", null)
                }
            }
        }
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        if (receivedRecording?.handle(call, result) == true) return
        if (ownedInspection?.handle(call, result) == true) return
        if (ownedPreview?.handle(call, result) == true) return
        if (call.method == "capabilities") { result.success(1); return }
        if (call.method != "inspectAudio") { result.notImplemented(); return }
        val id = call.argument<String>("id")
        val path = call.argument<String>("path")
        if (call.argument<Int>("version") != 1 || id == null || path == null) {
            result.error("INVALID_RECORDING", "Local recording unavailable", null)
            return
        }
        val job = Any()
        if (!active.compareAndSet(null, job)) {
            result.error("BUSY", "Local recording inspection already active", null)
            return
        }
        val issued = generation
        val root = context.filesDir
        try {
            val worker = executor ?: error("Recording inspector detached")
            worker.execute {
                val inspection = runCatching {
                    val file = MonitorRecordingInspection.ownedFile(root, id, path)
                    val size = file.length()
                    val value = MonitorRecordingInspection.inspect(size, AndroidAudioReader(file))
                    check(file.length() == size)
                    value
                }
                main.post {
                    active.compareAndSet(job, null)
                    if (generation != issued || channel == null) return@post
                    inspection.fold(onSuccess = { value ->
                        result.success(mapOf("version" to 1, "id" to id,
                            "codec" to "audio/mp4a-latm",
                            "bytes" to value.bytes, "durationUs" to value.durationUs,
                            "sampleRate" to value.sampleRate, "channels" to value.channels,
                            "firstSampleUs" to value.firstSampleUs,
                            "secondSampleUs" to value.secondSampleUs,
                            "endSampleUs" to value.endSampleUs))
                    }, onFailure = {
                        // Never expose paths, account bindings or native traces.
                        result.error("INVALID_RECORDING", "Local recording could not be validated", null)
                    })
                }
            }
        } catch (_: Exception) {
            active.compareAndSet(job, null)
            result.error("UNAVAILABLE", "Local recording inspection unavailable", null)
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        receivedRecording?.detach()
        receivedRecording = null
        ownedPreview?.detach()
        ownedPreview = null
        ownedInspection?.detach()
        ownedInspection = null
        generation++
        channel?.setMethodCallHandler(null)
        channel = null
        // A running read closes its own extractor/descriptor before retiring;
        // detachment cannot acknowledge it early or touch another generation.
        executor?.shutdown()
        executor = null
    }
    override fun onAttachedToActivity(binding: ActivityPluginBinding) { ownedPreview?.activity(binding.activity) }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) { ownedPreview?.activity(binding.activity) }
    override fun onDetachedFromActivityForConfigChanges() { ownedPreview?.activity(null) }
    override fun onDetachedFromActivity() { ownedPreview?.activity(null) }
}

private class AndroidAudioReader(file: File) : MonitorAudioReader {
    private val extractor = MediaExtractor()
    init {
        try {
            FileInputStream(file).use { extractor.setDataSource(it.fd) }
        } catch (error: Exception) {
            extractor.release()
            throw error
        }
    }
    override val trackCount: Int get() = extractor.trackCount
    override fun track(index: Int): MonitorAudioTrack {
        val format = extractor.getTrackFormat(index)
        fun int(key: String): Int? = if (format.containsKey(key)) format.getInteger(key) else null
        return MonitorAudioTrack(
            format.getString(MediaFormat.KEY_MIME),
            if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else null,
            int(MediaFormat.KEY_SAMPLE_RATE), int(MediaFormat.KEY_CHANNEL_COUNT))
    }
    override fun select(index: Int) = extractor.selectTrack(index)
    override fun sampleTimeUs(): Long? = if (extractor.sampleTrackIndex == 0) extractor.sampleTime else null
    override fun advance(): Boolean = extractor.advance()
    override fun seekPreviousSync(positionUs: Long) =
        extractor.seekTo(positionUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    override fun close() = extractor.release()
}

package fr.pmietlicki.nonetchat

import android.app.Activity
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

/** One engine-local renderer. Every native operation retains its original window
 * and token. Only the Flutter talkie purpose may supply mono 16-bit PCM. */
internal class TalkiePcmPlugin : FlutterPlugin, ActivityAware {
    private class Output(val token: String, val activity: Activity) {
        @Volatile var retired = false
        var track: AudioTrack? = null // Render worker only.
        var samples = 0L
        var closePending = false
        var writing = false
        var finishing = false
        val closeReplies = mutableListOf<MethodChannel.Result>()
        var finish: MethodChannel.Result? = null
        var finishDeadline = 0L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val renderer = Executors.newSingleThreadExecutor()
    private var channel: MethodChannel? = null
    private var activity: Activity? = null
    private var output: Output? = null

    private fun visible(host: Activity): Boolean =
        activity === host && !host.isFinishing && !host.isDestroyed && host.hasWindowFocus() &&
            (host as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    private fun current(owner: Output): Boolean =
        channel != null && output === owner && !owner.retired && visible(owner.activity)

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = MethodChannel(binding.binaryMessenger, "com.nonetchat/talkie_pcm").also {
            it.setMethodCallHandler(::receive)
        }
    }

    private fun receive(call: MethodCall, result: MethodChannel.Result) {
        val arguments = call.arguments as? Map<*, *> ?: run {
            result.error("BAD_OWNER", null, null)
            return
        }
        val token = arguments["owner"] as? String
        if (token == null || !TOKEN.matches(token)) {
            result.error("BAD_OWNER", null, null)
            return
        }
        val owner = output?.takeIf { it.token == token }
        when (call.method) {
            "open" -> open(token, result)
            "write" -> {
                val bytes = arguments["pcm"] as? ByteArray
                if (owner == null || !current(owner) || owner.finishing || owner.writing ||
                    bytes == null || bytes.isEmpty() || bytes.size > BLOCK_BYTES || bytes.size % 2 != 0) {
                    result.success(0)
                } else write(owner, bytes, result)
            }
            "finish" -> {
                if (owner == null || !current(owner) || owner.finishing || owner.writing) result.success(false)
                else finish(owner, result)
            }
            "close" -> {
                if (owner == null) result.success(true)
                else close(owner, result)
            }
            else -> result.notImplemented()
        }
    }

    private fun open(token: String, result: MethodChannel.Result) {
        val host = activity
        if (platformOwner != null || output != null || host == null || !visible(host)) {
            platformOwner?.takeIf { it.channel == null }?.retire()
            result.success(false)
            return
        }
        val owner = Output(token, host)
        platformOwner = this
        output = owner
        renderer.execute {
            var ready = false
            if (!owner.retired) {
                try {
                    val minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT)
                    if (minimum > 0) {
                        val track = AudioTrack.Builder()
                            .setAudioAttributes(AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                            .setBufferSizeInBytes(maxOf(minimum, BLOCK_BYTES))
                            .setTransferMode(AudioTrack.MODE_STREAM).build()
                        owner.track = track
                        if (track.state == AudioTrack.STATE_INITIALIZED && !owner.retired) {
                            track.play()
                            ready = true
                        }
                    }
                } catch (_: RuntimeException) {
                    // The track, even if only partly started, still belongs to owner.
                }
            }
            handler.post {
                val opened = ready && current(owner)
                if (!opened) close(owner)
                result.success(opened)
            }
        }
    }

    private fun write(owner: Output, bytes: ByteArray, result: MethodChannel.Result) {
        owner.writing = true
        renderer.execute {
            val written = try {
                if (owner.retired) 0 else
                    owner.track?.write(bytes, 0, bytes.size, AudioTrack.WRITE_NON_BLOCKING) ?: -1
            } catch (_: RuntimeException) {
                -1
            }
            if (written > 0) owner.samples += written / 2
            handler.post {
                owner.writing = false
                if (!current(owner)) {
                    close(owner)
                    result.success(0)
                } else if (written < 0 || written % 2 != 0) {
                    close(owner)
                    result.error("AUDIO_WRITE", null, null)
                } else result.success(written / 2)
            }
        }
    }

    private fun finish(owner: Output, result: MethodChannel.Result) {
        owner.finishing = true
        owner.finish = result
        renderer.execute {
            val buffer = try {
                if (owner.retired) null else owner.track?.bufferSizeInFrames
            } catch (_: RuntimeException) {
                null
            }
            handler.post {
                if (!current(owner) || buffer == null) {
                    close(owner)
                    return@post
                }
                // Bound the drain by the endpoint's actual queue and one frame.
                owner.finishDeadline = SystemClock.elapsedRealtime() + frameMillis(buffer) + FRAME_MS
                observeDrain(owner)
            }
        }
    }

    private fun observeDrain(owner: Output) {
        if (!current(owner) || owner.finish == null) {
            close(owner)
            return
        }
        renderer.execute {
            val played = try {
                if (owner.retired) null else owner.track?.playbackHeadPosition?.toUInt()?.toLong()
            } catch (_: RuntimeException) {
                null
            }
            val complete = played != null && played >= owner.samples
            handler.post {
                val result = owner.finish ?: return@post
                if (!current(owner) || played == null ||
                    !complete && SystemClock.elapsedRealtime() >= owner.finishDeadline) {
                    close(owner)
                } else if (complete) {
                    owner.finish = null
                    result.success(true)
                } else {
                    handler.postDelayed({ if (owner.finish != null) observeDrain(owner) }, FRAME_MS)
                }
            }
        }
    }

    private fun close(owner: Output, result: MethodChannel.Result? = null) {
        if (output !== owner) {
            result?.success(true)
            return
        }
        owner.retired = true
        owner.finish?.success(false)
        owner.finish = null
        if (result != null) owner.closeReplies.add(result)
        if (owner.closePending) return
        owner.closePending = true
        renderer.execute {
            var closed = false
            try {
                owner.track?.let { track ->
                    try {
                        track.pause()
                        track.flush()
                    } catch (_: RuntimeException) {
                        // Release remains responsible for retiring the endpoint.
                    }
                    track.release()
                }
                owner.track = null
                closed = true
            } catch (_: RuntimeException) {
                // Keep the original handle and slot for an explicit retry.
            }
            handler.post {
                owner.closePending = false
                if (closed && output === owner) {
                    output = null
                    if (platformOwner === this) platformOwner = null
                }
                val replies = owner.closeReplies.toList()
                owner.closeReplies.clear()
                replies.forEach { it.success(closed) }
                if (channel == null && output == null) renderer.shutdown()
            }
        }
    }

    fun windowLost(host: Activity) {
        output?.takeIf { it.activity === host }?.let { close(it) }
    }

    fun retire() { output?.let { close(it) } }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) { activity = binding.activity }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        onAttachedToActivity(binding)
    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()
    override fun onDetachedFromActivity() {
        activity = null
        retire()
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
        if (output == null) renderer.shutdown() else retire()
    }

    companion object {
        // Flutter may replace an engine while the old native output drains.
        private var platformOwner: TalkiePcmPlugin? = null
        private val TOKEN = Regex("[A-Za-z0-9_-]{24}")
        private const val RATE = 16000
        private const val FRAME_MS = 20L
        private const val BLOCK_BYTES = 640
        private fun frameMillis(samples: Int) = (samples * 1000L + RATE - 1) / RATE
    }
}

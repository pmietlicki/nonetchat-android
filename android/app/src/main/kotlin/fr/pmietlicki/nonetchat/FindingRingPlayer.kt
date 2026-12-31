package fr.pmietlicki.nonetchat

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/** Static PCM only. The caller serializes its track and owns any system settings. */
internal interface FindingTrack {
    val state: Int
    val playState: Int
    fun write(pcm: ShortArray): Int
    fun loop(end: Int, repeats: Int): Int
    fun volume(gain: Float): Int
    fun play()
    fun stop()
    fun release()
}

internal class AndroidFindingTrack private constructor(frames: Int, usage: Int, rate: Int) : FindingTrack {
    constructor() : this(FindingRingPlayer.RATE, AudioAttributes.USAGE_NOTIFICATION_EVENT)

    constructor(frames: Int, usage: Int) : this(
        frames.also { require(it in 1..FindingRingPlayer.RATE) }, usage, FindingRingPlayer.RATE,
    )

    companion object {
        fun whistle() = AndroidFindingTrack(
            SosWhistlePlayer.FRAMES, AudioAttributes.USAGE_ALARM, SosWhistlePlayer.RATE,
        )
    }

    private val output = AudioTrack.Builder()
        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setBufferSizeInBytes(frames * 2).build()
    override val state get() = output.state
    override val playState get() = output.playState
    override fun write(pcm: ShortArray) = output.write(pcm, 0, pcm.size)
    override fun loop(end: Int, repeats: Int) = output.setLoopPoints(0, end, repeats)
    override fun volume(gain: Float) = output.setVolume(gain)
    override fun play() = output.play()
    override fun stop() = output.stop()
    override fun release() = output.release()
}

internal class FindingRingPlayer(
    private val create: () -> FindingTrack = { AndroidFindingTrack() },
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private var track: FindingTrack? = null
    private var startedAt = 0L
    var closed = false
        private set

    fun start(current: () -> Boolean) {
        check(!closed && track == null && current())
        // One second of owned PCM, not a two-minute allocation. Static finite
        // loop count also bounds output if the Dart/Android main loop stalls.
        val fresh = create()
        track = fresh // A subsequent failure retains the actual acquired track.
        // MODE_STATIC is successfully allocated but has NO_STATIC_DATA until
        // its first write. Requiring INITIALIZED here rejects every new track.
        check((fresh.state == AudioTrack.STATE_NO_STATIC_DATA ||
            fresh.state == AudioTrack.STATE_INITIALIZED) && current())
        val pcm = pulse()
        check(fresh.write(pcm) == pcm.size)
        check(fresh.state == AudioTrack.STATE_INITIALIZED && current())
        check(fresh.loop(pcm.size, (MAXIMUM_MS / 1000).toInt() - 1) == AudioTrack.SUCCESS)
        check(fresh.volume(0f) == AudioTrack.SUCCESS && current())
        startedAt = now()
        fresh.play()
        check(fresh.playState == AudioTrack.PLAYSTATE_PLAYING && current())
    }

    fun ramp(current: () -> Boolean): Boolean {
        val owned = track ?: return false
        check(current())
        val elapsed = now() - startedAt
        check(elapsed >= 0 && elapsed < MAXIMUM_MS)
        // VolumeShaper.Configuration.LINEAR_RAMP is one second. Apply the same
        // own-player envelope on API24 too, at AOSP AsyncRingtonePlayer's 50ms
        // update cadence. No reflection or system alarm-volume modification.
        check(owned.volume((elapsed.toFloat() / RAMP_MS).coerceIn(0f, 1f)) == AudioTrack.SUCCESS)
        return elapsed >= RAMP_MS
    }

    fun close() {
        if (closed) return
        val owned = track
        if (owned != null) {
            if (owned.playState != AudioTrack.PLAYSTATE_STOPPED) owned.stop()
            owned.release() // A throw keeps the original reference for retry.
            track = null
        }
        closed = true
    }

    companion object {
        const val RATE = 44100
        const val MAXIMUM_MS = 120_000L // Apple Find My play-sound bound.
        const val RAMP_MS = 1_000L // Android LINEAR_RAMP.
        const val RAMP_UPDATE_MS = 50L // AOSP AsyncRingtonePlayer.
        // Same original standard PCM synthesis as FindingFeedbackPolicy. The
        // one-second cadence is Dowser ClickCadence.slowestInterval, not RSSI.
        internal fun pulse(frames: Int = RATE): ShortArray = ShortArray(frames.also {
            require(it in RATE * 12 / 1000..RATE)
        }).also { pcm ->
            for (frame in 0 until RATE * 12 / 1000) {
                val time = frame.toDouble() / RATE
                pcm[frame] = (32767 * 0.6 * exp(-320 * time) * sin(2 * PI * 2000 * time)).roundToInt().toShort()
            }
        }
    }
}

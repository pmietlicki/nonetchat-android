package fr.pmietlicki.nonetchat

import android.media.AudioManager
import android.media.AudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal interface AlarmVolume {
    val fixed: Boolean
    val maximum: Int
    var index: Int
}

internal class AndroidAlarmVolume(private val audio: AudioManager) : AlarmVolume {
    override val fixed get() = audio.isVolumeFixed
    override val maximum get() = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
    override var index: Int
        get() = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        set(value) { audio.setStreamVolume(AudioManager.STREAM_ALARM, value, 0) }
}

/** One foreground gesture, serialized on the activity thread. Never changes
 * the ringer mode, audio routing or interruption policy. */
internal class SosWhistlePlayer(
    private val alarm: AlarmVolume,
    private val create: () -> FindingTrack = { AndroidFindingTrack.whistle() },
) {
    private var track: FindingTrack? = null
    private var original: Int? = null
    private var retired = false

    /** False means a running output with an unconfirmed maximum. A failed
     * start throws and its owner still has to close the original resources. */
    fun start(bytes: ByteArray, visible: () -> Boolean): Boolean {
        check(!retired && track == null && bytes.size == FRAMES * 2 && visible())
        val pcm = ShortArray(FRAMES)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        val output = create()
        track = output
        check(output.state == AudioTrack.STATE_NO_STATIC_DATA || output.state == AudioTrack.STATE_INITIALIZED)
        check(output.write(pcm) == FRAMES && output.state == AudioTrack.STATE_INITIALIZED)
        check(output.loop(FRAMES, -1) == AudioTrack.SUCCESS)
        check(output.volume(1f) == AudioTrack.SUCCESS && visible() && !retired)
        val maximum = alarm.maximum
        val before = alarm.index
        check(before in 0..maximum)
        val fixed = alarm.fixed
        if (!fixed && before != maximum) {
            // The setter can fail after a change. Reserve restoration first.
            original = before
            try {
                alarm.index = maximum
            } catch (_: SecurityException) {
                // System policy prevails. Do not ask for notification access.
            }
        }
        val confirmed = alarm.index == maximum && maximum > 0 && !fixed
        check(visible() && !retired)
        output.play()
        check(output.playState == AudioTrack.PLAYSTATE_PLAYING && visible() && !retired)
        return confirmed
    }

    /** Release and restore independently. A failed step stays reserved for
     * retry, including when Dart is suspended during a window transition. */
    fun close(): Boolean {
        retired = true
        track?.let { output ->
            try {
                if (output.playState != AudioTrack.PLAYSTATE_STOPPED) output.stop()
            } catch (_: Exception) {
                // release() also stops playback and must still be attempted.
            }
            try {
                output.release()
                track = null
            } catch (_: Exception) {
                // Retry only this track.
            }
        }
        original?.let { before ->
            try {
                if (alarm.index != before) alarm.index = before
                if (alarm.index == before) original = null
            } catch (_: Exception) {
                // Retain the saved index until a matching readback.
            }
        }
        return track == null && original == null
    }

    companion object {
        // lib/platform/local_pcm_wave.dart and synthesizeWhistle().
        const val RATE = 16_000
        const val FRAMES = RATE * 2
    }
}

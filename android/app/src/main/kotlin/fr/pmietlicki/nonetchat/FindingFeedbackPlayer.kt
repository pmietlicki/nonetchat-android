package fr.pmietlicki.nonetchat

import android.media.AudioTrack
import android.media.AudioAttributes
import android.os.SystemClock
import kotlin.math.roundToLong

/** A foreground seeker's finite original PCM. The enclosing owner serializes
 * calls and fences the exact page/account before IO and during native cleanup.
 * No permission, capture, system volume or global audio routing is changed. */
internal class FindingFeedbackPlayer(
    private val create: (Int) -> FindingTrack = {
        AndroidFindingTrack(it, AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
    },
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private var track: FindingTrack? = null
    var closed = false
        private set
    var endsAtMs = 0L
        private set

    fun start(band: Int, deadlineMs: Long, current: () -> Boolean) {
        check(!closed && track == null && current())
        val opened = now()
        fun remaining(): Long {
            val at = now()
            check(current() && at >= opened && deadlineMs > at)
            return (deadlineMs - at).also { check(it <= MAXIMUM_MS) }
        }
        val frames = frames(band)
        remaining() // Validate before acquiring any native resource.
        val owned = create(frames)
        track = owned // Every partial IO failure retains this original track.
        check((owned.state == AudioTrack.STATE_NO_STATIC_DATA ||
            owned.state == AudioTrack.STATE_INITIALIZED) && current())
        val pcm = FindingRingPlayer.pulse(frames)
        check(owned.write(pcm) == pcm.size)
        check(owned.state == AudioTrack.STATE_INITIALIZED && current())
        check(owned.volume(1f) == AudioTrack.SUCCESS)
        // Budget from the original monotonic deadline AFTER allocation/write.
        // One ms accounts for native clock quantization, not an added timeout.
        val plays = (remaining() - 1) * RATE / (frames * 1000L)
        check(plays in 1..Int.MAX_VALUE.toLong())
        check(owned.loop(frames, plays.toInt() - 1) == AudioTrack.SUCCESS)
        check(plays * frames * 1000L <= remaining() * RATE)
        val startedAt = now()
        owned.play()
        check(owned.playState == AudioTrack.PLAYSTATE_PLAYING && current())
        endsAtMs = minOf(deadlineMs,
            startedAt + (plays * frames * 1000L + RATE - 1) / RATE)
    }

    fun close() {
        if (closed) return
        val owned = track
        if (owned != null) {
            if (owned.playState != AudioTrack.PLAYSTATE_STOPPED) owned.stop()
            owned.release() // Uncertain release stays owned for explicit retry.
            track = null
        }
        closed = true
    }

    companion object {
        const val RATE = FindingRingPlayer.RATE
        const val MAXIMUM_MS = 20_000L // FindingPolicy.searchLease.
        /** Same factual Dowser interpolation as FindingFeedbackPolicy.interval.
         * Round a cadence UP to a native frame, never above its audible rate. */
        internal fun frames(band: Int): Int {
            val threshold = when (band) {
                0 -> -95
                1 -> -70 // FindingSignalFilter.warmThreshold, Bitchat.
                2 -> -55 // FindingSignalFilter.hotThreshold, Bitchat.
                else -> error("Unknown finding signal band")
            }
            val micros = 1_000_000L - (930_000.0 * (threshold + 95) / 45).roundToLong()
            return ((micros * RATE + 999_999) / 1_000_000).toInt()
        }
    }
}

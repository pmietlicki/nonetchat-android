package fr.pmietlicki.nonetchat

/** Immutable pulse admission, published atomically by the main-thread owner. */
internal data class FindingFeedbackPulse(val sequence: Long, val band: Int, val until: Long)

/** Local source purpose. No history or remote grant is created here. A stale
 * sample silences output without reviving a retired page/engine/account. */
internal class FindingFeedbackWindow(private val now: () -> Long) {
    private var at = now()
    private var pulse: FindingFeedbackPulse? = null
    var retired = false
        private set
    var sequence = -1L
        private set

    fun update(next: Long, band: Int?, remainingMs: Long, deadlineMs: Long?) {
        check(!retired)
        require(next in 0..0xffffffffL && next > sequence)
        val current = now()
        if (current < at || current < 0) { retire(); error("Native finding clock retired") }
        val candidate = if (band == null) {
            require(remainingMs == 0L && deadlineMs == null)
            null
        } else {
            require(band in 0..2 && remainingMs in 1..FindingFeedbackPlayer.MAXIMUM_MS &&
                current <= Long.MAX_VALUE - remainingMs && deadlineMs != null && deadlineMs >= 0)
            // A queued IPC may already have expired. It may silence this
            // original purpose, never allocate/play a new full-length output.
            require(deadlineMs <= current || deadlineMs - current <= FindingFeedbackPlayer.MAXIMUM_MS)
            minOf(current + remainingMs, deadlineMs).takeIf { it > current }
                ?.let { FindingFeedbackPulse(next, band, it) }
        }
        at = current
        sequence = next
        pulse = candidate
    }

    fun snapshot(): FindingFeedbackPulse? {
        if (retired) return null
        val current = now()
        if (current < at || current < 0) { retire(); return null }
        at = current
        if (pulse?.until?.let { current >= it } == true) pulse = null
        return pulse
    }

    fun retire() { retired = true; pulse = null }
}

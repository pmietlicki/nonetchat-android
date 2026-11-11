package fr.pmietlicki.nonetchat

/** Main-thread, session-local indication lease. The graph passes remaining time,
 * never a sender timestamp. Expired/retired objects cannot renew or activate. */
internal class FindingSearchWindow(
    sequence: Long,
    remainingMs: Long,
    absoluteDeadlineMs: Long? = null,
    private val now: () -> Long,
) {
    companion object {
        // FindingPolicy.searchLease / NoiseSessionPolicy.responderTimeout.
        const val MAXIMUM_MS = 20_000L
        private const val MAXIMUM_SEQUENCE = 0xffffffffL
    }
    private var retired = false
    private var observed = false
    private var admitted = now()
    private var until = deadline(admitted, remainingMs, absoluteDeadlineMs)
    var sequence: Long = sequence
        private set
    init { require(sequence in 0..MAXIMUM_SEQUENCE) }

    private fun deadline(at: Long, remaining: Long, absolute: Long? = null): Long {
        require(at >= 0 && remaining in 1..MAXIMUM_MS && at <= Long.MAX_VALUE - remaining)
        if (absolute != null) require(absolute > at && absolute - at <= MAXIMUM_MS)
        return minOf(at + remaining, absolute ?: Long.MAX_VALUE)
    }
    private fun remainingAt(at: Long): Long {
        if (retired) return 0
        if (at < admitted || at >= until) { retire(); return 0 }
        return until - at
    }
    val remaining: Long get() = remainingAt(now())
    val current get() = remaining > 0
    val active get() = current && observed
    fun activate(): Boolean {
        if (!current) return false
        observed = true
        return true
    }
    fun renew(nextSequence: Long, remainingMs: Long, absoluteDeadlineMs: Long? = null): Boolean {
        require(nextSequence in 0..MAXIMUM_SEQUENCE)
        require(remainingMs in 1..MAXIMUM_MS)
        val at = now()
        if (remainingAt(at) == 0L || nextSequence <= sequence) return false
        val nextDeadline = deadline(at, remainingMs, absoluteDeadlineMs)
        // Only a strictly newer command may replace the admitted deadline.
        admitted = at
        until = nextDeadline
        sequence = nextSequence
        return true
    }
    fun retire() { retired = true; observed = false }
}

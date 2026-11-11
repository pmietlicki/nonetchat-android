package fr.pmietlicki.nonetchat

/** Receiver-local time only. A reboot restores a remaining budget, never UTC. */
internal data class ArrivalDeadline(
    val revision: Int,
    val boot: Int,
    val deadlineElapsed: Long,
    val savedRemaining: Long,
    val emitted: Boolean = false,
) {
    init {
        require(revision >= 0 && boot >= -1 && deadlineElapsed >= 0L &&
            savedRemaining in 0L..MAXIMUM_DELAY_MS)
    }
    fun remaining(currentBoot: Int, elapsed: Long): Long =
        if (currentBoot == boot && boot >= 0) (deadlineElapsed - elapsed).coerceAtLeast(0L)
        else savedRemaining

    fun checkpoint(currentBoot: Int, elapsed: Long) = copy(
        boot = currentBoot,
        deadlineElapsed = elapsed + remaining(currentBoot, elapsed),
        savedRemaining = remaining(currentBoot, elapsed),
    )

    fun update(nextRevision: Int, remaining: Long, currentBoot: Int, elapsed: Long): ArrivalDeadline {
        require(nextRevision >= 0 && remaining in 0L..MAXIMUM_DELAY_MS)
        if (nextRevision < revision) return this
        if (nextRevision == revision) return checkpoint(currentBoot, elapsed)
        return create(nextRevision, remaining, currentBoot, elapsed)
    }

    companion object {
        // Existing 24-hour queue lifetime + Apple Check In's response grace.
        const val MAXIMUM_DELAY_MS = (24L * 60L + 15L) * 60_000L
        fun create(revision: Int, remaining: Long, boot: Int, elapsed: Long): ArrivalDeadline {
            require(revision >= 0 && remaining in 0L..MAXIMUM_DELAY_MS &&
                elapsed in 0L..(Long.MAX_VALUE - MAXIMUM_DELAY_MS))
            return ArrivalDeadline(revision, boot, elapsed + remaining, remaining)
        }
    }
}

package fr.pmietlicki.nonetchat

/** Native option generation and single hardware slot. A retired slot remains
 * reserved until the caller has positively drained its original participant.
 * This class checks local admission only; it grants no contact permission. */
internal class FindingUwbGate(private val now: () -> Long,
    // FindingPolicy.maximumWork / FindingPlugin.MAXIMUM_SEARCHES.
    private val maximumRetired: Int = 1000) {
    private class Active(val binding: FindingUwbScope, var deadline: Long) {
        var retired = false
    }
    private var active: Active? = null
    private val tokens = mutableMapOf<String, Long>()
    private var lastClock: Long? = null
    private var clockBroken = false
    var enabled = false
        private set
    var revision = 0L
        private set
    init { require(maximumRetired > 0) }
    val held get() = active != null
    private fun clock(): Long? {
        if (clockBroken) return null
        val at = try { now() } catch (_: Exception) { null }
        if (at == null || at < 0 || lastClock?.let { at < it } == true) {
            clockBroken = true
            active?.let { retire(it.binding) }
            return null
        }
        lastClock = at
        return at
    }
    fun setEnabled(value: Boolean): Long {
        if (enabled == value) return revision
        check(revision < Long.MAX_VALUE)
        revision++
        enabled = value
        if (!value) active?.let { retire(it.binding) }
        return revision
    }
    private fun validDeadline(at: Long, deadline: Long) {
        require(deadline > at && deadline - at <= FindingSearchWindow.MAXIMUM_MS)
    }
    fun reserve(binding: FindingUwbScope, deadline: Long) {
        check(enabled && binding.optionRevision == revision && active == null)
        val at = clock() ?: error("UWB clock unavailable")
        validDeadline(at, deadline)
        tokens.entries.removeAll { it.value <= at }
        check(binding.token !in tokens && tokens.size < maximumRetired)
        active = Active(binding, deadline)
    }
    fun current(binding: FindingUwbScope): Boolean {
        val original = active ?: return false
        if (!original.binding.matches(binding) || original.retired || !enabled || binding.optionRevision != revision) return false
        val at = clock() ?: return false
        if (at >= original.deadline) { retire(binding); return false }
        return true
    }
    fun renew(binding: FindingUwbScope, deadline: Long) {
        check(current(binding))
        val at = clock() ?: error("UWB clock unavailable")
        validDeadline(at, deadline)
        active!!.deadline = deadline
    }
    fun retire(binding: FindingUwbScope) {
        val original = active?.takeIf { it.binding.matches(binding) } ?: error("Foreign UWB owner")
        original.retired = true
        tokens[binding.token] = original.deadline
    }
    /** Only after positive participant/SDK/callback drain. No clock read here:
     * a broken clock must never prevent releasing already closed hardware. */
    fun release(binding: FindingUwbScope) {
        val original = active?.takeIf { it.binding.matches(binding) } ?: error("Foreign UWB owner")
        check(original.retired)
        active = null
    }
}

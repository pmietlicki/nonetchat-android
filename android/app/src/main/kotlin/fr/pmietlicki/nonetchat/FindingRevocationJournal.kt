package fr.pmietlicki.nonetchat

import java.util.Collections

/** Private local intent, never a radio message, locator or permission grant. */
internal data class FindingRevocation(
    val account: String,
    val key: String,
    val grant: String,
    val revision: Long,
) {
    init {
        require(FINGERPRINT.matches(account) && FINGERPRINT.matches(key) &&
            NONCE.matches(grant) && revision in 0..0xffffffffL)
    }
    override fun toString() = "Finding revocation"
    companion object {
        private val FINGERPRINT = Regex("^[0-9a-f]{64}$")
        private val NONCE = Regex("^[A-Za-z0-9_-]{24}$")
    }
}

/** Main-context policy only; no storage, timers, SDK calls or registration.
 * An adapter reads/writes off-thread and returns the exact original operation.
 * An unknown write keeps the barriers and requires an explicit read + rewrite.
 * No pending intent may be discarded to admit another one under quota pressure.
 */
internal class FindingRevocationJournal(
    val account: String,
    private val maximum: Int = 1000,
    private val maximumPerContact: Int = 100,
) {
    // FindingPolicy.maximumWork / maximumPerContact (existing private budgets).
    init {
        require(Regex("^[0-9a-f]{64}$").matches(account) &&
            maximum > 0 && maximumPerContact in 1..maximum)
    }
    internal class Write internal constructor(
        records: Set<FindingRevocation>,
        acknowledgments: Set<FindingRevocation>,
    ) {
        val records: List<FindingRevocation> = Collections.unmodifiableList(records.toList())
        internal val acknowledged: Set<FindingRevocation> = Collections.unmodifiableSet(acknowledgments.toSet())
    }
    private val records = linkedSetOf<FindingRevocation>()
    private val acknowledged = mutableSetOf<FindingRevocation>()
    private var persisted: Set<FindingRevocation> = emptySet()
    private var loaded = false
    private var failed = false
    private var forceWrite = false
    private var active: Write? = null
    val pending: List<FindingRevocation> get() = records.toList()
    val writing get() = active != null
    val readable get() = loaded && !failed
    fun durable(value: FindingRevocation): Boolean = loaded && !failed && value in persisted
    private fun desired() = records.filterNot { it in acknowledged }.toSet()
    val dirty get() = forceWrite || acknowledged.isNotEmpty() || desired() != persisted
    val available get() = loaded && !failed && active == null && !dirty

    private fun validate(values: Collection<FindingRevocation>) {
        require(values.size <= maximum && values.all { it.account == account })
        require(values.groupingBy { it.key }.eachCount().values.all { it <= maximumPerContact })
    }

    /** Initial load or an explicit retry, never a passive policy observation. */
    fun load(snapshot: List<FindingRevocation>) {
        check(active == null)
        loaded = false // A failed read/adoption cannot preserve old admission.
        validate(snapshot)
        val merged = (records + snapshot).toSet()
        validate(merged)
        records.addAll(snapshot)
        persisted = snapshot.toSet()
        loaded = true
        failed = false
        // forceWrite survives an ambiguous commit, even if read-back matches.
    }

    /** Reserve synchronously before the adapter starts any persistence IO. */
    fun record(value: FindingRevocation) {
        require(value.account == account)
        if (value in records || value in acknowledged) return
        val next = records + value
        try { validate(next) }
        catch (error: Exception) {
            failed = true // The native caller retains this unadmitted action.
            throw error
        }
        records.add(value)
    }

    /** Only after scoped SQL has withdrawn this exact original grant, or has
     * durably proved it superseded. It never withdraws a newer authorization. */
    fun acknowledge(value: FindingRevocation) {
        require(value.account == account)
        check(value in records)
        acknowledged.add(value)
    }

    fun allows(key: String, grant: String, revision: Long): Boolean = available &&
        records.none { it.key == key && it.grant == grant && it.revision == revision }

    fun prepareWrite(): Write? {
        check(loaded && !failed)
        check(active == null)
        if (!dirty) return null
        val write = Write(desired(), acknowledged)
        active = write // Publish before synchronous/reentrant adapter work.
        return write
    }

    /** A duplicate/foreign completion never adopts state or releases a barrier. */
    fun finish(write: Write, committed: Boolean): Boolean {
        if (active !== write) return false
        active = null
        if (!committed) {
            failed = true
            forceWrite = true
            return true
        }
        persisted = write.records.toSet()
        for (value in write.acknowledged) {
            records.remove(value)
            acknowledged.remove(value)
        }
        failed = false
        forceWrite = false
        return true
    }
}

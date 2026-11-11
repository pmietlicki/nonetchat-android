package fr.pmietlicki.nonetchat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

internal interface FindingRevocationStore {
    suspend fun read(): List<FindingRevocation>
    suspend fun write(value: FindingRevocationJournal.Write)
}

/** Actual filesystem IO stays off Main. The controller serializes this adapter. */
internal class FindingRevocationFileStore(private val files: FindingRevocationFiles) : FindingRevocationStore {
    override suspend fun read() = withContext(Dispatchers.IO) { files.read() }
    override suspend fun write(value: FindingRevocationJournal.Write) =
        withContext(Dispatchers.IO) { files.write(value) }
}

/** Main-context owner, not a permission source. The native bridge must validate
 * the original engine/account and owned peer scope before record/acknowledge.
 * No passive retry or timer; an uncertain original operation stays owned.
 */
internal class FindingRevocationController(
    account: String,
    private val scope: CoroutineScope,
    private val store: FindingRevocationStore,
    private val changed: () -> Unit = {},
    maximum: Int = 1000,
    maximumPerContact: Int = 100,
) {
    private val journal = FindingRevocationJournal(account, maximum, maximumPerContact)
    private val refused = linkedSetOf<FindingRevocation>()
    private val maximumRefused = maximum // Existing native work bound, no extra queue budget.
    private var initial: Deferred<Unit>? = null
    private var operation: Deferred<Unit>? = null
    private var loaded = false
    private var retired = false
    private var closed = false
    private var untracked = false
    var failure: Throwable? = null
        private set
    val pending: List<FindingRevocation> get() = (journal.pending + refused).distinct()
    val available get() = !retired && !closed && failure == null && refused.isEmpty() &&
        !untracked && journal.available && operation?.isCompleted != false
    val inFlight get() = operation?.isCompleted == false
    // Known in-memory negatives fence their original scopes during persistence.
    // A healthy pending write need not end another contact's admitted search.
    val usable get() = !retired && !closed && failure == null && refused.isEmpty() &&
        !untracked && journal.readable
    fun notWithdrawn(value: FindingRevocation) = usable && value.account == journal.account &&
        pending.none { it == value }
    fun durable(value: FindingRevocation) = journal.durable(value)
    fun allows(value: FindingRevocation) = available && value.account == journal.account &&
        journal.allows(value.key, value.grant, value.revision)
    private fun notifyChanged() { try { changed() } catch (_: Throwable) {} }
    private fun failed(error: Throwable): Deferred<Unit> =
        scope.async { throw error }

    /** Initialization is cached, including failure. Only retry explicitly reloads. */
    fun ready(): Deferred<Unit> {
        initial?.let { return it }
        check(!closed)
        return pump(reload = true).also { initial = it }
    }

    /** Reserve before IO. Retirement closes positives but cannot discard an
     * already-owned local withdrawal admitted while its native scope drains. */
    fun record(value: FindingRevocation): Deferred<Unit> {
        check(!closed)
        require(value.account == journal.account)
        try { journal.record(value) }
        catch (error: Throwable) {
            if (refused.size < maximumRefused || value in refused) refused.add(value)
            else untracked = true // Never reopen on an operation outside the native bound.
            failure = error
            notifyChanged()
            return failed(error)
        }
        notifyChanged()
        val error = failure
        if (error != null) return failed(error)
        return pump(reload = !loaded)
    }

    /** The bridge obtains this proof only after its scoped SQL transaction.
     * A refused, unpersisted action can also finish through that durable proof. */
    fun acknowledge(value: FindingRevocation): Deferred<Unit> {
        check(!closed)
        require(value.account == journal.account)
        val wasRefused = refused.remove(value)
        if (value in journal.pending) journal.acknowledge(value)
        else check(wasRefused)
        notifyChanged()
        return pump(reload = failure != null || !loaded)
    }

    /** A new explicit retry joins current IO or starts one reconciliation. */
    fun retry(): Deferred<Unit> {
        check(!closed)
        return pump(reload = true).also { initial = it }
    }

    private suspend fun flush() {
        while (journal.dirty) {
            val write = journal.prepareWrite() ?: break
            try {
                store.write(write)
                check(journal.finish(write, true))
            } catch (error: Throwable) {
                journal.finish(write, false)
                throw error
            }
        }
    }
    private fun pump(reload: Boolean): Deferred<Unit> {
        operation?.let { if (!it.isCompleted) return it }
        check(!closed)
        lateinit var next: Deferred<Unit>
        next = scope.async(start = CoroutineStart.LAZY) {
            try {
                if (reload || !loaded) {
                    val snapshot = store.read()
                    journal.load(snapshot)
                    loaded = true
                }
                // SQL-backed acknowledgments may first free a full journal.
                flush()
                for (value in refused.toList()) {
                    journal.record(value)
                    refused.remove(value)
                }
                flush()
                check(!untracked)
                failure = null
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally { notifyChanged() }
        }
        operation = next // Reserve before synchronous/reentrant store completion.
        next.invokeOnCompletion {
            if (operation === next) operation = null
            notifyChanged()
        }
        next.start()
        return next
    }
    fun retire() {
        retired = true
        notifyChanged()
    }
    suspend fun close() {
        retire()
        while (true) {
            val active = operation ?: break
            try { active.await() }
            catch (error: Throwable) {
                if (journal.dirty || refused.isNotEmpty() || untracked) throw error
            }
        }
        check(!journal.dirty && refused.isEmpty() && !untracked) { "Finding withdrawal remains owned" }
        closed = true // Durable pending rows may be replayed by the next native owner.
    }
}

/** One original notification's negative witness. A successful SQL withdrawal
 * can complete the privacy action even while native journal cleanup is unknown.
 * The latter still retains its controller/profile until its own positive drain.
 */
internal class FindingRevocationWitness(
    val value: FindingRevocation,
    private val journal: FindingRevocationController,
) {
    private val recording = journal.record(value) // Synchronous reservation.
    private var sqlKnown = false
    fun acknowledgeSql() { sqlKnown = true }
    suspend fun awaitDurable() {
        if (sqlKnown) return
        try { recording.await() }
        catch (error: Throwable) {
            if (!sqlKnown && !journal.durable(value)) throw error
        }
        check(sqlKnown || journal.durable(value)) { "Finding withdrawal unconfirmed" }
    }
}

/** A local action may arrive while notification-removal readback is pending.
 * Recheck that exact witness after the await; a late withdrawal must not escape
 * through an earlier Stop's cleanup. Failure restores the owned indication.
 */
internal suspend fun drainFindingRevocationNotice(
    witness: () -> FindingRevocationWitness?,
    remove: suspend () -> Unit,
    restore: () -> Unit,
) {
    try {
        do {
            val original = witness()
            original?.awaitDurable()
            remove()
        } while (original !== witness())
    } catch (error: Throwable) {
        if (witness() != null) {
            try { restore() } catch (restoreError: Throwable) { error.addSuppressed(restoreError) }
        }
        throw error
    }
}

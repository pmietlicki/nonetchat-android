package fr.pmietlicki.nonetchat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** The original session's adapter. Construction reserves metadata only.
 * fence stops callback admission synchronously, without asserting radio release.
 * close drains every original SDK call/callback and returns only on positive
 * release. A failure retains the same adapter for an explicit later retry. */
internal interface FindingUwbBackend {
    suspend fun start()
    fun fence()
    suspend fun close()
}

/** Main-confined native ownership, independent of FiRa parameters and hardware.
 * The caller supplies the original current indication or acknowledged foreground
 * search; this object never grants permission or resumes a retired session. */
internal class FindingUwbOperation(
    private val scope: CoroutineScope,
    private val backend: FindingUwbBackend,
    private val authorized: () -> Boolean,
    private val window: FindingSearchWindow,
) {
    private var retired = false
    private var ready = false
    private var starting: Deferred<Unit>? = null
    private var fenceFailure: Exception? = null
    var closed = false
        private set
    val lastFenceFailure get() = fenceFailure
    val sequence get() = window.sequence
    val current: Boolean get() {
        if (retired || closed) return false
        val live = try { window.current && authorized() } catch (_: Exception) { false }
        if (!live) retire()
        return live
    }

    private val cleanup = FindingCleanup(scope) {
        retire()
        // Never cancel this original call: an SDK may finish starting after its
        // caller was cancelled. Even a partial/failed start still needs close.
        try { starting?.await() } catch (_: Exception) { /* Close the owned adapter. */ }
        backend.close()
        closed = true
    }

    fun start(): Deferred<Unit> {
        starting?.let { return it }
        check(current)
        val task = scope.async(start = CoroutineStart.LAZY) {
            try {
                check(current)
                backend.start()
                check(current) // Late completion cannot report a retired owner ready.
                ready = true
            } catch (error: Exception) {
                retire()
                throw error
            }
        }
        starting = task // Publish before a synchronous SDK callback can retire.
        task.start()
        return task
    }

    fun renew(nextSequence: Long, remainingMs: Long, deadlineMs: Long): Boolean {
        if (!current) return false
        return window.renew(nextSequence, remainingMs, deadlineMs)
    }

    /** Invoked inside the original SDK callback before exposing any sample. */
    fun admitsSample(): Boolean = current && ready

    fun retire() {
        if (retired) return
        retired = true
        ready = false
        window.retire()
        try { backend.fence() } catch (error: Exception) { fenceFailure = error }
    }

    fun close(attempt: Int? = null): Deferred<Unit> {
        retire()
        return cleanup.request(attempt)
    }
}

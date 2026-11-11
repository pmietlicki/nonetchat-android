package fr.pmietlicki.nonetchat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** One main-confined native participant through preparation, start and drain.
 * The host reserves it before calling prepare/start. The backend factory only
 * reserves metadata: only FindingUwbOperation may start the physical session.
 * Native policy/lifecycle/option callbacks call retire immediately, including
 * while metadata Tasks wait. Close never cancels those original Tasks. */
internal class FindingUwbParticipant(private val scope: CoroutineScope,
    private val preparation: FindingUwbPreparation,
    private val window: FindingSearchWindow,
    private val allowed: () -> Boolean,
    private val createBackend: (FindingUwbRadioParameters) -> FindingUwbBackend,
    private val drainCallbacks: suspend () -> Unit,
    private val beforePrepare: suspend () -> Unit = {}) {
    private var retired = false
    private var preparing: Deferred<FindingUwbLocalParameters>? = null
    private var starting: Deferred<Unit>? = null
    private var operation: FindingUwbOperation? = null
    private var peer: ByteArray? = null
    private var key: ByteArray? = null
    private var nativeCloseAttempt = -1
    var closed = false
        private set
    val current: Boolean get() {
        if (retired || closed) return false
        val live = try { window.current && allowed() && preparation.current }
            catch (_: Exception) { false }
        if (!live) retire()
        return live
    }
    val sequence get() = window.sequence
    private val cleanup = FindingCleanup(scope) {
        retire()
        try { preparing?.await() } catch (_: Exception) { /* Drain a partial read. */ }
        try { starting?.await() } catch (_: Exception) { /* Drain a partial start. */ }
        val original = operation
        if (original != null && !original.closed) {
            check(nativeCloseAttempt < Int.MAX_VALUE)
            original.close(++nativeCloseAttempt).await()
            check(original.closed)
        }
        drainCallbacks()
        peer?.fill(0); key?.fill(0)
        peer = null; key = null
        closed = true
    }

    fun prepare(): Deferred<FindingUwbLocalParameters> {
        check(current)
        preparing?.let { return it }
        val task = scope.async(start = CoroutineStart.LAZY) {
            try {
                check(current)
                beforePrepare() // Held even when a target indication is still pending.
                check(current)
                preparation.prepare().also { check(current) }
            } catch (error: Exception) { retire(); throw error }
        }
        preparing = task
        task.start()
        return task
    }

    fun start(peerAddress: ByteArray, sessionKey: ByteArray): Deferred<Unit> {
        check(current)
        require(peerAddress.size == 2 || peerAddress.size == 8)
        require(sessionKey.size == 16)
        starting?.let {
            check(peerAddress.contentEquals(peer) && sessionKey.contentEquals(key))
            return it
        }
        peer = peerAddress.copyOf(); key = sessionKey.copyOf()
        val task = scope.async(start = CoroutineStart.LAZY) {
            try {
                val local = prepare().await()
                check(current)
                val configuration = FindingUwbRadioParameters(peer!!, key!!,
                    local.channel.number, local.channel.preamble)
                val backend = createBackend(configuration)
                val original = FindingUwbOperation(scope, backend, { current }, window)
                operation = original // Before a synchronous/partial SDK start.
                check(current)
                original.start().await()
                check(current)
            } catch (error: Exception) { retire(); throw error }
        }
        starting = task
        task.start()
        return task
    }

    fun admitsSample() = current && operation?.admitsSample() == true
    fun renew(nextSequence: Long, remainingMs: Long, deadlineMs: Long): Boolean =
        current && window.renew(nextSequence, remainingMs, deadlineMs)
    fun retire() {
        if (retired) return
        retired = true
        window.retire()
        preparation.retire()
        operation?.retire()
    }
    fun close(attempt: Int? = null): Deferred<Unit> {
        retire()
        return cleanup.request(attempt)
    }
}

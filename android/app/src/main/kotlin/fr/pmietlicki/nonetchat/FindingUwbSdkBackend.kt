package fr.pmietlicki.nonetchat

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred

internal data class FindingUwbRawReading(val distance: Double, val azimuth: Double?,
    val elevation: Double?, val observedNanos: Long)

/** A non-cancelling wait on the original SDK Task, never a release attestation. */
internal fun interface FindingUwbSdkCall { suspend fun await() }
internal interface FindingUwbSdkObserver {
    fun initialized()
    fun reading(value: FindingUwbRawReading)
    fun suspended()
    fun failed()
}
internal interface FindingUwbSdk {
    fun start(observer: FindingUwbSdkObserver): FindingUwbSdkCall
    fun stop(observer: FindingUwbSdkObserver): FindingUwbSdkCall
}

/** Original SDK session/callback owner. The executor must be this host's serial
 * main executor. Only primitives cross its callback boundary; readings coalesce
 * in one slot. The Google adapter validates its original peer before delivery. */
internal class FindingUwbSdkBackend(
    private val sdk: FindingUwbSdk,
    private val executor: Executor,
    private val nowNanos: () -> Long,
    private val allowed: () -> Boolean,
    private val onReading: (FindingUwbRawReading) -> Unit,
    private val onEnded: () -> Unit,
) : FindingUwbBackend {
    private val retired = AtomicBoolean(false)
    private val initialized = AtomicBoolean(false)
    private val endedQueued = AtomicBoolean(false)
    private val readingQueued = AtomicBoolean(false)
    private val pending = AtomicReference<FindingUwbRawReading?>(null)
    private val samples = Any()
    private var observed = -1L // samples lock only.
    private val callbackFailure = AtomicReference<Exception?>(null)
    private val terminal = CompletableDeferred<Unit>()
    private var attempted = false // Main executor only.
    private var starting: FindingUwbSdkCall? = null // Retained through close.
    var closed = false
        private set
    val lastCallbackFailure get() = callbackFailure.get()

    private fun live(): Boolean {
        if (retired.get() || closed) return false
        val accepted = try { allowed() } catch (_: Exception) { false }
        if (!accepted) { fence(); ended() }
        return accepted
    }
    private fun ended() {
        if (!endedQueued.compareAndSet(false, true)) return
        try { executor.execute {
            try { onEnded() } catch (error: Exception) { callbackFailure.set(error) }
        } }
        catch (error: Exception) { terminal.completeExceptionally(error) }
    }
    private val observer = object : FindingUwbSdkObserver {
        override fun initialized() {
            if (!retired.get()) initialized.set(true)
        }
        override fun reading(value: FindingUwbRawReading) {
            if (retired.get() || !initialized.get()) return
            val now = try { nowNanos() } catch (_: Exception) { failed(); return }
            if (!value.distance.isFinite() || value.distance < 0 ||
                value.azimuth?.let { !it.isFinite() || it < -180 || it > 180 } == true ||
                value.elevation?.let { !it.isFinite() || it < -90 || it > 90 } == true ||
                value.observedNanos < 0 || now < value.observedNanos ||
                now - value.observedNanos >= FindingSearchWindow.MAXIMUM_MS * 1_000_000L) {
                failed(); return
            }
            val action = synchronized(samples) {
                when {
                    retired.get() || value.observedNanos == observed -> 0
                    value.observedNanos < observed -> -1
                    else -> {
                        observed = value.observedNanos
                        pending.set(value)
                        if (readingQueued.compareAndSet(false, true)) 2 else 1
                    }
                }
            }
            if (action == -1) { failed(); return }
            if (action == 2) {
                try {
                    executor.execute {
                        val latest = synchronized(samples) {
                            val next = pending.getAndSet(null)
                            readingQueued.set(false)
                            next
                        }
                        if (latest != null && live()) {
                            try { onReading(latest) }
                            catch (error: Exception) { callbackFailure.set(error); failed() }
                        }
                    }
                } catch (_: Exception) { readingQueued.set(false); failed() }
            }
        }
        override fun suspended() {
            fence()
            ended() // Publish callback ownership before unblocking close.
            terminal.complete(Unit)
        }
        override fun failed() { fence(); ended() } // Not a hardware-stop witness.
    }

    override suspend fun start() {
        check(!attempted && live())
        attempted = true // Before a synchronous SDK callback or partial failure.
        val call = sdk.start(observer)
        starting = call
        call.await()
        check(live())
    }
    override fun fence() {
        retired.set(true)
        initialized.set(false)
        synchronized(samples) { pending.set(null) }
    }
    override suspend fun close() {
        fence()
        try { starting?.await() } catch (_: Exception) { /* Stop partial starts too. */ }
        if (attempted) {
            sdk.stop(observer).await()
            terminal.await() // Task completion alone does not drain its callback.
        }
        val barrier = CompletableDeferred<Unit>()
        executor.execute { barrier.complete(Unit) }
        barrier.await()
        closed = true
    }
}

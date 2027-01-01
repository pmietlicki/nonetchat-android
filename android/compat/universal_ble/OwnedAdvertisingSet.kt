package com.navideck.universal_ble

import java.util.concurrent.CancellationException

/** One original AdvertisingSet callback and its actual native drains.
 * The host publishes this owner before open(), and releases only onClosed.
 * All entry points run on the existing peripheral main handler. No timer,
 * connection permission or replacement is owned here.
 */
class OwnedAdvertisingSet<H : Any>(
    private val current: () -> Boolean,
    private val submitStart: (OwnedAdvertisingSet<H>) -> Unit,
    private val submitStop: (H, OwnedAdvertisingSet<H>) -> Unit,
    private val submitEnable: ((H, Boolean) -> Unit)? = null,
    private val onClosed: () -> Unit,
) {
    private enum class Refresh { IDLE, DISABLING, READY_TO_ENABLE, ENABLING }

    private var opened = false
    private var startSubmitted = false
    var retired = false
        private set
    private var observedStart = false
    private var observedStop = false
    private var radioStopped = false
    private var stopSubmitted = false
    private var stopFailed = false
    private var calls = 0
    private var draining = false
    private var again = false
    private var handle: H? = null
    private var startReply: ((Result<H>) -> Unit)? = null
    private var startError: Throwable? = null
    private var stopError: Throwable? = null
    private var refresh = Refresh.IDLE
    private var refreshRequested = false
    private val closers = mutableListOf<(Result<Unit>) -> Unit>()
    var firstStopError: Throwable? = null
        private set
    var firstCallbackError: Throwable? = null
        private set
    var closed = false
        private set

    fun open(done: (Result<H>) -> Unit) {
        check(!opened) { "Advertising operation already opened" }
        opened = true
        if (retired || closed) {
            deliver { done(Result.failure(CancellationException("Advertising operation retired"))) }
            return
        }
        startReply = done // Publish before the original SDK invocation.
        if (!wanted()) { drain(); return }
        startSubmitted = true
        calls++
        try {
            submitStart(this)
        } catch (error: Throwable) {
            // A synchronous exception does not prove no native work started.
            // Keep the original callback/reservation until it actually reports.
            startError = startError ?: error
            retired = true
        } finally {
            calls--
            drain()
        }
    }

    /** Only the callback captured by this original operation may call this. */
    fun started(acquired: H?, error: Throwable? = null) {
        if (closed || radioStopped) return
        if (observedStart) {
            // The SDK gives one start result per callback. A duplicate cannot
            // replace its original handle, failure or retirement decision.
            return
        }
        observedStart = true
        handle = acquired // Own even a late/failed acquisition before guards.
        startError = startError ?: error
        if (acquired == null || error != null) retired = true
        drain()
    }

    /** Stop submission alone never calls this or establishes physical closure. */
    fun stopped(acquired: H) {
        if (!closed && !radioStopped && stopSubmitted && acquired === handle) {
            observedStop = true
            drain()
        }
    }

    /** A live set is refreshed without relinquishing the original SDK handle. */
    fun refresh() {
        if (submitEnable == null || handle == null || retired || closed) return
        refreshRequested = true
        drain()
    }

    fun advertisingEnabled(acquired: H, enabled: Boolean, success: Boolean) {
        if (retired || closed || acquired !== handle) return
        val expected = when (refresh) {
            Refresh.DISABLING -> false
            Refresh.ENABLING -> true
            else -> return
        }
        if (expected != enabled) return
        refresh = if (success && !enabled) Refresh.READY_TO_ENABLE else Refresh.IDLE
        drain()
    }

    private fun updateAdvertising(acquired: H, enabled: Boolean) {
        refresh = if (enabled) Refresh.ENABLING else Refresh.DISABLING
        if (!enabled) refreshRequested = false
        calls++
        try {
            checkNotNull(submitEnable)(acquired, enabled)
        } catch (_: RuntimeException) {
            // A connection event during submission may already have requested
            // the next cycle. Without one, returning to idle does not retry.
            refresh = Refresh.IDLE
        } finally {
            calls--
        }
    }

    /** The native host confirmed the original LE adapter is no longer running. */
    fun confirmRadioStopped() {
        radioStopped = true
        retired = true
        drain()
    }

    fun close(done: (Result<Unit>) -> Unit) = finishClose(false, done)

    fun retryClose(done: (Result<Unit>) -> Unit) = finishClose(true, done)

    /** Withdraw authority before the host posts the original native stop. */
    fun retire() {
        retired = true
    }

    private fun finishClose(retry: Boolean, done: (Result<Unit>) -> Unit) {
        retire()
        if (closed) { deliver { done(Result.success(Unit)) }; return }
        if (retry && stopFailed && closers.isEmpty()) {
            // A new explicit gesture may retry the same original native stop.
            // Previously returned failures and firstStopError stay unchanged.
            stopFailed = false
            stopError = null
            if (!observedStop) stopSubmitted = false
        }
        closers.add(done)
        drain()
    }

    private fun wanted(): Boolean {
        if (retired || closed) return false
        val accepted = try { current() } catch (_: Throwable) { false }
        if (!accepted) retired = true
        return accepted && !retired && !closed // guard may reenter close().
    }

    private fun deliver(action: () -> Unit) {
        try { action() } catch (error: Throwable) {
            firstCallbackError = firstCallbackError ?: error
            retired = true
            again = true
        }
    }

    private fun drain() {
        again = true
        if (draining) return
        draining = true
        try {
            while (again) {
                again = false
                if (closed || calls != 0) continue
                wanted()
                val acquired = handle
                if (!radioStopped && retired && observedStart && acquired != null &&
                    !observedStop && !stopSubmitted && !stopFailed) {
                    stopSubmitted = true
                    calls++
                    try { submitStop(acquired, this) }
                    catch (error: Throwable) {
                        stopFailed = true
                        stopError = error
                        firstStopError = firstStopError ?: error
                    } finally {
                        calls--
                        again = true
                    }
                    continue
                }
                val reply = startReply
                if (reply != null && (radioStopped || observedStart || startError != null ||
                        retired && !startSubmitted)) {
                    startReply = null // Reentrant close cannot deliver twice.
                    val error = startError ?: if (wanted() && acquired != null) null
                        else CancellationException("Advertising operation retired")
                    deliver {
                        reply(if (error == null) Result.success(checkNotNull(acquired)) else Result.failure(error))
                    }
                    again = true
                    continue
                }
                if (stopFailed) {
                    val pending = closers.toList()
                    closers.clear()
                    val error = checkNotNull(stopError)
                    pending.forEach { callback -> deliver { callback(Result.failure(error)) } }
                    // The failed original stop retains this owner/reservation.
                    if (!radioStopped) continue
                }
                if (!retired && acquired != null) {
                    when {
                        refresh == Refresh.READY_TO_ENABLE -> updateAdvertising(acquired, true)
                        refresh == Refresh.IDLE && refreshRequested -> updateAdvertising(acquired, false)
                    }
                }
                val knownDrained = radioStopped || !startSubmitted ||
                    observedStart && (acquired == null || observedStop)
                if (retired && knownDrained) {
                    closed = true // Retire projection before release callbacks.
                    val pending = closers.toList()
                    closers.clear()
                    deliver(onClosed)
                    pending.forEach { callback -> deliver { callback(Result.success(Unit)) } }
                }
            }
        } finally {
            draining = false
        }
    }
}

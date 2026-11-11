package com.navideck.universal_ble

/** One native notification per client. All calls use the peripheral's main dispatcher.
 * The app already owns its bounded Dart queue; this gate adds no second backlog.
 * Legacy broadcasts reserve all their clients and submit sequentially.
 */
class NotificationGate<T> {
    private class Batch<T>(
        val id: Long,
        val targets: List<T>,
        val bytes: ByteArray,
        val write: (T, ByteArray) -> Boolean,
        val complete: (Result<Unit>) -> Unit,
        var index: Int = 0,
        var cancelledAfterFlight: Boolean = false,
    )

    private var serial = 0L
    private val pending = mutableMapOf<Long, Batch<T>>()
    private val owners = mutableMapOf<T, Batch<T>>()

    fun begin(
        targets: List<T>,
        bytes: ByteArray,
        write: (T, ByteArray) -> Boolean,
        complete: (Result<Unit>) -> Unit,
    ): Long? {
        if (targets.any { owners.containsKey(it) }) {
            complete(Result.failure(IllegalStateException("A notification is still in flight")))
            return null
        }
        if (targets.isEmpty()) {
            complete(Result.success(Unit))
            return null
        }
        val batch = Batch(++serial, targets.toList(), bytes.copyOf(), write, complete)
        pending[batch.id] = batch
        batch.targets.forEach { owners[it] = batch }
        advance(batch)
        return if (pending[batch.id] === batch) batch.id else null
    }

    fun sent(target: T, success: Boolean) {
        val batch = owners[target] ?: return
        if (batch.targets[batch.index] != target) return
        if (!success || batch.cancelledAfterFlight) {
            finish(batch, Result.failure(IllegalStateException("Notification failed")))
        } else if (++batch.index == batch.targets.size) {
            finish(batch, Result.success(Unit))
        } else {
            advance(batch)
        }
    }

    fun cancel(target: T) {
        val batch = owners[target] ?: return
        if (batch.targets[batch.index] == target) {
            finish(batch, Result.failure(IllegalStateException("Notification client disconnected")))
        } else if (batch.targets.drop(batch.index + 1).contains(target)) {
            // A different client's departure must not release the active radio
            // operation early and allow another notification to overlap it.
            batch.cancelledAfterFlight = true
        }
    }

    /** Expiring an older operation can never cancel a newer one. */
    fun expire(id: Long): T? {
        val batch = pending[id] ?: return null
        val target = batch.targets[batch.index]
        finish(batch, Result.failure(java.util.concurrent.TimeoutException("Notification timed out")))
        return target
    }

    fun cancelAll() {
        pending.values.toList().forEach {
            finish(it, Result.failure(IllegalStateException("Peripheral stopped")))
        }
    }

    private fun advance(batch: Batch<T>) {
        if (pending[batch.id] !== batch) return
        try {
            // Isolate the snapshot even from a legacy platform implementation.
            if (!batch.write(batch.targets[batch.index], batch.bytes.copyOf())) {
                finish(batch, Result.failure(IllegalStateException("Notification was not accepted")))
            }
        } catch (error: Exception) {
            finish(batch, Result.failure(error))
        }
    }

    private fun finish(batch: Batch<T>, result: Result<Unit>) {
        if (pending[batch.id] !== batch) return
        pending.remove(batch.id)
        batch.targets.forEach {
            if (owners[it] === batch) owners.remove(it)
        }
        batch.complete(result)
    }
}

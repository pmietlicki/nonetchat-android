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
    private var unanswered = 0
    private val silent = mutableSetOf<T>()
    private val released = mutableSetOf<T>()
    private var witnesses: Set<T>? = null

    /** The app will not write to this subscriber's own service any more. It can
     * stay, as an iPhone does on the connection that this phone opened to it. The
     * next write there takes it back; one in the room does not.
     */
    fun release(target: T) {
        released.add(target)
    }

    /** Two writes in a row ran out of time, Android answered none of ours in
     * between, and no subscriber is left that did not go through the same.
     * A client that was not tried since the last answer may well be healthy:
     * its own next write then decides, and it is never cut for the others.
     * Two kinds of client prove nothing, and waiting for them would keep a dead
     * server for ever. The app writes no more to one that it released, unless
     * that one is also in the [room]. One that came after the first deadline
     * never saw this server answer, and a phone that takes a new address at every
     * opening always leaves another behind it. Call this after each deadline.
     */
    fun serverSilent(subscribers: Collection<T>, room: Collection<T> = emptyList()): Boolean {
        val before = witnesses ?: subscribers.toSet().also { witnesses = it }
        return unanswered >= 2 && subscribers.all {
            it in silent || it !in before || it in released && it !in room
        }
    }

    fun begin(
        targets: List<T>,
        bytes: ByteArray,
        write: (T, ByteArray) -> Boolean,
        room: Boolean = false,
        complete: (Result<Unit>) -> Unit,
    ): Long? {
        if (!room) released.removeAll(targets.toSet())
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
        answered() // Any callback, even a late one: the server still answers.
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
        released.remove(target)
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
        unanswered++
        silent.add(target)
        finish(batch, Result.failure(java.util.concurrent.TimeoutException("Notification timed out")))
        return target
    }

    private fun answered() {
        unanswered = 0
        silent.clear()
        witnesses = null
    }

    fun cancelAll() {
        answered()
        released.clear()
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

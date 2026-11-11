package fr.pmietlicki.nonetchat

import kotlinx.coroutines.CompletableDeferred

/** Adapter over the original live Search, not a lookup by name or a recreated
 * permission. identity is the actual native Search object retained at prepare. */
internal interface FindingUwbNoticeParent {
    val identity: Any
    val binding: Map<String, Any>
    /** Original parent scope is still active; does not require a notice to
     * have appeared yet, so cleanup can restore a partial publication. */
    fun active(): Boolean
    fun current(): Boolean
    fun preciseObserved(token: String, body: String): Boolean
    fun coarseObserved(): Boolean
    fun publishPrecise(token: String, body: String)
    fun publishCoarse()
}

internal data class FindingUwbNoticePresentation(val token: String, val body: String)

/** The one hardware owner's precise notice/readback. No SDK call or contact
 * authorization is performed here. The enclosing participant owns prepare's
 * Future before publication; close is called only after its physical drain. */
internal class FindingObservedUwbIndication(
    private val parent: (FindingUwbScope) -> FindingUwbNoticeParent?,
    private val readback: () -> LocalNotificationReadback,
) : FindingUwbIndication {
    private class Owned(val binding: FindingUwbScope, val parent: FindingUwbNoticeParent,
        val body: String, val observer: LocalNotificationReadback) {
        val prepared = CompletableDeferred<Unit>()
        var retired = false
    }
    private var owned: Owned? = null
    val held get() = owned != null
    private fun original(binding: FindingUwbScope): FindingUwbNoticeParent? {
        if (binding.controller) return null
        return parent(binding)?.takeIf { binding.matchesTargetIndication(it.binding) }
    }
    private fun sameParent(value: Owned): Boolean =
        original(value.binding)?.identity === value.parent.identity
    override fun current(binding: FindingUwbScope): Boolean = try {
        val pending = owned
        (pending == null || pending.binding.matches(binding) && sameParent(pending)) &&
            original(binding)?.current() == true
    } catch (_: Exception) { false }

    /** Presentation remains visible while physical cleanup is still uncertain. */
    fun presentation(identity: Any, binding: Map<String, Any>): FindingUwbNoticePresentation? =
        owned?.takeIf { it.parent.identity === identity && it.binding.matchesTargetIndication(binding) }
            ?.let { FindingUwbNoticePresentation(it.binding.token, it.body) }

    override fun preciselyIndicated(binding: FindingUwbScope): Boolean = try {
        val original = owned
        original != null && original.binding.matches(binding) && !original.retired &&
            current(binding) && original.parent.preciseObserved(binding.token, original.body)
    } catch (_: Exception) { false }

    override suspend fun prepare(binding: FindingUwbScope, body: String, current: () -> Boolean) {
        val previous = owned
        val value = if (previous != null) {
            check(previous.binding.matches(binding) && previous.body == body && !previous.retired)
            previous
        } else {
            check(current() && this.current(binding))
            val nativeParent = checkNotNull(original(binding))
            val fresh = Owned(binding, nativeParent, body, readback())
            owned = fresh // Before partial publication or a synchronous readback.
            try {
                check(current() && this.current(binding))
                nativeParent.publishPrecise(binding.token, body)
                fresh.observer.await(fresh,
                    current = { owned === fresh && !fresh.retired && current() && this.current(binding) },
                    observed = { nativeParent.preciseObserved(binding.token, body) },
                    completed = { seen ->
                        if (seen) fresh.prepared.complete(Unit)
                        else fresh.prepared.completeExceptionally(IllegalStateException("Precise notice unavailable"))
                    })
            } catch (_: Exception) {
                fresh.prepared.completeExceptionally(IllegalStateException("Precise notice unavailable"))
            }
            fresh
        }
        value.prepared.await()
        check(owned === value && !value.retired && current() && preciselyIndicated(binding))
    }

    override fun retire(binding: FindingUwbScope) {
        owned?.takeIf { it.binding.matches(binding) }?.let {
            it.retired = true
            it.observer.cancel(it)
        }
    }

    override suspend fun close(binding: FindingUwbScope) {
        val original = owned ?: return
        check(original.binding.matches(binding))
        retire(binding)
        try { original.prepared.await() } catch (_: Exception) { /* Restore partial publications too. */ }
        if (sameParent(original) && original.parent.active()) {
            // Separate readback from preparation: a late retirement callback
            // cannot complete or cancel the successor's restore observation.
            val restore = readback()
            val restored = CompletableDeferred<Boolean>()
            original.parent.publishCoarse()
            restore.await(original,
                current = { owned === original && sameParent(original) && original.parent.active() },
                observed = { original.parent.coarseObserved() },
                completed = { restored.complete(it) })
            val confirmed = restored.await()
            // A parent retired during restoration removes its own notification
            // after this return. Never republish or cancel a different parent.
            check(confirmed || !sameParent(original) || !original.parent.active())
        }
        check(owned === original)
        owned = null
    }
}

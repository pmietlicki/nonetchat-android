package fr.pmietlicki.nonetchat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** Main-confined, original-resource cleanup. Native Stop and the matching Dart
 * close share attempt zero, including its failure. Only a later explicit IPC
 * attempt can retry; a policy observation never silently performs a retry. */
internal class FindingCleanup(private val scope: CoroutineScope,
    private val drain: suspend () -> Unit) {
    private var revision = 0
    private var failed = false
    private var job: Deferred<Unit>? = null

    fun request(attempt: Int? = null): Deferred<Unit> {
        val requested = attempt ?: revision
        if (requested != revision) {
            check(requested > 0 && requested.toLong() == revision.toLong() + 1 &&
                job?.isCompleted == true && failed)
            revision = requested; failed = false; job = null
        }
        job?.let { return it }
        val next = scope.async(start = CoroutineStart.LAZY) {
            try { drain() }
            catch (error: Exception) { failed = true; throw error }
        }
        job = next // Reserve before a synchronous/reentrant drain callback.
        next.start()
        return next
    }
}

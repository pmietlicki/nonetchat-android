package fr.pmietlicki.nonetchat

/** One cancellable observation of an asynchronously posted notification.
 * CTS 81ecfcc checkNotificationExistence polls at 100 ms. Use that cadence,
 * without blocking the UI, and the existing authorization budget, not CTS's
 * short test timeout. No clock from a sender and no media/capture authority.
 */
internal class LocalNotificationReadback(
    private val now: () -> Long,
    private val schedule: (Long, Runnable) -> Unit,
    private val remove: (Runnable) -> Unit,
) {
    companion object { const val POLL_MS = 100L }
    private class Job(
        val binding: Any, val started: Long, val current: () -> Boolean,
        val observed: () -> Boolean, val completed: (Boolean) -> Unit,
    ) { lateinit var task: Runnable }
    private var active: Job? = null
    val pending: Boolean get() = active != null

    fun await(binding: Any, current: () -> Boolean, observed: () -> Boolean,
        completed: (Boolean) -> Unit) {
        check(active == null)
        val job = Job(binding, now(), current, observed, completed)
        job.task = Runnable { poll(job) }
        active = job
        poll(job)
    }

    fun cancel(binding: Any? = null) {
        val job = active ?: return
        if (binding == null || binding === job.binding) finish(job, false)
    }

    private fun current(job: Job): Boolean {
        if (active !== job || !job.current()) return false
        // Even a permission/binder query may return after its admission expired.
        val elapsed = now() - job.started
        return active === job && elapsed >= 0 && elapsed < LocalMediaOwnership.START_BUDGET_MS
    }

    private fun poll(job: Job) {
        if (active !== job) return
        try {
            if (!current(job)) { finish(job, false); return }
            val confirmed = job.observed()
            // Recheck after the synchronous system read, before granting OUTPUT.
            if (!current(job)) finish(job, false)
            else if (confirmed) finish(job, true)
            else schedule(POLL_MS, job.task)
        } catch (_: Exception) {
            finish(job, false)
        }
    }

    private fun finish(job: Job, confirmed: Boolean) {
        if (active !== job) return
        active = null // A cancelled callback can never complete a successor.
        try { remove(job.task) }
        finally { job.completed(confirmed) }
    }
}

internal data class LocalMediaNotice(val purpose: String?, val recording: String?, val body: CharSequence?, val kind: String? = null)

/** Local notification extras are opaque capabilities, never wire fields. */
internal fun recordingNoticeMatches(notice: LocalMediaNotice?, purpose: String,
    token: String, on: Boolean, body: String, kind: String = "audio"): Boolean =
    if (on) notice?.purpose == purpose && notice.recording == token && notice.body?.toString() == body && (notice.kind ?: "audio") == kind
    else notice == null || (notice.purpose == purpose && notice.recording == null)

package fr.pmietlicki.nonetchat

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import io.flutter.plugin.common.MethodChannel

/** Borrows the foreground discovery notice from the original service. */
internal class FindingBeaconNotice(
    private val context: Context,
    private val handler: Handler,
    private val ready: () -> Boolean,
    private val retain: () -> Unit,
    private val release: () -> Unit,
    private val changed: (Map<String, Any>) -> Unit,
) {
    private class Owner(val binding: Map<String, Any>, val notice: DiscoveryBeaconNotice) {
        var current = true
        var prepared = false
        var monitor: Runnable? = null
        val closeWaiters = mutableListOf<MethodChannel.Result>()
    }

    private val readback = LocalNotificationReadback(
        { SystemClock.elapsedRealtime() },
        { delay, task -> handler.postDelayed(task, delay); Unit },
        { task -> handler.removeCallbacks(task) },
    )
    private var owner: Owner? = null
    val held get() = owner != null

    private val manager get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun notification() = manager.activeNotifications.singleOrNull {
        it.id == DiscoveryService.ID
    }?.notification

    private fun observed(owned: Owner): Boolean {
        val notice = notification() ?: return false
        return notice.extras.getString(BEACON_NOTICE_TOKEN) == owned.notice.token &&
            notice.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == owned.notice.title &&
            notice.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == owned.notice.body &&
            (notice.flags and Notification.FLAG_ONGOING_EVENT) != 0
    }

    private fun allowed(owned: Owner) =
        owner === owned && owned.current && ready() &&
            NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 26 ||
                manager.getNotificationChannel(DiscoveryService.CHANNEL)?.importance
                    ?.let { it != NotificationManager.IMPORTANCE_NONE } == true) &&
            DiscoveryService.visibleBeaconNotice() === owned.notice

    fun prepare(binding: Map<String, Any>, title: String, body: String, result: MethodChannel.Result) {
        check(owner == null && ready())
        val owned = Owner(binding, DiscoveryBeaconNotice(binding["token"] as String, title, body))
        owner = owned
        try {
            retain()
            DiscoveryService.publishBeaconNotice(owned.notice)
            readback.await(owned, { allowed(owned) }, { observed(owned) }) { verified ->
                if (verified && allowed(owned)) {
                    owned.prepared = true
                    monitor(owned)
                    result.success(binding + mapOf("version" to 1, "prepared" to true))
                } else {
                    owned.current = false
                    result.error("UNAVAILABLE", "Beacon notice unconfirmed", null)
                }
            }
        } catch (_: Exception) {
            owned.current = false
            result.error("UNAVAILABLE", "Beacon notice unavailable", null)
        }
    }

    private fun monitor(owned: Owner) {
        val task = Runnable {
            if (owner === owned && owned.current) {
                val stillVisible = try { allowed(owned) && observed(owned) } catch (_: Exception) { false }
                if (stillVisible) monitor(owned) else retire(owned)
            }
        }
        owned.monitor = task
        if (!handler.postDelayed(task, POLICY_CHECK_MS)) retire(owned)
    }

    fun checkPolicy() {
        val owned = owner ?: return
        if (!ready()) retire(owned)
    }

    private fun retire(owned: Owner) {
        if (!owned.current) return
        owned.current = false
        owned.monitor?.let { handler.removeCallbacks(it) }
        owned.monitor = null
        readback.cancel(owned)
        if (owned.prepared) {
            try { changed(owned.binding + mapOf("version" to 1, "retired" to true)) }
            catch (_: Exception) { /* The original notice still needs its close. */ }
        }
    }

    fun close(binding: Map<String, Any>?, result: MethodChannel.Result? = null) {
        val owned = owner
        if (owned == null) {
            if (binding != null) result?.success(binding + mapOf("version" to 1, "closed" to true))
            return
        }
        check(binding == null || binding == owned.binding)
        if (result != null) owned.closeWaiters.add(result)
        retire(owned)
        if (readback.pending) return
        try {
            DiscoveryService.withdrawBeaconNotice(owned.notice)
            readback.await(owned, { owner === owned }, {
                notification()?.extras?.getString(BEACON_NOTICE_TOKEN) != owned.notice.token
            }) { verified ->
                if (verified) {
                    try {
                        DiscoveryService.releaseBeaconNotice(owned.notice)
                        owner = null
                        release()
                    } catch (_: Exception) {
                        owner = owned
                        completeClose(owned, false)
                        return@await
                    }
                }
                completeClose(owned, verified)
            }
        } catch (_: Exception) {
            completeClose(owned, false)
        }
    }

    private fun completeClose(owned: Owner, released: Boolean) {
        val waiters = owned.closeWaiters.toList()
        owned.closeWaiters.clear()
        for (waiter in waiters) {
            if (released) waiter.success(owned.binding + mapOf("version" to 1, "closed" to true))
            else waiter.error("UNAVAILABLE", "Beacon notice closure unconfirmed", null)
        }
    }

    private companion object {
        // Reuse FindingPlugin's native policy observation cadence while owned.
        const val POLICY_CHECK_MS = 10_000L
    }
}

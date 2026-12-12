package fr.pmietlicki.nonetchat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.health.services.client.HealthServices
import androidx.health.services.client.PassiveListenerCallback
import androidx.health.services.client.data.HealthEvent
import androidx.health.services.client.data.PassiveListenerConfig
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/** This process receives only the event type through the original callback. */
internal class WearFallRuntime(
    private val context: Context,
    private val channel: MethodChannel,
    private val window: () -> WearActivity?,
    private val retain: (WearActivity) -> (() -> Boolean),
) {
    private val client by lazy { HealthServices.getClient(context).passiveMonitoringClient }
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val status = context.getSharedPreferences("nonet_wear_protection", Context.MODE_PRIVATE)
    private var preparation: Preparation? = null
    private var registration: Registration? = null

    private class Preparation(
        val id: String, val activity: WearActivity, val retained: () -> Boolean,
        reply: MethodChannel.Result,
    ) {
        var reply: MethodChannel.Result? = reply
        var approved = false

        fun complete(accepted: Boolean) {
            val original = reply
            reply = null
            original?.success(accepted)
        }
    }

    private data class Copy(
        val active: String,
        val prompt: String,
        val explanation: String,
        val safe: String,
        val stop: String,
        val interrupted: String,
    ) {
        companion object {
            fun read(call: MethodCall): Copy? {
                val fields = listOf("active", "prompt", "explanation", "safe", "stop", "interrupted")
                    .map { call.argument<String>(it)?.takeIf { text -> text.length in 1..500 } }
                if (fields.any { it == null }) return null
                return Copy(fields[0]!!, fields[1]!!, fields[2]!!, fields[3]!!, fields[4]!!, fields[5]!!)
            }
        }
    }

    private inner class Registration(
        val original: Preparation,
        val copy: Copy,
        var reply: MethodChannel.Result?,
    ) : PassiveListenerCallback {
        val id get() = original.id
        var registered = false
        var settled = false
        var ready = false
        var retired = false
        var clearing = false
        var nativeCleared = false
        var marker = false
        var interrupted = false
        var deadline: Long? = null
        var due = false
        var timer: Runnable? = null
        val stopped = mutableListOf<MethodChannel.Result>()

        fun complete(accepted: Boolean) {
            val pending = reply
            reply = null
            pending?.success(accepted)
        }

        override fun onRegistered() {
            if (registration !== this || settled) return
            settled = true
            if (retired || !ownsWindow(original) || !allowed()) {
                retire(this, "stopped")
                return
            }
            registered = true
            complete(true)
        }

        override fun onRegistrationFailed(throwable: Throwable) {
            if (registration !== this || settled) return
            settled = true
            retire(this, "stopped")
        }

        override fun onHealthEventReceived(event: HealthEvent) {
            if (event.type == HealthEvent.Type.FALL_DETECTED) detected(this)
        }

        override fun onPermissionLost() = retire(this, "interrupted")
    }

    fun handle(call: MethodCall, reply: MethodChannel.Result) {
        val id = call.argument<String>("id")
        when (call.method) {
            "capability" -> capability(reply::success)
            "prepare" -> if (id == null) reply.success(false) else prepare(id, reply)
            "subscribe" -> {
                val original = preparation
                val copy = Copy.read(call)
                if (original == null || id != original.id || !original.approved ||
                    !ownsWindow(original) || !allowed() || registration != null || copy == null) {
                    reply.success(false)
                } else subscribe(original, copy, reply)
            }
            "ready" -> {
                val original = registration
                if (original == null || id != original.id || !original.registered ||
                    original.retired || !ownsWindow(original.original) ||
                    !original.original.activity.hasWindowFocus() ||
                    !status.edit().putString(ARMED, original.copy.interrupted).commit()) {
                    reply.success(false)
                } else {
                    original.marker = true
                    original.ready = postActive(original)
                    if (original.ready) manager.cancel(INTERRUPTION_NOTIFICATION)
                    else retire(original, "stopped")
                    reply.success(original.ready)
                }
            }
            "safe" -> reply.success(id != null && action(id, ACTION_SAFE))
            "stop" -> stop(id, call.argument<Boolean>("interrupted") == true, reply)
            else -> reply.notImplemented()
        }
    }

    private fun ownsWindow(original: Preparation) =
        window() === original.activity && !original.activity.isFinishing &&
            !original.activity.isDestroyed && original.retained()

    private fun capability(reply: (Boolean) -> Unit) {
        val future = try { client.getCapabilitiesAsync() } catch (_: Exception) {
            reply(false)
            return
        }
        future.addListener({
            val capable = try {
                HealthEvent.Type.FALL_DETECTED in future.get().supportedHealthEventTypes
            } catch (_: Exception) { false }
            reply(capable)
        }, context.mainExecutor)
    }

    private fun prepare(id: String, reply: MethodChannel.Result) {
        val original = window()
        if (original == null || !original.hasWindowFocus() ||
            preparation != null || registration != null ||
            !Regex("[a-f0-9]{32}").matches(id)) {
            reply.success(false)
            return
        }
        val request = Preparation(id, original, retain(original), reply)
        preparation = request
        capability { supported ->
            if (!supported || preparation !== request || !ownsWindow(request)) {
                finishPreparation(request, false)
            } else {
                original.requestFallPermissions {
                    finishPreparation(request, ownsWindow(request) && allowed())
                }
            }
        }
    }

    private fun finishPreparation(request: Preparation, accepted: Boolean) {
        if (preparation !== request) return
        request.approved = accepted
        request.complete(accepted)
        if (!accepted) preparation = null
    }

    private fun subscribe(original: Preparation, copy: Copy, reply: MethodChannel.Result) {
        if (!original.activity.hasWindowFocus()) {
            finishPreparation(original, false)
            reply.success(false)
            return
        }
        preparation = null
        val subscription = Registration(original, copy, reply)
        registration = subscription
        try {
            client.setPassiveListenerCallback(
                PassiveListenerConfig.Builder()
                    .setHealthEventTypes(setOf(HealthEvent.Type.FALL_DETECTED)).build(),
                context.mainExecutor,
                subscription,
            )
        } catch (_: Exception) {
            subscription.settled = true
            retire(subscription, "stopped")
        }
    }

    private fun allowed() =
        !localResetPending(context) &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED && notificationsAllowed()

    private fun notificationsAllowed() =
        (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED) && manager.areNotificationsEnabled()

    private fun usable(channel: String) =
        allowed() && (manager.getNotificationChannel(channel)?.importance ?: 0) >
            NotificationManager.IMPORTANCE_NONE

    private fun active(id: Int) =
        try { manager.activeNotifications.any { it.id == id } } catch (_: Exception) { false }

    private fun pending(id: String, action: String) = PendingIntent.getBroadcast(
        context, 0, Intent(context, WearFallActionReceiver::class.java).setAction(action)
            .setData(Uri.Builder().scheme("nonetchat-wear").authority("fall")
                .appendPath(id).appendPath(action).build())
            .putExtra(EXTRA, id),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun builder(id: String, channelId: String) = Notification.Builder(context, channelId)
        .setSmallIcon(R.drawable.ic_discovery)
        .setOngoing(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setContentIntent(PendingIntent.getActivity(
            context, 0, Intent(context, WearActivity::class.java)
                .setData(Uri.parse("nonetchat-wear://fall/$id")),
            PendingIntent.FLAG_IMMUTABLE,
        ))

    @SuppressLint("MissingPermission") // Rechecked by usable immediately before posting.
    private fun postActive(subscription: Registration): Boolean = try {
        manager.createNotificationChannel(
            NotificationChannel(MONITOR_CHANNEL, subscription.copy.active, NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            NotificationChannel(FALL_CHANNEL, subscription.copy.prompt, NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
            }
        )
        if (!usable(MONITOR_CHANNEL) || !usable(FALL_CHANNEL)) {
            false
        } else {
            manager.notify(MONITOR_NOTIFICATION, builder(subscription.id, MONITOR_CHANNEL)
                .setContentTitle(subscription.copy.active)
                .addAction(Notification.Action.Builder(null, subscription.copy.stop,
                    pending(subscription.id, ACTION_STOP)).build())
                .build())
            true
        }
    } catch (_: Exception) { false }

    @SuppressLint("MissingPermission") // Rechecked by usable immediately before posting.
    private fun detected(subscription: Registration) {
        if (registration !== subscription || subscription.retired ||
            !subscription.ready || subscription.deadline != null) return
        if (!subscription.original.retained() || !usable(FALL_CHANNEL) || !active(MONITOR_NOTIFICATION)) {
            retire(subscription, "interrupted")
            return
        }
        try {
            manager.notify(FALL_NOTIFICATION, builder(subscription.id, FALL_CHANNEL)
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentTitle(subscription.copy.prompt)
                .setContentText(subscription.copy.explanation)
                .addAction(Notification.Action.Builder(null, subscription.copy.safe,
                    pending(subscription.id, ACTION_SAFE)).build())
                .addAction(Notification.Action.Builder(null, subscription.copy.stop,
                    pending(subscription.id, ACTION_STOP)).build())
                .build())
        } catch (_: Exception) {
            retire(subscription, "interrupted")
            return
        }
        val deadline = SystemClock.elapsedRealtime() + RESPONSE_MILLIS
        subscription.deadline = deadline
        channel.invokeMethod("detected", mapOf(
            "id" to subscription.id, "remainingMs" to RESPONSE_MILLIS,
        ))
        val timer = Runnable { expire(subscription, deadline) }
        subscription.timer = timer
        handler.postDelayed(timer, RESPONSE_MILLIS)
    }

    private fun expire(subscription: Registration, deadline: Long) {
        if (registration !== subscription || subscription.retired ||
            subscription.deadline != deadline || subscription.due) return
        if (!subscription.original.retained() || !usable(FALL_CHANNEL) ||
            !active(FALL_NOTIFICATION) || !active(MONITOR_NOTIFICATION)) {
            retire(subscription, "interrupted")
            return
        }
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining > 0) {
            subscription.timer?.let { handler.postDelayed(it, remaining) }
        } else {
            subscription.due = true
            channel.invokeMethod("due", subscription.id)
        }
    }

    fun action(id: String, action: String): Boolean {
        val subscription = registration ?: return false
        if (subscription.id != id || subscription.retired || !subscription.ready) return false
        when (action) {
            ACTION_SAFE -> {
                if (subscription.deadline == null) return false
                retire(subscription, "safe")
            }
            ACTION_STOP -> retire(subscription, "stopped")
            else -> return false
        }
        return true
    }

    fun ownerChanged() {
        preparation?.let { if (!ownsWindow(it)) finishPreparation(it, false) }
        registration?.let { subscription ->
            if (!subscription.original.retained() ||
                (!subscription.ready && !ownsWindow(subscription.original)) ||
                (subscription.ready && (!usable(MONITOR_CHANNEL) || !usable(FALL_CHANNEL)))) {
                retire(subscription, "interrupted")
            }
        }
    }

    private fun stop(id: String?, interrupted: Boolean, reply: MethodChannel.Result) {
        preparation?.takeIf { it.id == id }?.let { finishPreparation(it, false) }
        val original = registration?.takeIf { it.id == id }
        if (original == null) {
            reply.success(true)
            return
        }
        original.stopped.add(reply)
        retire(original, if (interrupted) "interrupted" else "stopped")
    }

    private fun retire(original: Registration, event: String) {
        if (registration !== original) return
        if (!original.retired) {
            original.retired = true
            original.interrupted = original.ready && event == "interrupted"
            original.timer?.let(handler::removeCallbacks)
            original.timer = null
            original.complete(false)
            manager.cancel(MONITOR_NOTIFICATION)
            manager.cancel(FALL_NOTIFICATION)
            channel.invokeMethod(event, original.id)
        }
        if (original.marker && clearMarker()) {
            original.marker = false
            if (original.interrupted) postInterruption(original.copy.interrupted)
        }
        if (original.nativeCleared) {
            finished(original, true)
            return
        }
        if (!original.settled || original.clearing) return
        original.clearing = true
        try {
            val future = client.clearPassiveListenerCallbackAsync()
            future.addListener({
                val cleared = try { future.get(); true } catch (_: Exception) { false }
                finished(original, cleared)
            }, context.mainExecutor)
        } catch (_: Exception) {
            finished(original, false)
        }
    }

    private fun finished(original: Registration, cleared: Boolean) {
        if (registration !== original) return
        original.clearing = false
        original.nativeCleared = cleared
        val released = cleared && !original.marker
        if (released) registration = null
        for (reply in original.stopped) reply.success(released)
        original.stopped.clear()
    }

    private fun clearMarker() =
        status.edit().remove(ARMED).commit() && !status.contains(ARMED)

    fun recoverInterruption() {
        val pending = status.getString(ARMED, null) ?: return
        if (clearMarker()) postInterruption(pending)
    }

    fun eraseStatus(): Boolean {
        manager.cancel(INTERRUPTION_NOTIFICATION)
        return clearMarker()
    }

    @SuppressLint("MissingPermission") // Uses the system's current notification choice.
    private fun postInterruption(message: String) {
        if (localResetPending(context) || !notificationsAllowed()) return
        try {
            manager.createNotificationChannel(
                NotificationChannel(INTERRUPTION_CHANNEL, "NoNetChat", NotificationManager.IMPORTANCE_LOW),
            )
            if ((manager.getNotificationChannel(INTERRUPTION_CHANNEL)?.importance ?: 0) <=
                NotificationManager.IMPORTANCE_NONE) return
            manager.notify(INTERRUPTION_NOTIFICATION, Notification.Builder(context, INTERRUPTION_CHANNEL)
                .setSmallIcon(R.drawable.ic_discovery)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentTitle("NoNetChat")
                .setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .build())
        } catch (_: Exception) {
            // No alert can be authorized by a notification failure.
        }
    }

    companion object {
        const val EXTRA = "fr.pmietlicki.nonetchat.wear.fall_registration"
        private const val ACTION_SAFE = "fr.pmietlicki.nonetchat.wear.FALL_SAFE"
        private const val ACTION_STOP = "fr.pmietlicki.nonetchat.wear.FALL_STOP"
        private const val MONITOR_CHANNEL = "nonet_wear_protection"
        private const val FALL_CHANNEL = "nonet_wear_fall"
        private const val MONITOR_NOTIFICATION = 889
        private const val FALL_NOTIFICATION = 890
        private const val INTERRUPTION_NOTIFICATION = 891
        private const val INTERRUPTION_CHANNEL = "nonet_wear_protection_status"
        private const val ARMED = "unexpected_stop_notice"
        private const val RESPONSE_MILLIS = 60_000L // Samsung Galaxy Watch response window.
    }
}

/** Explicit local notification actions cannot activate or reattach detection. */
class WearFallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(WearFallRuntime.EXTRA) ?: return
        val action = intent.action ?: return
        WearRuntime.fallAction(id, action)
    }
}

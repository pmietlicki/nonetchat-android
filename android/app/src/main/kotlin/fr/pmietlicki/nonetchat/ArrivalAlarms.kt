package fr.pmietlicki.nonetchat

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.Executors

/** Durable local alarms, independent of Flutter, radios and the wall clock. */
internal class ArrivalAlarms(private val context: Context) {
    private val prefs = context.getSharedPreferences("nonet_arrival_alarms", Context.MODE_PRIVATE)
    private val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val boot get() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private fun valid(key: String) = require(Regex("^[0-9a-f]{64}$").matches(key))

    private fun decode(raw: String): Pair<ArrivalDeadline, JSONObject> {
        val value = JSONObject(raw)
        val state = ArrivalDeadline(
            value.getInt("revision"), value.getInt("boot"),
            value.getLong("deadline"), value.getLong("remaining"), value.getBoolean("emitted"),
        )
        require(state.revision >= 0 && state.deadlineElapsed >= 0 &&
            state.savedRemaining in 0L..ArrivalDeadline.MAXIMUM_DELAY_MS)
        for (field in TEXT_FIELDS) require(value.getString(field).length in 1..500)
        return state to value
    }

    private fun save(key: String, state: ArrivalDeadline, text: JSONObject) {
        val value = JSONObject()
            .put("revision", state.revision).put("boot", state.boot)
            .put("deadline", state.deadlineElapsed).put("remaining", state.savedRemaining)
            .put("emitted", state.emitted)
        for (field in TEXT_FIELDS) value.put(field, text.getString(field))
        text.optJSONObject("presentation")?.let { value.put("presentation", it) }
        if (text.has("journeyOwner")) value.put("journeyOwner", text.getString("journeyOwner"))
        check(prefs.edit().putString(key, value.toString()).commit()) { "Could not save arrival alarm" }
    }

    private fun intent(key: String, revision: Int): Intent =
        Intent(context, ArrivalAlarmReceiver::class.java).setAction(FIRE)
            .setData(Uri.parse("nonetchat:arrival/$key"))
            .putExtra("key", key).putExtra("revision", revision)

    private fun arm(key: String, state: ArrivalDeadline) {
        if (state.emitted) return
        val pending = PendingIntent.getBroadcast(context, 0, intent(key, state.revision),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, state.deadlineElapsed, pending)
    }

    fun schedule(key: String, revision: Int, remaining: Long, title: String, body: String,
                 channelName: String, channelDescription: String,
                 presentation: JSONObject? = null, journeyOwner: String? = null): Boolean = synchronized(lock) {
        valid(key)
        require(revision >= 0 && remaining in 0L..ArrivalDeadline.MAXIMUM_DELAY_MS)
        val text = JSONObject().put("title", title).put("body", body)
            .put("channelName", channelName).put("channelDescription", channelDescription)
        for (field in TEXT_FIELDS) require(text.getString(field).length in 1..500)
        val prior = prefs.getString(key, null)?.let { decode(it).first }
        if (presentation != null) {
            require(presentation.toString().toByteArray().size <= 32768)
            text.put("presentation", presentation)
        }
        journeyOwner?.let {
            require(presentation == null)
            valid(it)
            text.put("journeyOwner", it)
        }
        check(prior != null || prefs.all.size < MAXIMUM_ALARMS) { "Arrival alarm capacity reached" }
        val elapsed = SystemClock.elapsedRealtime()
        val state = prior?.update(revision, remaining, boot, elapsed)
            ?: ArrivalDeadline.create(revision, remaining, boot, elapsed)
        if (prior != null && revision < prior.revision) return@synchronized true
        save(key, state, text)
        arm(key, state)
        notificationsAllowed()
    }

    fun remaining(key: String, revision: Int): Long? = synchronized(lock) {
        valid(key)
        val state = prefs.getString(key, null)?.let { decode(it).first }
            ?: return@synchronized null
        if (state.revision != revision) return@synchronized null
        state.remaining(boot, SystemClock.elapsedRealtime())
    }

    fun cancel(key: String) = synchronized(lock) {
        valid(key)
        val pending = PendingIntent.getBroadcast(context, 0, intent(key, 0),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        pending?.let { manager.cancel(it); it.cancel() }
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(key, 1)
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel("nonet:journey:$key", 1)
        PhoneNotifications(context).purge("journey", key, null)
        check(prefs.edit().remove(key).commit()) { "Could not remove arrival alarm" }
    }

    fun clearAll() = synchronized(lock) {
        // Cancel by stored key even if its JSON is damaged. Keep entries until
        // their PendingIntent is cancelled, so an interrupted reset is retryable.
        val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        for (key in prefs.all.keys) {
            if (!Regex("^[0-9a-f]{64}$").matches(key)) continue
            val pending = PendingIntent.getBroadcast(context, 0, intent(key, 0),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            pending?.let { manager.cancel(it); it.cancel() }
            notifications.cancel(key, 1)
            notifications.cancel("nonet:journey:$key", 1)
        }
        check(prefs.edit().clear().commit()) { "Could not clear arrival alarms" }
    }

    fun reconcileJourneys(owner: String, keep: String?) = synchronized(lock) {
        for ((key, raw) in prefs.all) {
            if (key == keep || raw !is String) continue
            try {
                val text = JSONObject(raw)
                val actionOwner = text.optJSONObject("presentation")?.let { presentation ->
                    if (presentation.optJSONObject("context")?.optString("scope") == "journey") {
                        presentation.optString("owner")
                    } else null
                }
                val wearOwner = text.optString("journeyOwner").takeIf { it.isNotEmpty() }
                if (owner == actionOwner || owner == wearOwner) cancel(key)
            } catch (_: Exception) { /* Isolate unreadable state, never adopt another account. */ }
        }
    }

    fun restore() = synchronized(lock) {
        if (localResetPending(context)) return@synchronized
        for ((key, raw) in prefs.all) {
            if (raw !is String) continue
            try {
                valid(key)
                val (old, text) = decode(raw)
                val state = old.checkpoint(boot, SystemClock.elapsedRealtime())
                save(key, state, text)
                arm(key, state)
            } catch (_: Exception) {
                // One damaged alarm must not disable healthy watches. Keep raw data.
            }
        }
    }

    private fun notificationsAllowed() =
        (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context,
            Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()

    @SuppressLint("MissingPermission") // notificationsAllowed checks API 33 permission before notify.
    fun fire(key: String, revision: Int) = synchronized(lock) {
        if (localResetPending(context)) return@synchronized
        valid(key)
        val (old, text) = prefs.getString(key, null)?.let { decode(it) } ?: return@synchronized
        if (old.revision != revision || old.emitted) return@synchronized
        val state = old.checkpoint(boot, SystemClock.elapsedRealtime())
        if (state.savedRemaining > 0) {
            save(key, state, text)
            arm(key, state)
            return@synchronized
        }
        if (!notificationsAllowed()) return@synchronized
        val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, text.getString("channelName"), NotificationManager.IMPORTANCE_HIGH).apply {
                description = text.getString("channelDescription")
                lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                enableVibration(true)
                vibrationPattern = AttentionPolicy.pattern("alert", "area_alert_channel_id")
            })
        val presentation = text.optJSONObject("presentation")
        if (presentation != null) {
            // Stored before the deadline, fired without Flutter. Only explicit
            // actions can wake the retained runtime; the reminder grants no consent.
            PhoneNotifications(context).postJson(presentation)
            save(key, state.copy(emitted = true), text)
            return@synchronized
        }
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val open = launch?.let {
            PendingIntent.getActivity(context, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val icon = R.drawable.ic_discovery
        val hidden = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(icon)
            .setContentTitle("NoNetChat").build()
        val notification = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(icon)
            .setContentTitle(text.getString("title")).setContentText(text.getString("body"))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(hidden)
            .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open).build()
        notifications.notify(key, 1, notification)
        save(key, state.copy(emitted = true), text)
    }

    companion object {
        private val lock = Any()
        private const val MAXIMUM_ALARMS = 1000 // Existing global private outbox bound.
        const val FIRE = "fr.pmietlicki.nonetchat.ARRIVAL_DUE"
        private const val CHANNEL = "arrival_check_in"
        private val TEXT_FIELDS = listOf("title", "body", "channelName", "channelDescription")
        private val executor = Executors.newSingleThreadExecutor { work ->
            Thread(work, "nonet-arrival-alarms").apply { isDaemon = true }
        }
        fun enqueue(work: () -> Unit) { executor.execute(work) }
    }
}

/** Explicit, unexported PendingIntent target; never reconstructs Flutter. */
class ArrivalAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ArrivalAlarms.FIRE) return
        val key = intent.getStringExtra("key") ?: return
        val revision = intent.getIntExtra("revision", -1)
        if (revision < 0) return
        val result = goAsync()
        ArrivalAlarms.enqueue {
            try { ArrivalAlarms(context).fire(key, revision) }
            catch (_: Exception) { /* Retain state; foreground recovery stays available. */ }
            finally { result.finish() }
        }
    }
}

package fr.pmietlicki.nonetchat

import android.Manifest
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
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.util.concurrent.Executors

/** Android owns watch mirroring and RemoteInput. No second Flutter engine or
 * background Dart isolate is created for notification actions.
 */
internal class PhoneNotifications(private val context: Context) {
    private val manager get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private val ownerPreferences get() = context.getSharedPreferences("nonet_notification_owner", Context.MODE_PRIVATE)
    private val owner get() = ownerPreferences.getString("owner", "") ?: ""
    fun configure(value: String) {
        require(value.length in 1..128 && !value.any { it.code < 32 })
        if (owner == value) return
        // A temporary identity must not overwrite another account's pending actions.
        // Hide its cards, retain its rows and filter them until that identity recovers.
        for (shown in manager.activeNotifications) {
            if (shown.tag?.startsWith("nonet:") == true) manager.cancel(shown.tag, shown.id)
        }
        check(ownerPreferences.edit().putString("owner", value).commit())
    }

    private fun allowed() = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context,
            Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    private fun open(id: Int, tag: String, payload: String?): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        // Same selection contract as flutter_local_notifications 17.2.4.
        intent.action = "SELECT_NOTIFICATION"
        intent.data = Uri.Builder().scheme("nonetchat").authority("notification-open").appendPath(tag).build()
        intent.putExtra("notificationId", id).putExtra("payload", payload)
        return PendingIntent.getActivity(context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun action(entry: NotificationActionInbox.Entry, kind: String,
                       choices: List<String>? = null): NotificationCompat.Action {
        val input = choices != null
        val intent = Intent(context, NotificationActionReceiver::class.java).setAction(ACTION)
            .setData(Uri.Builder().scheme("nonetchat").authority("notification-action")
                .appendPath(entry.token).appendPath(kind).build())
        // Only RemoteInput actions are mutable. Destination/kind already have
        // explicit components and URI; no fill-in extras can select a recipient.
        val mutable = if (input && Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val immutable = if (!input) PendingIntent.FLAG_IMMUTABLE else 0
        val pending = PendingIntent.getBroadcast(context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or mutable or immutable)
        val label = entry.labels.getString(kind)
        val builder = NotificationCompat.Action.Builder(R.drawable.ic_discovery, label, pending)
            .setAllowGeneratedReplies(false).setShowsUserInterface(false)
        if (input) {
            builder.addRemoteInput(RemoteInput.Builder(INPUT).setLabel(label)
                .setChoices(choices!!.toTypedArray()).setAllowFreeFormInput(kind == "reply").build())
            builder.setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
        } else if (kind == "read") {
            builder.setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
        }
        return builder.build()
    }

    fun post(arguments: Map<*, *>): Boolean {
        if (arguments["owner"] != owner || !DiscoverySettings(context).eligible) {
            android.util.Log.d("NoNetNotifications", "post suspended: account or eligibility")
            return true
        }
        if (!allowed()) {
            android.util.Log.d("NoNetNotifications", "post suspended: permission")
            return true // Permission UX remains in the app, never a transport failure.
        }
        val id = (arguments["id"] as Number).toInt()
        val tag = arguments["tag"] as String
        val channelId = arguments["channel"] as String
        val title = arguments["title"] as String
        val body = arguments["body"] as String
        val labels = JSONObject(arguments["labels"] as Map<*, *>)
        require(tag.startsWith("nonet:") && tag.length in 1..256 && title.length <= 500 && body.toByteArray().size <= 16000)
        val hidden = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_discovery).setContentTitle("NoNetChat").build()
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_discovery).setContentTitle(title).setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(hidden)
            .setLocalOnly(arguments["localOnly"] == true)
            .setPriority((arguments["priority"] as? Number)?.toInt() ?: NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true).setContentIntent(open(id, tag, arguments["payload"] as? String))
            .setTimeoutAfter((arguments["timeoutMs"] as? Number)?.toLong()
                ?: NotificationActionPolicy.LIFETIME_MS)
            .extend(NotificationCompat.WearableExtender().setDismissalId(tag))
        val extras = android.os.Bundle().apply { putString("nonet_owner", owner) }
        if (Build.VERSION.SDK_INT < 26) {
            // Older Android has no notification channels to apply the existing
            // sound/vibration settings on our behalf. Preserve that feedback.
            val kind = when (channelId) {
                "sos_received_channel_id" -> "sos"
                "area_alert_channel_id" -> "alert"
                else -> "message"
            }
            builder.setVibrate(AttentionPolicy.pattern(kind, channelId))
                .setSound(android.provider.Settings.System.DEFAULT_NOTIFICATION_URI)
        }
        val ctx = (arguments["context"] as? Map<*, *>)?.let { JSONObject(it) }
        if (ctx != null && ctx.getString("scope") != "journey" && !ctx.optBoolean("sos")) {
            val sender = (arguments["sender"] as? String)?.takeIf { it.isNotBlank() } ?: title
            val style = NotificationCompat.MessagingStyle(Person.Builder().setName("NoNetChat").build())
                .setGroupConversation(ctx.getString("scope") == "group")
                .addMessage(body, System.currentTimeMillis(), Person.Builder().setName(sender).build())
            if (ctx.getString("scope") == "group") style.setConversationTitle(title)
            builder.setStyle(style)
        }
        if (ctx != null) {
            require(ctx.getString("owner") == owner)
            val now = (arguments["now"] as Number).toLong()
            val token = try {
                NotificationActionInbox(context).use { it.offer(id, tag, ctx, labels, now) }
            } catch (error: Exception) {
                val origin = error.stackTrace.firstOrNull { it.className.startsWith("fr.pmietlicki.nonetchat.") }
                android.util.Log.w("NoNetNotifications", "offer: ${error.javaClass.simpleName} at $origin")
                null
            }
            if (token != null) {
                val entry = NotificationActionInbox(context).use { it.entry(token) }!!
                extras.putString(TOKEN, token)
                val scope = ctx.getString("scope")
                when {
                    scope == "journey" -> {
                        builder.addAction(action(entry, "confirm"))
                        builder.addAction(action(entry, "extend",
                            ctx.getJSONObject("extensions").keys().asSequence().toList()))
                    }
                    ctx.optBoolean("sos") -> {
                        builder.addAction(action(entry, "coming"))
                        builder.addAction(action(entry, "where"))
                        builder.addAction(action(entry, "reply",
                            ctx.getJSONObject("choices").keys().asSequence().toList()))
                    }
                    else -> {
                        builder.addAction(action(entry, "reply",
                            ctx.getJSONObject("choices").keys().asSequence().toList()))
                        builder.addAction(action(entry, "read"))
                    }
                }
            }
        }
        builder.addExtras(extras)
        manager.notify(tag, id, builder.build())
        android.util.Log.d("NoNetNotifications", "posted")
        return true
    }

    fun postJson(arguments: JSONObject): Boolean = post(jsonValue(arguments) as Map<*, *>)

    /** Update only the exact token still shown, never a newer message's card.
     * This is acknowledgement of local storage, never a delivery/read receipt.
     */
    private fun feedback(entry: NotificationActionInbox.Entry, text: String, finish: Boolean) {
        val shown = manager.activeNotifications.firstOrNull {
            it.id == entry.notificationId && it.tag == entry.notificationTag &&
                it.notification.extras.getString(TOKEN) == entry.token
        } ?: return
        val builder = NotificationCompat.Builder(context, shown.notification)
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true).setSilent(true)
        // This capability has already been consumed by the gesture. Keep the
        // content intent for opening the app, never offer a dead second reply.
        builder.clearActions()
        manager.notify(entry.notificationTag, entry.notificationId, builder.build())
    }

    fun complete(token: String, text: String) {
        require(text.length in 1..500)
        val entry = NotificationActionInbox(context).use { inbox ->
            val value = inbox.entry(token) ?: return
            if (value.state != 1) return
            inbox.complete(token)
            value
        }
        feedback(entry, text, true)
    }

    fun deferred(token: String, text: String) {
        require(text.length in 1..500)
        val entry = NotificationActionInbox(context).use { it.entry(token) } ?: return
        if (entry.state == 1) feedback(entry, text, false)
    }

    fun pending(protocolNow: Long): List<Map<String, Any?>> = NotificationActionInbox(context).use { inbox ->
        inbox.pending(owner, protocolNow).map { entry -> mapOf(
            "token" to entry.token, "kind" to entry.kind, "input" to entry.input, "gestureAt" to entry.gestureAt,
            "context" to jsonValue(entry.context),
        ) }
    }

    private fun jsonValue(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().associateWith { jsonValue(value.get(it)) }
        is org.json.JSONArray -> (0 until value.length()).map { jsonValue(value.get(it)) }
        else -> value
    }

    fun purge(scope: String?, target: String?, reference: String?) {
        if (scope == "endedContact" || scope == "endedGroup") {
            require(target != null && target.length in 1..256 && reference != null && reference.length in 1..256)
            val kind = if (scope == "endedContact") "contact" else "group"
            val tokens = NotificationActionInbox(context).use { it.purge(owner, kind, target, reference) }
            // Tokens bind the displayed message, not just the chat tag. A
            // later message in this chat must remain visible and actionable.
            for (shown in manager.activeNotifications) {
                val data = shown.notification.extras
                if (data.getString("nonet_owner") == owner && data.getString(TOKEN) in tokens) {
                    manager.cancel(shown.tag, shown.id)
                }
            }
            return
        }
        if (scope == "public") {
            require(reference != null && reference.length in 1..128)
            // Context-free public alerts never obtain reply capabilities. Their
            // full tag permits withdrawal without purging unrelated actions.
            manager.cancel("nonet:area:$reference", 3)
            return
        }
        val tokens = NotificationActionInbox(context).use { it.purge(owner, scope, target, reference) }
        for (shown in manager.activeNotifications) {
            val data = shown.notification.extras
            val all = scope == null && target == null && reference == null && data.getString("nonet_owner") == owner
            if (shown.tag?.startsWith("nonet:") == true && (all || data.getString(TOKEN) in tokens)) {
                manager.cancel(shown.tag, shown.id)
            }
        }
    }

    fun reset() {
        NotificationActionInbox(context).use { it.clearAll() }
        manager.cancelAll()
    }

    fun accept(intent: Intent) {
        if (intent.action != ACTION) return
        val uri = intent.data ?: return
        if (uri.scheme != "nonetchat" || uri.authority != "notification-action" || uri.pathSegments.size != 2) return
        val token = uri.pathSegments[0]
        val kind = uri.pathSegments[1]
        val input = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(INPUT)?.toString()?.trim() ?: ""
        val entry = NotificationActionInbox(context).use { inbox ->
            if (inbox.entry(token)?.context?.optString("owner") != owner) return
            if (!inbox.accept(token, kind, input)) return
            inbox.entry(token)
        } ?: return
        feedback(entry, entry.labels.getString("pending"), false)
        main.post {
            val settings = DiscoverySettings(context)
            try {
                when (NotificationActionPolicy.wake(settings.eligible, DiscoveryRuntime.owners.ui, settings.canWake())) {
                NotificationActionPolicy.Wake.RETAINED_UI -> {
                    DiscoveryRuntime.ensure(context); signal()
                }
                NotificationActionPolicy.Wake.SERVICE -> {
                    // User notification actions are an Android 12+ FGS exemption.
                    // Never change backgroundAllowed, stop revision or radio settings.
                    ContextCompat.startForegroundService(context, Intent(context, DiscoveryService::class.java))
                    signal()
                }
                NotificationActionPolicy.Wake.OPEN_APP -> {
                    feedback(entry, entry.labels.getString("failure"), false)
                }
                }
            } catch (_: Exception) {
                settings.scheduleWake(force = true)
                feedback(entry, entry.labels.getString("failure"), false)
            }
        }
    }

    companion object {
        const val ACTION = "fr.pmietlicki.nonetchat.NOTIFICATION_ACTION"
        private const val INPUT = "nonet_reply"
        private const val TOKEN = "nonet_action_token"
        private val main = Handler(Looper.getMainLooper())
        private val executor = Executors.newSingleThreadExecutor { work ->
            Thread(work, "nonet-notification-actions").apply { isDaemon = true }
        }
        private var channel: MethodChannel? = null
        fun bind(value: MethodChannel?) { channel = value }
        fun signal() { main.post { channel?.invokeMethod("pending", null) } }
        fun enqueue(work: () -> Unit) { executor.execute(work) }
    }
}

/** Explicit PendingIntent only. Other applications cannot submit capabilities. */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PhoneNotifications.ACTION) return
        val pending = goAsync()
        PhoneNotifications.enqueue {
            try { PhoneNotifications(context.applicationContext).accept(intent) }
            catch (_: Exception) { /* Keep any accepted row for scoped foreground recovery. */ }
            finally { pending.finish() }
        }
    }
}

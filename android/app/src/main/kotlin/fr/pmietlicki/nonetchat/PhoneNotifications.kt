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
import android.os.SystemClock
import android.service.notification.StatusBarNotification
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
        val extras = android.os.Bundle().apply {
            putString("nonet_owner", owner)
            for (key in listOf("previewScope", "previewTarget", "previewReference", "previewAuthor")) {
                (arguments[key] as? String)?.let { putString(key, it) }
            }
            if (arguments["previewPrivacy"] == "generic") putBoolean(GENERIC_PREVIEW, true)
        }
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
        val messagePreview = arguments["previewPrivacy"] == "enriched"
        if (messagePreview && ctx != null && ctx.getString("scope") != "journey" && !ctx.optBoolean("sos")) {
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

    private enum class Preview { PRIVATE, SOS }

    private fun enrichedPreview(shown: StatusBarNotification, account: String): Preview? {
        val source = shown.notification
        val postedBy = source.extras.getString("nonet_owner")
        if ((postedBy != null && postedBy != account) || source.extras.getBoolean(GENERIC_PREVIEW)) {
            return null
        }
        val tag = shown.tag
        val declared = if (Build.VERSION.SDK_INT >= 26) source.channelId else null
        val sos = declared == SOS_CHANNEL || declared == null &&
            source.vibrate?.contentEquals(AttentionPolicy.pattern("sos", SOS_CHANNEL)!!) == true
        val ownedSos = when {
            tag?.startsWith("nonet:sos:contact:") == true -> shown.id == 1
            tag?.startsWith("nonet:sos:group:") == true -> shown.id in GROUP_IDS
            tag?.startsWith("nonet:area:") == true -> shown.id == 3
            tag?.startsWith("nonet:chat:") == true -> shown.id == 1
            tag == null -> shown.id == 1
            else -> false
        }
        if (sos && ownedSos) return Preview.SOS

        val channel = when {
            tag == "nonet:bitchat:private" && shown.id == 4 -> "chat_received_channel_id"
            tag == "nonet:file" && shown.id == 2 -> "file_transfer_channel_id"
            tag == "nonet:nearby" && shown.id == 0 -> "user_nearby_channel_id"
            (tag == null || tag.startsWith("nonet:chat:")) && shown.id == 1 ->
                "chat_received_channel_id"
            (tag == null || tag.startsWith("nonet:group:")) && shown.id in GROUP_IDS ->
                "group_received_channel_id"
            tag == null && shown.id == 0 -> "user_nearby_channel_id"
            tag == null && shown.id == 2 -> "file_transfer_channel_id"
            else -> return null
        }
        return if (declared == null || declared == channel) Preview.PRIVATE else null
    }

    fun retireEnrichedPreviews(account: String, sosTitle: String, sosBody: String): Boolean {
        require(account.isNotEmpty() && account == owner &&
            sosTitle.length in 1..500 && sosBody.length in 1..500)
        if (localResetPending(context)) return false
        val sosKeys = mutableSetOf<String>()
        for (shown in manager.activeNotifications) {
            when (enrichedPreview(shown, account)) {
                Preview.PRIVATE -> manager.cancel(shown.tag, shown.id)
                Preview.SOS -> {
                    val source = shown.notification
                    val extras = android.os.Bundle().apply {
                        putString("nonet_owner", account)
                        putBoolean(GENERIC_PREVIEW, true)
                        for (key in listOf("previewScope", "previewTarget", "previewReference", "previewAuthor")) {
                            source.extras.getString(key)?.let { putString(key, it) }
                        }
                    }
                    val replacement = NotificationCompat.Builder(context, SOS_CHANNEL)
                        .setSmallIcon(R.drawable.ic_discovery)
                        .setContentTitle(sosTitle).setContentText(sosBody)
                        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                        .setSilent(true).setOnlyAlertOnce(true)
                        .setAutoCancel(true).setContentIntent(source.contentIntent)
                        .setWhen(source.`when`).setShowWhen(source.`when` > 0)
                        .addExtras(extras)
                    shown.tag?.let { tag ->
                        replacement.extend(NotificationCompat.WearableExtender().setDismissalId(tag))
                    }
                    if (Build.VERSION.SDK_INT >= 26 && source.timeoutAfter > 0) {
                        val elapsed = (System.currentTimeMillis() - shown.postTime).coerceAtLeast(0L)
                        replacement.setTimeoutAfter((source.timeoutAfter - elapsed).coerceAtLeast(1L))
                    }
                    manager.notify(shown.tag, shown.id, replacement.build())
                    sosKeys.add(shown.key)
                }
                null -> Unit
            }
        }
        // NotificationManager posts/cancels on its own thread. The current
        // notification worker owns the confirmation and never submits again.
        val deadline = SystemClock.uptimeMillis() + 1000L
        do {
            if (account != owner || localResetPending(context)) return false
            val shown = manager.activeNotifications
            if (shown.none { enrichedPreview(it, account) != null } &&
                sosKeys.all { key -> shown.any {
                    it.key == key && it.notification.extras.getBoolean(GENERIC_PREVIEW)
                } }) {
                return true
            }
            if (SystemClock.uptimeMillis() >= deadline) return false
            SystemClock.sleep(25L)
        } while (true)
    }


    /** Update only the exact token still shown, never a newer message's card.
     * This is acknowledgement of local storage, never a delivery/read receipt.
     */
    private fun feedback(entry: NotificationActionInbox.Entry, text: String, finish: Boolean) {
        if (entry.context.optString("scope") != "journey" && appScreenLockEnabled(context)) return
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
            if (!inbox.complete(token)) return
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

    fun dismissReadPreviews(account: String, scope: String, target: String, references: List<String>) {
        if (account.isEmpty() || account != owner) return
        require(scope in setOf("contact", "group") && target.isNotBlank() && references.size in 1..256)
        val read = references.toSet()
        for (shown in manager.activeNotifications) {
            val data = shown.notification.extras
            if (shown.tag?.startsWith("nonet:") == true && data.getString("nonet_owner") == account &&
                data.getString("previewScope") == scope && data.getString("previewTarget") == target &&
                data.getString("previewReference") in read) {
                manager.cancel(shown.tag, shown.id)
            }
        }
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
        val account = owner
        if (account.isEmpty()) return
        val blocked = scope == "blockedContact"
        if (blocked) require(!target.isNullOrBlank() && reference == null)
        val inboxScope = if (blocked) "contact" else scope
        val tokens = NotificationActionInbox(context).use {
            it.purge(account, inboxScope, target, reference)
        }
        val all = scope == null && target == null && reference == null
        for (shown in manager.activeNotifications) {
            if (shown.tag?.startsWith("nonet:") != true) continue
            val data = shown.notification.extras
            if (data.getString("nonet_owner") != account) continue
            val previewScope = data.getString("previewScope")
            val authorBlocked = blocked && data.getString("previewAuthor") == target
            val matchingPreview = previewScope != null &&
                (inboxScope == null || previewScope == inboxScope) &&
                (target == null || data.getString("previewTarget") == target) &&
                (reference == null || data.getString("previewReference") == reference)
            if (all || authorBlocked || matchingPreview || data.getString(TOKEN) in tokens) {
                manager.cancel(shown.tag, shown.id)
            }
        }
    }

    fun reset() {
        NotificationActionInbox.erase(context)
        check(ownerPreferences.edit().clear().commit() && ownerPreferences.all.isEmpty())
        manager.cancelAll()
    }

    fun accept(intent: Intent) {
        if (intent.action != ACTION || localResetPending(context)) return
        val uri = intent.data ?: return
        if (uri.scheme != "nonetchat" || uri.authority != "notification-action" || uri.pathSegments.size != 2) return
        val token = uri.pathSegments[0]
        val kind = uri.pathSegments[1]
        val input = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(INPUT)?.toString()?.trim() ?: ""
        val entry = NotificationActionInbox(context).use { inbox ->
            val offer = inbox.entry(token) ?: return
            if (offer.context.optString("owner") != owner) return
            if (offer.context.optString("scope") != "journey" &&
                (appScreenLockEnabled(context) || profileMigrationBlocksCommunication(context))) return
            if (!inbox.accept(token, kind, input)) return
            inbox.entry(token)
        } ?: return
        feedback(entry, entry.labels.getString("pending"), false)
        main.post {
            if (localResetPending(context)) return@post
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
                    enqueue { feedback(entry, entry.labels.getString("failure"), false) }
                }
                }
            } catch (_: Exception) {
                settings.scheduleWake(force = true)
                enqueue { feedback(entry, entry.labels.getString("failure"), false) }
            }
        }
    }

    companion object {
        const val ACTION = "fr.pmietlicki.nonetchat.NOTIFICATION_ACTION"
        private const val INPUT = "nonet_reply"
        private const val TOKEN = "nonet_action_token"
        private const val GENERIC_PREVIEW = "nonet_generic_preview"
        private const val SOS_CHANNEL = "sos_received_channel_id"
        private val GROUP_IDS = 1000..(1000 + 0x3fffffff)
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

package fr.pmietlicki.nonetchat

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom

/** One row per offered/accepted action; never rewrite a whole JSON history.
 * Contexts contain local references only, no GPS, SOS body or identity secrets.
 * This database is excluded from Android backup with the other app databases.
 */
internal class NotificationActionInbox(context: Context) :
    // SQLiteOpenHelper implements AutoCloseable only since Android 10 (API 29).
    // Supply Closeable ourselves so Kotlin use() is valid on API 23–28 too.
    SQLiteOpenHelper(context.applicationContext, DATABASE, null, 1), java.io.Closeable {
    private val appContext = context.applicationContext
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE actions (token TEXT PRIMARY KEY, notificationId INTEGER NOT NULL, notificationTag TEXT NOT NULL, " +
            "owner TEXT NOT NULL, scope TEXT NOT NULL, target TEXT NOT NULL, reference TEXT NOT NULL, " +
            "context TEXT NOT NULL, labels TEXT NOT NULL, issued INTEGER NOT NULL, " +
            "state INTEGER NOT NULL DEFAULT 0, kind TEXT, input TEXT, acceptedElapsed INTEGER, acceptedBoot INTEGER, gestureAt INTEGER)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported notification action schema") // Never silently drop a pending reply.
    }

    data class Entry(val token: String, val notificationId: Int, val notificationTag: String, val context: JSONObject,
                     val labels: JSONObject, val kind: String?, val input: String, val state: Int,
                     val acceptedElapsed: Long?, val acceptedBoot: Int?, val gestureAt: Long?)

    fun offer(id: Int, tag: String, context: JSONObject, labels: JSONObject, now: Long): String {
        require(context.getInt("version") == 1 && context.getLong("issuedAt") == now)
        require(context.toString().toByteArray().size <= 16384 && labels.toString().length <= 8192)
        val token = ByteArray(18).also { SecureRandom().nextBytes(it) }
            .let { Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }
        val db = writableDatabase
        db.beginTransaction()
        try {
            // Accepted gestures are reviewed by Dart, including their expiry;
            // never silently delete a draft before its outbox admission.
            db.delete("actions", "issued <= ? AND state != 1", arrayOf((now - NotificationActionPolicy.LIFETIME_MS).toString()))
            val count = db.rawQuery("SELECT COUNT(*) FROM actions", null).use { it.moveToFirst(); it.getLong(0) }
            if (count >= NotificationActionPolicy.MAXIMUM_RECORDS) {
                // Retain all replies already accepted. Unused/completed buttons may expire early.
                db.execSQL("DELETE FROM actions WHERE token IN (SELECT token FROM actions WHERE state != 1 ORDER BY issued LIMIT 1)")
                val remaining = db.rawQuery("SELECT COUNT(*) FROM actions", null).use { it.moveToFirst(); it.getLong(0) }
                check(remaining < NotificationActionPolicy.MAXIMUM_RECORDS) { "Notification reply capacity reached" }
            }
            val row = ContentValues().apply {
                put("token", token); put("notificationId", id); put("notificationTag", tag); put("context", context.toString())
                put("labels", labels.toString()); put("issued", now); put("state", 0)
                put("owner", context.getString("owner")); put("scope", context.getString("scope"))
                put("target", context.getString("target")); put("reference", context.getString("reference"))
            }
            db.insertOrThrow("actions", null, row)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return token
    }

    fun entry(token: String): Entry? {
        if (!NotificationActionPolicy.tokenPattern.matches(token)) return null
        return readableDatabase.query("actions", null, "token = ?", arrayOf(token), null, null, null).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            fun text(name: String) = cursor.getString(cursor.getColumnIndexOrThrow(name))
            fun number(name: String): Long? {
                val index = cursor.getColumnIndexOrThrow(name)
                return if (cursor.isNull(index)) null else cursor.getLong(index)
            }
            Entry(token, cursor.getInt(cursor.getColumnIndexOrThrow("notificationId")), text("notificationTag"),
                JSONObject(text("context")), JSONObject(text("labels")), text("kind"),
                text("input") ?: "", cursor.getInt(cursor.getColumnIndexOrThrow("state")),
                number("acceptedElapsed"), number("acceptedBoot")?.toInt(), number("gestureAt"))
        }
    }

    /** Atomic first gesture wins. A repeated PendingIntent cannot create another send. */
    fun accept(token: String, kind: String, input: String): Boolean {
        val entry = entry(token) ?: return false
        val ctx = entry.context
        val choices = ctx.optJSONObject("extensions") ?: JSONObject()
        if (!NotificationActionPolicy.permits(ctx.getString("scope"), ctx.optBoolean("sos"), kind) ||
            !NotificationActionPolicy.inputValid(kind, input, choices.keys().asSequence().toSet())) return false
        val values = ContentValues().apply {
            put("kind", kind); put("input", input); put("state", 1)
            put("acceptedElapsed", android.os.SystemClock.elapsedRealtime())
            put("acceptedBoot", boot)
        }
        return writableDatabase.update("actions", values, "token = ? AND state = 0", arrayOf(token)) == 1
    }

    private val boot get() = try { android.provider.Settings.Global.getInt(
        appContext.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1) }
        catch (_: Exception) { -1 }

    fun pending(owner: String, protocolNow: Long): List<Entry> {
        val tokens = readableDatabase.query("actions", arrayOf("token"), "state = 1 AND owner = ?", arrayOf(owner),
            null, null, "issued ASC", NotificationActionPolicy.MAXIMUM_RECORDS.toString()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        return tokens.mapNotNull { token ->
            try {
                val entry = entry(token) ?: return@mapNotNull null
                if (entry.gestureAt != null) return@mapNotNull entry
                val issued = entry.context.getLong("issuedAt")
                if (protocolNow < issued) return@mapNotNull null
                // protocolNow was sampled BEFORE this round trip. Backdating
                // therefore never grants more visibility than the actual tap.
                val resolved = NotificationActionPolicy.gestureTime(issued, protocolNow,
                    android.os.SystemClock.elapsedRealtime(), entry.acceptedElapsed, entry.acceptedBoot, boot)
                    ?: return@mapNotNull null
                val values = ContentValues().apply { put("gestureAt", resolved) }
                writableDatabase.update("actions", values, "token = ? AND gestureAt IS NULL", arrayOf(token))
                this.entry(token)
            } catch (_: Exception) { null } // Isolate a damaged record.
        }
    }

    fun complete(token: String): Boolean {
        require(NotificationActionPolicy.tokenPattern.matches(token))
        val db = writableDatabase
        val values = ContentValues().apply {
            put("state", 2); putNull("kind"); putNull("input")
        }
        db.beginTransaction()
        try {
            val updated = db.update("actions", values, "token = ? AND state = 1", arrayOf(token))
            // Confirmation uses the same transaction. A retired or already
            // completed action provides no authority to replace its card.
            if (updated == 0) return false
            db.query("actions", arrayOf("state", "input", "kind"), "token = ?", arrayOf(token),
                null, null, null).use { cursor ->
                check(cursor.moveToFirst() && cursor.getInt(0) == 2 && cursor.isNull(1) && cursor.isNull(2)) {
                    "Completed notification input was not cleared"
                }
            }
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    fun purge(owner: String, scope: String?, target: String?, reference: String?): Set<String> {
        val terms = mutableListOf("owner = ?")
        val args = mutableListOf(owner)
        for ((field, value) in listOf("scope" to scope, "target" to target, "reference" to reference)) {
            if (value != null) { terms.add("$field = ?"); args.add(value) }
        }
        val selection = terms.joinToString(" AND ")
        val tokens = readableDatabase.query("actions", arrayOf("token"), selection,
            args.toTypedArray(), null, null, null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        writableDatabase.delete("actions", selection, args.toTypedArray())
        return tokens
    }
    companion object {
        private const val DATABASE = "nonet_notification_actions.db"

        fun erase(context: Context) {
            val path = context.getDatabasePath(DATABASE)
            context.deleteDatabase(DATABASE)
            for (suffix in listOf("", "-journal", "-wal", "-shm")) {
                check(localPathAbsent(java.io.File(path.path + suffix))) { "Notification database remains" }
            }
        }
    }
}

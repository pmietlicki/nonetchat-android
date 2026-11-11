package fr.pmietlicki.nonetchat

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.flutter.plugin.common.EventChannel

/** AOSP Settings.Secure.ACCESSIBILITY_HIGH_TEXT_CONTRAST_ENABLED is @hide but
 * explicitly @Readable. No reflection, polling or settings mutation. */
internal class SystemContrast(private val context: Context) : EventChannel.StreamHandler {
    private var observer: ContentObserver? = null
    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        close()
        val current = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { events.success(read(context)) }
        }
        try {
            context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(KEY), false, current)
            observer = current
            events.success(read(context))
        } catch (_: Exception) { events.success(null) }
    }
    override fun onCancel(arguments: Any?) = close()
    fun close() {
        observer?.let {
            try { context.contentResolver.unregisterContentObserver(it) } catch (_: Exception) {}
        }
        observer = null
    }
    companion object {
        private const val KEY = "high_text_contrast_enabled"
        fun read(context: Context): Boolean? = try {
            Settings.Secure.getInt(context.contentResolver, KEY, 0) == 1
        } catch (_: Exception) { null }
    }
}

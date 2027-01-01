package fr.pmietlicki.nonetchat

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import java.util.UUID
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine

internal fun appScreenLockEnabled(context: Context): Boolean =
    context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        .getBoolean("flutter.application_lock_enabled", false)

class MainActivity : FlutterFragmentActivity() {
    internal val lockWindowIdentity = UUID.randomUUID().toString()
    override fun provideFlutterEngine(context: Context): FlutterEngine = DiscoveryRuntime.forUi(context)
    override fun shouldDestroyEngineWithHost(): Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        acceptShortcut(intent, savedInstanceState != null)
        AndroidShareInbox.receive(this, lockWindowIdentity, intent, savedInstanceState != null)
        super.onCreate(savedInstanceState)
        protectTaskPreview(appScreenLockEnabled(this))
    }

    private fun acceptShortcut(launch: Intent, restored: Boolean) {
        // MainActivity is exported. Discard malformed extras and never use
        // data from another activity as the new Flutter grant.
        val token = if (launch.action == WhistleShortcut.ACTION) {
            try {
                launch.getStringExtra(WhistleShortcut.EXTRA).also {
                    launch.removeExtra(WhistleShortcut.EXTRA)
                }
            } catch (_: RuntimeException) {
                null
            }
        } else null
        whistleShortcut.receive(lockWindowIdentity, launch.action, token, restored, launch.fromHistory)
    }

    override fun onNewIntent(intent: Intent) {
        acceptShortcut(intent, false)
        AndroidShareInbox.receive(this, lockWindowIdentity, intent, false)
        super.onNewIntent(intent)
        DiscoveryRuntime.signalWindowReady(this)
    }

    internal fun protectTaskPreview(enabled: Boolean): Boolean {
        if (isFinishing || isDestroyed) return false
        if (Build.VERSION.SDK_INT >= 33) {
            setRecentsScreenshotEnabled(!enabled)
        } else {
            val secure = WindowManager.LayoutParams.FLAG_SECURE
            if (enabled) window.addFlags(secure) else window.clearFlags(secure)
            val applied = (window.attributes.flags and secure) != 0
            if (applied != enabled) return false
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        DiscoveryRuntime.radiosChanged()
        DiscoveryRuntime.signalWindowReady(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) DiscoveryRuntime.signalWindowLost(this)
        if (!hasFocus) DiscoveryRuntime.talkieWindowLost(this)
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) DiscoveryRuntime.signalWindowReady(this)
    }

    override fun onStop() {
        whistleShortcut.stop(lockWindowIdentity)
        super.onStop()
    }

    override fun onPause() {
        DiscoveryRuntime.signalWindowLost(this)
        DiscoveryRuntime.talkieWindowLost(this)
        super.onPause()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) AndroidShareInbox.retire(lockWindowIdentity)
        super.onDestroy()
    }
}

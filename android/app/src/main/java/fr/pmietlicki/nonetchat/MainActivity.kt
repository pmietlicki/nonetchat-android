package fr.pmietlicki.nonetchat

import android.content.Context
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
        super.onCreate(savedInstanceState)
        protectTaskPreview(appScreenLockEnabled(this))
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
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) DiscoveryRuntime.talkieWindowLost(this)
        super.onWindowFocusChanged(hasFocus)
    }

    override fun onPause() {
        DiscoveryRuntime.talkieWindowLost(this)
        super.onPause()
    }
}

package fr.pmietlicki.nonetchat

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.PluginRegistry
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred

/** Local option gesture only. Construction and observer creation never request
 * permission. A ranging control has no reference to this port. No UWB client,
 * radio, setting, contact grant or system-permission revocation is created here.
 * Android Activity.requestPermissions and Manifest.permission.UWB_RANGING are
 * the API contracts; callback arrays and the current OS grant must both agree. */
internal class FindingAndroidUwbPermission(
    private val original: ActivityPluginBinding,
    private val executor: Executor,
    private val current: () -> Boolean,
) : FindingUwbPermissionPort {
    companion object {
        // App-local callback correlation, never a wire field or work quota.
        // "NC" occupies the high word; no code is reused during this process.
        // ActivityCompat accepts any nonnegative request code on FlutterActivity
        // (plain Activity, not FragmentActivity's legacy 16-bit dispatcher).
        private val next = AtomicInteger(0x4e430000)
        private fun code(): Int = next.incrementAndGet().also {
            check(it ushr 16 == 0x4e43) // Exhaustion refuses another request.
        }
    }
    override fun readyToAsk(): Boolean = try {
        val host = original.activity
        Build.VERSION.SDK_INT >= 34 && current() &&
            !host.isFinishing && !host.isDestroyed && host.hasWindowFocus() &&
            (host as? LifecycleOwner)?.lifecycle?.currentState
                ?.isAtLeast(Lifecycle.State.RESUMED) == true &&
            host.packageManager.hasSystemFeature(PackageManager.FEATURE_UWB) &&
            DiscoverySettings(host).eligible &&
            GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(host) ==
                ConnectionResult.SUCCESS
    } catch (_: Exception) { false }
    override fun granted(): Boolean = try {
        Build.VERSION.SDK_INT >= 34 &&
            ContextCompat.checkSelfPermission(original.activity, Manifest.permission.UWB_RANGING) ==
                PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) { false }

    override fun observer(identity: Any, result: (Any, Boolean) -> Unit): FindingUwbPermissionObserver {
        val requestCode = code()
        return object : FindingUwbPermissionObserver {
            private var launched = false
            private var registered = false
            private var retired = false
            private val listener = PluginRegistry.RequestPermissionsResultListener { code, permissions, grants ->
                if (code != requestCode) false
                else {
                    if (!retired) {
                        val accepted = Build.VERSION.SDK_INT >= 34 &&
                            permissions.size == 1 && grants.size == 1 &&
                            permissions[0] == Manifest.permission.UWB_RANGING &&
                            grants[0] == PackageManager.PERMISSION_GRANTED
                        result(identity, accepted)
                    }
                    true
                }
            }
            override fun launch() {
                check(!retired && !launched && readyToAsk())
                if (Build.VERSION.SDK_INT < 34) error("Provisioned UWB requires API34")
                launched = true
                registered = true // A partial registration stays owned.
                original.addRequestPermissionsResultListener(listener)
                check(current() && readyToAsk())
                ActivityCompat.requestPermissions(original.activity,
                    arrayOf(Manifest.permission.UWB_RANGING), requestCode)
            }
            override suspend fun close() {
                retired = true // Before deregistration or any queued callback.
                if (registered) {
                    original.removeRequestPermissionsResultListener(listener)
                    registered = false
                }
                val drained = CompletableDeferred<Unit>()
                executor.execute { drained.complete(Unit) }
                drained.await()
            }
        }
    }
}

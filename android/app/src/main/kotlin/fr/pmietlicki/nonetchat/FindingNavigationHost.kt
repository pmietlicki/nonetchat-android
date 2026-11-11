package fr.pmietlicki.nonetchat

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Foreground source GPS and screen-relative compass. No remote fix, network
 * provider, background service, permission dialog, map or persistent location. */
internal class FindingNavigationHost(private val context: Context,
    private val scope: CoroutineScope, private val retain: () -> Unit,
    private val release: () -> Unit,
    private val emit: (String, Map<String, Any>) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val locations = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var activity: Activity? = null
    private var lifecycle: Lifecycle? = null
    private var view: View? = null
    private var output: Output? = null
    val owned get() = output != null
    val supported get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)
    private class Output(val binding: Map<String, Any>, val window: FindingSearchWindow) {
        lateinit var capture: FindingNavigationCapture
        var cleanup: FindingCleanup? = null
        var timer: Runnable? = null
        var retired = false
        val localPoint get() = binding["purpose"] == "localPoint"
        val requestSequence = window.sequence
        var pointReply: MethodChannel.Result? = null
        var pointSnapshot: Map<String, Any>? = null
        var starting = true
    }
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener {
        if (!it || !visible()) stopForPolicy()
    }
    private val observer = object : DefaultLifecycleObserver {
        override fun onPause(owner: LifecycleOwner) { stopForPolicy() }
        override fun onStop(owner: LifecycleOwner) { stopForPolicy() }
        override fun onDestroy(owner: LifecycleOwner) { detach() }
    }
    private fun visible(): Boolean {
        val host = activity ?: return false
        return !host.isFinishing && !host.isDestroyed && host.hasWindowFocus() &&
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
    }
    private fun ready(): Boolean = try {
        supported && visible() && DiscoverySettings(context).eligible &&
            (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) &&
            locations.isProviderEnabled(LocationManager.GPS_PROVIDER)
    } catch (_: Exception) { false }
    fun attach(host: Activity) {
        detach(); activity = host; lifecycle = (host as? LifecycleOwner)?.lifecycle
        view = host.window.decorView
        view?.viewTreeObserver?.addOnWindowFocusChangeListener(focusListener)
        lifecycle?.addObserver(observer)
    }
    fun detach() {
        stopForPolicy()
        view?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        lifecycle?.removeObserver(observer)
        activity = null; lifecycle = null; view = null
    }
    private fun live(owned: Output) = output === owned && !owned.retired && owned.window.current && ready()
    private fun echo(owned: Output, state: String) = owned.binding +
        mapOf("version" to 1, state to true, "sequence" to owned.window.sequence)
    private fun publish(owned: Output) {
        if (!live(owned)) { end(owned); return }
        try {
            if (owned.localPoint) {
                if (owned.starting || owned.pointSnapshot != null) return
                val snapshot = owned.capture.snapshot()
                if (!snapshot.containsKey("fix")) return
                owned.pointSnapshot = snapshot
                owned.capture.retire() // First fix only; no second observation.
                drain(owned, null, 0)
            } else emit("navigationFix", echo(owned, "observed") + owned.capture.snapshot())
        }
        catch (_: Exception) { end(owned) }
    }
    private fun integer(call: MethodCall, key: String): Long {
        val raw = call.argument<Any>(key)
        require(raw is Int || raw is Long)
        return (raw as Number).toLong()
    }
    fun handle(call: MethodCall, binding: Map<String, Any>, result: MethodChannel.Result) {
        when (call.method) {
            "prepareNavigation", "capturePoint" -> {
                check(output == null && ready())
                val window = FindingSearchWindow(integer(call, "sequence"), integer(call, "remainingMs"),
                    integer(call, "deadlineMs")) { SystemClock.elapsedRealtime() }
                val owned = Output(binding, window)
                owned.capture = FindingNavigationCapture(AndroidSensors { end(owned) },
                    { live(owned) }, { SystemClock.elapsedRealtimeNanos() }, { fix ->
                        GeomagneticField(fix.latitude.toFloat(), fix.longitude.toFloat(),
                            (fix.altitude?.takeIf { it.isFinite() } ?: 0.0).toFloat(),
                            System.currentTimeMillis()).declination.toDouble()
                    }, { publish(owned) })
                output = owned // Retain even a partially failed SDK registration.
                if (owned.localPoint) owned.pointReply = result
                try {
                    retain(); owned.capture.start(includeHeading = !owned.localPoint)
                    check(live(owned) && window.activate())
                    owned.starting = false
                    schedule(owned)
                    if (owned.localPoint) publish(owned)
                    else result.success(echo(owned, "prepared"))
                } catch (_: Exception) {
                    close(owned, null, 0)
                    if (!owned.localPoint) result.error("UNAVAILABLE", "Finding navigation unavailable", null)
                }
            }
            "renewNavigation", "renewPoint" -> {
                // The first-fix response can cross an already queued renewal.
                // A completed one-shot acknowledges that no sensor remains;
                // it never allocates or starts a replacement capture.
                if (call.method == "renewPoint" && output == null) {
                    result.success(binding + mapOf("version" to 1, "renewed" to true,
                        "completed" to true, "sequence" to integer(call, "sequence")))
                    return
                }
                val owned = output?.takeIf { it.binding == binding } ?: error("Foreign navigation")
                if (owned.localPoint && owned.pointSnapshot != null) {
                    result.success(binding + mapOf("version" to 1, "renewed" to true,
                        "completed" to true, "sequence" to integer(call, "sequence")))
                    return
                }
                check(live(owned) && owned.window.renew(integer(call, "sequence"),
                    integer(call, "remainingMs"), integer(call, "deadlineMs")))
                schedule(owned); publish(owned)
                result.success(echo(owned, "renewed"))
            }
            "fenceNavigation", "fencePoint" -> {
                output?.takeIf { it.binding == binding }?.let { close(it, null, 0) }
                result.success(binding + mapOf("version" to 1, "retired" to true))
            }
            "closeNavigation", "closePoint" -> {
                val owned = output
                if (owned == null) result.success(binding + mapOf("version" to 1, "closed" to true))
                else {
                    check(owned.binding == binding)
                    close(owned, result, call.argument<Int>("attempt") ?: error("Missing close attempt"))
                }
            }
            else -> error("Unknown navigation method")
        }
    }
    private fun schedule(owned: Output) {
        owned.timer?.let { handler.removeCallbacks(it) }
        val remaining = owned.window.remaining
        if (remaining == 0L) { end(owned); return }
        val timer = Runnable { if (live(owned)) schedule(owned) else end(owned) }
        owned.timer = timer; handler.postDelayed(timer, remaining)
    }
    private fun fence(owned: Output, clearPoint: Boolean = true) {
        owned.retired = true; owned.window.retire(); owned.capture.retire()
        owned.timer?.let { handler.removeCallbacks(it) }; owned.timer = null
        if (clearPoint) {
            owned.pointSnapshot = null
            val pending = owned.pointReply; owned.pointReply = null
            pending?.error("UNAVAILABLE", "Local point capture retired", null)
        }
    }
    private fun end(owned: Output) {
        if (owned.retired) return
        fence(owned); close(owned, null, 0)
        try { emit(if (owned.localPoint) "pointEnded" else "navigationEnded", owned.binding) }
        catch (_: Exception) { /* Already fenced. */ }
    }
    fun stopForPolicy() { output?.takeIf { !it.retired }?.let { end(it) } }
    fun checkPolicy() { if (!ready()) stopForPolicy() }
    private fun close(owned: Output, result: MethodChannel.Result?, attempt: Int) {
        fence(owned)
        drain(owned, result, attempt)
    }
    private fun drain(owned: Output, result: MethodChannel.Result?, attempt: Int) {
        val cleanup = owned.cleanup ?: FindingCleanup(scope) {
            owned.capture.close(); check(owned.capture.closed)
            val snapshot = owned.pointSnapshot
            val deliver = !owned.retired && owned.window.current && ready() && snapshot?.containsKey("fix") == true
            fence(owned, clearPoint = false)
            if (output === owned) output = null
            release()
            val pending = owned.pointReply; owned.pointReply = null; owned.pointSnapshot = null
            if (pending != null) {
                if (deliver) pending.success(owned.binding + snapshot!! + mapOf("version" to 1,
                    "captured" to true, "closed" to true, "requestSequence" to owned.requestSequence))
                else pending.error("UNAVAILABLE", "Local point capture retired", null)
            }
        }.also { owned.cleanup = it }
        val job = cleanup.request(attempt)
        scope.launch {
            try { job.await(); result?.success(echo(owned, "closed")) }
            catch (_: Exception) {
                fence(owned)
                result?.error("UNAVAILABLE", "Finding navigation release unconfirmed", null)
            }
        }
    }

    private inner class AndroidSensors(private val stopped: () -> Unit) : FindingNavigationSensorPort {
        private var locationListener: LocationListener? = null
        private var sensorListener: SensorEventListener? = null
        @Suppress("MissingPermission", "DEPRECATION")
        override fun startLocation(changed: (FindingSeekerFix) -> Unit) {
            check(locationListener == null && ready())
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    changed(FindingSeekerFix(location.latitude, location.longitude,
                        if (location.hasAccuracy()) location.accuracy.toDouble() else null,
                        if (location.hasAltitude()) location.altitude else null, location.elapsedRealtimeNanos))
                }
                override fun onProviderDisabled(provider: String) { stopped() }
                override fun onProviderEnabled(provider: String) { /* A new gesture is required. */ }
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) { /* API24 contract. */ }
            }
            locationListener = listener // Before a partial Binder failure.
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0f, listener, Looper.getMainLooper())
        }
        @Suppress("DEPRECATION")
        override fun startHeading(changed: (Double?) -> Unit) {
            check(sensorListener == null && ready())
            val rotation = sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            val acceleration = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val magnetism = sensors.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            if (rotation == null && (acceleration == null || magnetism == null)) return
            val matrix = FloatArray(9); val screen = FloatArray(9); val orientation = FloatArray(3)
            val gravity = FloatArray(3); val magnetic = FloatArray(3)
            var hasGravity = false; var hasMagnetic = false
            var reliable = false
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (event.values.size < 3) { changed(null); return }
                    if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) {
                        reliable = event.accuracy != SensorManager.SENSOR_STATUS_UNRELIABLE
                    }
                    when (event.sensor.type) {
                        Sensor.TYPE_ROTATION_VECTOR -> SensorManager.getRotationMatrixFromVector(matrix, event.values)
                        Sensor.TYPE_ACCELEROMETER -> { event.values.copyInto(gravity, endIndex = 3); hasGravity = true }
                        Sensor.TYPE_MAGNETIC_FIELD -> { event.values.copyInto(magnetic, endIndex = 3); hasMagnetic = true }
                    }
                    if (!reliable || rotation == null && (!hasGravity || !hasMagnetic ||
                            !SensorManager.getRotationMatrix(matrix, null, gravity, magnetic))) {
                        changed(null); return
                    }
                    val display = activity?.windowManager?.defaultDisplay?.rotation
                    val axes = FindingScreenAxes.forRotation(display)
                    if (axes == null || !SensorManager.remapCoordinateSystem(matrix, axes.first, axes.second, screen)) {
                        changed(null); return
                    }
                    SensorManager.getOrientation(screen, orientation)
                    changed(Math.toDegrees(orientation[0].toDouble()))
                }
                override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
                    if (sensor.type != Sensor.TYPE_ACCELEROMETER && accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
                        reliable = false; changed(null)
                    }
                }
            }
            sensorListener = listener
            if (rotation != null) sensors.registerListener(listener, rotation, SensorManager.SENSOR_DELAY_UI)
            else {
                sensors.registerListener(listener, acceleration, SensorManager.SENSOR_DELAY_UI)
                sensors.registerListener(listener, magnetism, SensorManager.SENSOR_DELAY_UI)
            }
        }
        override fun stopLocation() {
            locationListener?.let { locations.removeUpdates(it) }
            locationListener = null
        }
        override fun stopHeading() {
            sensorListener?.let { sensors.unregisterListener(it) }
            sensorListener = null
        }
    }
}

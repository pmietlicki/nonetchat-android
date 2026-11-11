package fr.pmietlicki.nonetchat

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodChannel
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A single owned reservation/request. No hidden API or process network switch. */
class LocalHotspotPlugin : FlutterPlugin, ActivityAware {
    private lateinit var channel: MethodChannel
    private var owner: HotspotOwner? = null
    private var activity: Activity? = null
    fun stopForPolicy() {
        if (Build.VERSION.SDK_INT >= 26) owner?.stopForPolicy()
    }
    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = MethodChannel(binding.binaryMessenger, "fr.pmietlicki.nonetchat/hotspot")
        if (Build.VERSION.SDK_INT >= 26) {
            owner = HotspotOwner(binding.applicationContext, channel) {
                activity?.hasWindowFocus() == true
            }
        }
        channel.setMethodCallHandler { call, result ->
            if (Build.VERSION.SDK_INT < 26) {
                if (call.method == "state") result.success(mapOf("canHost" to false, "canJoin" to false))
                else result.error("UNAVAILABLE", "Local Wi-Fi unavailable", null)
                return@setMethodCallHandler
            }
            val platform = owner
            if (call.method == "state") {
                result.success(platform?.state() ?: mapOf("canHost" to false, "canJoin" to false))
                return@setMethodCallHandler
            }
            if (platform == null) { result.error("UNAVAILABLE", "Local Wi-Fi unavailable", null); return@setMethodCallHandler }
            try {
                val token = call.argument<String>("token") ?: ""
                when (call.method) {
                    "host" -> platform.host(token, result)
                    "join" -> platform.join(token, call.argument<String>("ssid") ?: "",
                        call.argument<String>("password") ?: "", call.argument<String>("host") ?: "",
                        call.argument<Int>("port") ?: 0, result)
                    "stop" -> platform.stop(token, result)
                    else -> result.notImplemented()
                }
            } catch (_: SecurityException) { result.error("PERMISSION", "Local Wi-Fi permission required", null) }
              catch (_: Exception) { result.error("UNAVAILABLE", "Local Wi-Fi unavailable", null) }
        }
    }
    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        if (Build.VERSION.SDK_INT >= 26) owner?.dispose()
        owner = null
    }
    override fun onAttachedToActivity(binding: ActivityPluginBinding) { activity = binding.activity }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = onAttachedToActivity(binding)
    override fun onDetachedFromActivity() { activity = null }
    override fun onDetachedFromActivityForConfigChanges() { activity = null }
}

@RequiresApi(26)
private class HotspotOwner(val context: Context, val channel: MethodChannel,
    private val foreground: () -> Boolean) {
    val main = Handler(Looper.getMainLooper())
    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val supported = wifi != null && context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI)
    private var active: HotspotOperation? = null
    var disposed = false
        private set
    fun state() = mapOf("canHost" to supported, "canJoin" to (supported && Build.VERSION.SDK_INT >= 29))
    private fun allowed(token: String) {
        check(!disposed && supported && active == null && foreground())
        check(DiscoverySettings(context).eligible)
        require(Regex("^[A-Za-z0-9_-]{24}$").matches(token))
        requirePermission()
    }
    fun requirePermission() {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) throw SecurityException()
    }
    fun host(token: String, result: MethodChannel.Result) {
        allowed(token)
        val operation = HostOperation(this, token, result)
        active = operation; operation.start()
    }
    fun join(token: String, ssid: String, password: String, address: String, port: Int, result: MethodChannel.Result) {
        allowed(token)
        if (Build.VERSION.SDK_INT < 29) throw UnsupportedOperationException()
        require(HotspotEndpointPolicy.credentials(ssid, password) && port in 1..65535)
        val target = HotspotEndpointPolicy.address(address) ?: throw IllegalArgumentException()
        val operation = JoinOperation(this, token, result, ssid, password, target, port)
        active = operation; operation.start()
    }
    fun stop(token: String, result: MethodChannel.Result) {
        val operation = active?.takeIf { it.token == token }
        if (operation == null) { result.success(null); return }
        operation.close { success ->
            if (success) result.success(null) else result.error("CLEANUP", "Local Wi-Fi cleanup incomplete", null)
        }
    }
    fun current(operation: HotspotOperation) = !disposed && active === operation && !operation.closed.get()
    fun released(operation: HotspotOperation) { if (active === operation) active = null }
    fun stopForPolicy() { active?.fail("ACCESS") }
    fun dispose() { disposed = true; active?.close { _ -> } }
}

@RequiresApi(26)
private abstract class HotspotOperation(val owner: HotspotOwner, val token: String,
    private var result: MethodChannel.Result?) {
    val closed = AtomicBoolean(false)
    protected val nativeStarted = CountDownLatch(1)
    protected val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "nonet-hotspot-work").apply { isDaemon = true }
    }
    @Volatile protected var platformCleanupFailed = false
    private var cleanupRunning = false
    private var cleanupDone = false
    private val closing = mutableListOf<(Boolean) -> Unit>()
    abstract fun start()
    protected abstract fun cancelPlatform()
    protected open fun drainExtra(deadline: Long): Boolean = true
    protected fun ready(value: Map<String, Any?>) {
        if (!owner.current(this)) return
        val pending = result; result = null
        pending?.success(value)
    }
    fun fail(code: String) {
        owner.main.post {
            if (!owner.current(this)) return@post
            val pending = result; result = null
            pending?.error(code, "Local Wi-Fi unavailable", null)
            if (pending == null) owner.channel.invokeMethod("lost", mapOf("token" to token))
            close { _ -> }
        }
    }
    fun close(done: (Boolean) -> Unit) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (cleanupDone) { done(true); return }
        closing.add(done)
        if (cleanupRunning) return
        cleanupRunning = true; closed.set(true)
        val pending = result; result = null
        if (!owner.disposed) pending?.error("CANCELLED", "Local Wi-Fi cancelled", null)
        platformCleanupFailed = false
        try { cancelPlatform() } catch (_: Exception) { platformCleanupFailed = true }
        worker.shutdownNow()
        Thread({
            val deadline = SystemClock.elapsedRealtime() + CLOSE_MS
            val extra = try { drainExtra(deadline) } catch (_: Exception) { false }
            val drained = try {
                nativeStarted.await((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS) &&
                    worker.awaitTermination((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
            owner.main.post {
                cleanupRunning = false
                val success = extra && drained && !platformCleanupFailed
                if (success) { cleanupDone = true; owner.released(this) }
                val callbacks = closing.toList(); closing.clear()
                callbacks.forEach { it(success) }
            }
        }, "nonet-hotspot-close").apply { isDaemon = true; start() }
    }
    companion object { private const val CLOSE_MS = 90_000L }
}

@RequiresApi(26)
private class HostOperation(owner: HotspotOwner, token: String, result: MethodChannel.Result)
    : HotspotOperation(owner, token, result) {
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var requested = false
    override fun start() {
        worker.execute {
            try {
                val before = addresses()
                owner.main.post {
                    if (!owner.current(this)) { nativeStarted.countDown(); return@post }
                    requested = true
                    try {
                        // The permission can be revoked after initial admission.
                        owner.requirePermission()
                        owner.wifi!!.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                            override fun onStarted(value: WifiManager.LocalOnlyHotspotReservation) {
                                reservation = value
                                if (!owner.current(this@HostOperation)) {
                                    try { value.close(); reservation = null }
                                    catch (_: Exception) { platformCleanupFailed = true }
                                    finally { nativeStarted.countDown() }
                                    return
                                }
                                nativeStarted.countDown()
                                @Suppress("DEPRECATION")
                                val ssid = if (Build.VERSION.SDK_INT >= 30) value.softApConfiguration.ssid else value.wifiConfiguration?.SSID
                                @Suppress("DEPRECATION")
                                val password = if (Build.VERSION.SDK_INT >= 30) value.softApConfiguration.passphrase else value.wifiConfiguration?.preSharedKey
                                if (ssid == null || password == null || !HotspotEndpointPolicy.credentials(ssid, password)) {
                                    fail("UNAVAILABLE"); return
                                }
                                discoverAddress(before, ssid, password)
                            }
                            override fun onFailed(reason: Int) { nativeStarted.countDown(); fail("UNAVAILABLE") }
                            override fun onStopped() { nativeStarted.countDown(); fail("UNAVAILABLE") }
                        }, owner.main)
                    } catch (_: SecurityException) { nativeStarted.countDown(); fail("PERMISSION") }
                      catch (_: Exception) { nativeStarted.countDown(); fail("UNAVAILABLE") }
                }
            } catch (_: Exception) { nativeStarted.countDown(); fail("UNAVAILABLE") }
        }
    }
    private fun addresses(): Set<String> = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp }.flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
        .mapNotNull { it.hostAddress }.filter { HotspotEndpointPolicy.address(it) != null }.toSet()
    private fun discoverAddress(before: Set<String>, ssid: String, password: String) {
        if (!owner.current(this)) return
        worker.execute {
            try {
                repeat(IP_ATTEMPTS) {
                    if (closed.get()) return@execute
                    val upstream = owner.connectivity.allNetworks.flatMap { network ->
                        owner.connectivity.getLinkProperties(network)?.linkAddresses?.mapNotNull { it.address.hostAddress } ?: emptyList()
                    }.toSet()
                    val candidates = addresses() - before - upstream
                    if (candidates.isNotEmpty()) {
                        owner.main.post { ready(mapOf("ssid" to ssid, "password" to password, "addresses" to candidates.toList())) }
                        return@execute
                    }
                    Thread.sleep(IP_INTERVAL_MS)
                }
                fail("ADDRESS")
            } catch (_: Exception) { if (!closed.get()) fail("UNAVAILABLE") }
        }
    }
    override fun cancelPlatform() {
        if (!requested) nativeStarted.countDown()
        reservation?.close(); reservation = null
    }
    companion object {
        // google/nearby 1c1bcbe kWifiHotspotCheckIp*.
        private const val IP_ATTEMPTS = 10
        private const val IP_INTERVAL_MS = 500L
    }
}

@RequiresApi(29)
private class JoinOperation(owner: HotspotOwner, token: String, result: MethodChannel.Result,
    private val ssid: String, private val password: String,
    private val target: Inet4Address, private val port: Int)
    : HotspotOperation(owner, token, result) {
    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var proxy: HotspotScopedProxy? = null
    override fun start() {
        try {
            val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(password).build()
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(specifier).build()
            val listener = object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    owner.main.post {
                        if (!owner.current(this@JoinOperation) || proxy != null) return@post
                        val matches = properties.linkAddresses.any { address ->
                            val local = address.address as? Inet4Address
                            local != null && HotspotEndpointPolicy.sameSubnet(target, local, address.prefixLength)
                        }
                        if (!matches) return@post
                        val tunnel = HotspotScopedProxy(network, target, port, owner.main) { fail("CONNECTION") }
                        proxy = tunnel
                        tunnel.start { localPort -> ready(mapOf("proxyPort" to localPort, "proxySecret" to tunnel.secret)) }
                    }
                }
                override fun onUnavailable() { fail("CONNECTION") }
                override fun onLost(network: Network) { fail("CONNECTION") }
            }
            callback = listener
            // The outer human interaction has a two-minute deadline. Do not
            // start a shorter network timer while the system approval is open.
            owner.connectivity.requestNetwork(request, listener)
        } catch (_: Exception) { fail("UNAVAILABLE") }
        finally { nativeStarted.countDown() }
    }
    override fun cancelPlatform() {
        callback?.let {
            try { owner.connectivity.unregisterNetworkCallback(it) }
            catch (_: IllegalArgumentException) { /* Already unregistered. */ }
        }
        callback = null
    }
    override fun drainExtra(deadline: Long): Boolean = proxy?.closeBlocking(deadline) ?: true
}

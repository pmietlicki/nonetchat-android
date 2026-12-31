package fr.pmietlicki.nonetchat

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.aware.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.OsConstants
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Scoped engine bridge. No GMS API, process-wide network switch or identity. */
class WifiAwarePlugin : FlutterPlugin {
    private lateinit var channel: MethodChannel
    private var platform: AwarePlatform? = null
    fun stopForPolicy() {
        if (Build.VERSION.SDK_INT >= 26) platform?.stopForPolicy()
    }
    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = MethodChannel(binding.binaryMessenger, "fr.pmietlicki.nonetchat/wifi_aware")
        if (Build.VERSION.SDK_INT >= 26) {
            platform = AwarePlatform(binding.applicationContext, channel)
        }
        channel.setMethodCallHandler { call, result ->
            if (Build.VERSION.SDK_INT < 26) {
                if (call.method == "state") result.success(mapOf("supported" to false))
                else result.error("UNAVAILABLE", "Aware unsupported", null)
                return@setMethodCallHandler
            }
            val owner = platform
            if (call.method == "state") {
                result.success(owner?.state() ?: mapOf("supported" to false))
                return@setMethodCallHandler
            }
            if (owner == null) { result.error("UNAVAILABLE", "Aware unsupported", null); return@setMethodCallHandler }
            try {
                val token = call.argument<String>("token") ?: ""
                when (call.method) {
                    "start" -> {
                        owner.start(token, call.argument<String>("role") ?: "", call.argument<String>("psk") ?: "")
                        result.success(null)
                    }
                    "parameters" -> { owner.parameters(token, call.argument<Map<String, Any?>>("parameters") ?: emptyMap()); result.success(null) }
                    "write" -> owner.write(token, call.argument<ByteArray>("bytes") ?: byteArrayOf(), result)
                    "stop" -> owner.stop(token, result)
                    else -> result.notImplemented()
                }
            } catch (_: SecurityException) { result.error("PERMISSION", "Aware permission required", null) }
              catch (_: Exception) { result.error("UNAVAILABLE", "Aware operation unavailable", null) }
        }
    }
    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        if (Build.VERSION.SDK_INT >= 26) platform?.dispose()
        platform = null
    }
}

@RequiresApi(26)
private class AwarePlatform(val context: Context, val channel: MethodChannel) {
    val main = Handler(Looper.getMainLooper())
    val manager = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
    val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var disposed = false
    private var active: AwareTransfer? = null
    private val supported = context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) && manager != null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (disposed) return
            // Ignore untrusted broadcast extras; the manager is authoritative.
            if (!available()) active?.fail("UNAVAILABLE")
            emit(mapOf("type" to "availability"))
        }
    }
    init {
        // Subscribe BEFORE the first availability read (Android guide).
        ContextCompat.registerReceiver(context, receiver,
            IntentFilter(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    fun available(): Boolean = try { supported && manager?.isAvailable == true } catch (_: Exception) { false }
    fun resources(): Map<String, Int?> {
        // API 31 may return null until attached. These local counters contain no
        // peer, interface address, discovery identifier or network credential.
        if (Build.VERSION.SDK_INT >= 31) {
            val value = try { manager?.availableAwareResources } catch (_: Exception) { null }
            return mapOf("availableDataPaths" to value?.availableDataPathsCount,
                "availablePublishSessions" to value?.availablePublishSessionsCount,
                "availableSubscribeSessions" to value?.availableSubscribeSessionsCount)
        }
        return mapOf("availableDataPaths" to null, "availablePublishSessions" to null,
            "availableSubscribeSessions" to null)
    }
    fun state(): Map<String, Any?> {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val location = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locationOn = try {
            if (Build.VERSION.SDK_INT >= 28) location.isLocationEnabled
            else location.isProviderEnabled(LocationManager.GPS_PROVIDER) || location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) { false }
        return mapOf("supported" to supported, "available" to available(),
            "wifiEnabled" to wifi.isWifiEnabled, "locationRequired" to (Build.VERSION.SDK_INT <= 32), "locationEnabled" to locationOn) + resources()
    }
    fun requirePermission() {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) throw SecurityException()
    }
    fun start(token: String, role: String, psk: String) {
        check(!disposed && active == null && available())
        check(DiscoverySettings(context).eligible) { "Local access unavailable" }
        requirePermission()
        require(Regex("^[A-Za-z0-9_-]{24}$").matches(token))
        require(Regex("^[A-Za-z0-9_-]{43}$").matches(psk))
        require(role == "listener" || role == "connector")
        val transfer = AwareTransfer(this, token, role == "listener", psk)
        active = transfer
        try { transfer.start() } catch (error: Exception) { transfer.fail("UNAVAILABLE"); throw error }
    }
    fun parameters(token: String, value: Map<String, Any?>) { active?.takeIf { it.token == token }?.parameters(value) }
    fun write(token: String, bytes: ByteArray, result: MethodChannel.Result) {
        val transfer = active?.takeIf { it.token == token && !it.closed.get() }
        if (transfer == null) { result.error("CLOSED", "Aware link closed", null); return }
        transfer.write(bytes, result)
    }
    fun stop(token: String, result: MethodChannel.Result) {
        val transfer = active?.takeIf { it.token == token }
        if (transfer == null) { result.success(null); return }
        transfer.close { success ->
            if (success) result.success(null) else result.error("CLEANUP", "Aware cleanup incomplete", null)
        }
    }
    fun current(transfer: AwareTransfer) = !disposed && active === transfer && !transfer.closed.get()
    fun stopForPolicy() { active?.fail("ACCESS") }
    fun released(transfer: AwareTransfer) { if (active === transfer) active = null }
    fun emit(value: Map<String, Any?>, acknowledgement: (() -> Unit)? = null) {
        if (disposed) { acknowledgement?.invoke(); return }
        channel.invokeMethod("event", value, object : MethodChannel.Result {
            override fun success(result: Any?) { acknowledgement?.invoke() }
            override fun error(code: String, message: String?, details: Any?) { acknowledgement?.invoke() }
            override fun notImplemented() { acknowledgement?.invoke() }
        })
    }
    fun dispose() {
        disposed = true
        try { context.unregisterReceiver(receiver) } catch (_: Exception) { }
        active?.close { _ -> }
    }
}

/** Main thread only. WifiAwareSession.close() destroys even discoveries whose
 * start callbacks are still queued. Calling close on such a child afterwards
 * can throw on Android 12 because its client ID no longer exists. */
internal class AwareSessions<D : AutoCloseable> {
    private var parent: AutoCloseable? = null
    private var child: D? = null
    private var retiring = false
    private var attachmentEnded = false
    private var discoveryEnded = false
    private var closeFailed = false
    val discovery: D? get() = if (retiring) null else child
    val released: Boolean get() = !closeFailed && parent == null && child == null

    fun attached(value: AutoCloseable, current: Boolean): Boolean {
        // A terminal callback invalidates the client before the posted failure
        // reaches the owner. A stop still awaiting its first attachment, on
        // the other hand, must take ownership of that handle and close it.
        // Each transfer issues one attach and one discovery. Neither a
        // duplicate callback nor a different handle may replace the original
        // or retry a failed close on behalf of the next explicit stop.
        if (attachmentEnded || parent != null) return false
        parent = value
        if (current && !retiring) return true
        close()
        return false
    }

    fun started(value: D, current: Boolean) {
        if (parent == null || discoveryEnded || child != null) return
        // A failed parent close still owns the child for the next explicit
        // stop. A late callback must never make it available to the transfer.
        if (!current) retiring = true
        child = value
    }

    fun discoveryTerminated() {
        discoveryEnded = true
        child = null
    }

    fun terminated() {
        attachmentEnded = true
        discoveryTerminated()
        parent = null
        retiring = true
    }

    fun close() {
        retiring = true
        try {
            child?.let {
                it.close()
                discoveryTerminated()
            }
            parent?.let {
                it.close()
                attachmentEnded = true
            }
            parent = null
            closeFailed = false
        } catch (_: Exception) {
            // Keep the original handle and reservation for a later stop.
            closeFailed = true
        }
    }
}

@RequiresApi(26)
private class AwareTransfer(val owner: AwarePlatform, val token: String,
    private val listener: Boolean, private val passphrase: String) {
    val closed = AtomicBoolean(false)
    private val closingCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var cleanupRunning = false
    private val attachFinished = CountDownLatch(1)
    private val discoveryFinished = CountDownLatch(1)
    private var cleanupDone = false
    private val sessions = AwareSessions<DiscoverySession>()
    private var peer: PeerHandle? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var network: Network? = null
    private var properties: LinkProperties? = null
    @Volatile private var remoteAddress: Inet6Address? = null
    private var remotePort = 0
    private var connectionStarted = false
    private var endpointSent = false
    @Volatile private var server: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var frames: AwareSocketFrames? = null
    private val connector = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "nonet-aware-connect").apply { isDaemon = true } }
    private val reader = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "nonet-aware-read").apply { isDaemon = true } }
    private val writer = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(MAX_PENDING_WRITES), { runnable -> Thread(runnable, "nonet-aware-write").apply { isDaemon = true } })
    private val publicNonce = token.toByteArray(Charsets.US_ASCII)

    fun start() {
        try {
            owner.requirePermission()
            owner.manager!!.attach(object : AttachCallback() {
                override fun onAttached(value: WifiAwareSession) {
                    try {
                        val current = owner.current(this@AwareTransfer)
                        if (!sessions.attached(value, current)) {
                            discoveryFinished.countDown()
                            return
                        }
                        // Attaching is asynchronous; recheck before discovery.
                        owner.requirePermission()
                        val callbacks = discoveryCallbacks()
                        val name = "nonet-v4-$token"
                        if (listener) value.publish(PublishConfig.Builder().setServiceName(name)
                            .setServiceSpecificInfo(publicNonce).build(), callbacks, owner.main)
                        else value.subscribe(SubscribeConfig.Builder().setServiceName(name).build(), callbacks, owner.main)
                    } catch (_: SecurityException) { discoveryFinished.countDown(); fail("PERMISSION") }
                      catch (_: Exception) { discoveryFinished.countDown(); fail("UNAVAILABLE") }
                    finally { attachFinished.countDown() }
                }
                override fun onAttachFailed() {
                    attachFinished.countDown(); discoveryFinished.countDown(); fail("UNAVAILABLE")
                }
                override fun onAwareSessionTerminated() {
                    sessions.terminated()
                    attachFinished.countDown(); discoveryFinished.countDown(); fail("UNAVAILABLE")
                }
            }, owner.main)
        } catch (error: Exception) {
            attachFinished.countDown(); discoveryFinished.countDown(); throw error
        }
    }
    private fun discoveryCallbacks() = object : DiscoverySessionCallback() {
        override fun onPublishStarted(value: PublishDiscoverySession) = started(value)
        override fun onSubscribeStarted(value: SubscribeDiscoverySession) = started(value)
        private fun started(value: DiscoverySession) {
            try {
                sessions.started(value, owner.current(this@AwareTransfer))
            } finally { discoveryFinished.countDown() }
        }
        override fun onSessionConfigFailed() { discoveryFinished.countDown(); fail("UNAVAILABLE") }
        override fun onSessionTerminated() {
            sessions.discoveryTerminated()
            discoveryFinished.countDown(); fail("UNAVAILABLE")
        }
        override fun onServiceDiscovered(handle: PeerHandle, info: ByteArray, filters: MutableList<ByteArray>) {
            if (listener || !owner.current(this@AwareTransfer) || peer != null || !info.contentEquals(publicNonce)) return
            peer = handle
            try { sessions.discovery?.sendMessage(handle, 0, publicNonce) } catch (_: Exception) { fail("CONNECTION") }
        }
        override fun onMessageReceived(handle: PeerHandle, message: ByteArray) {
            if (!owner.current(this@AwareTransfer) || !message.contentEquals(publicNonce)) return
            val selected = peer
            if (selected != null && selected != handle) return
            peer = handle
            requestNetwork(handle)
        }
        override fun onMessageSendFailed(messageId: Int) { fail("CONNECTION") }
    }
    private fun requestNetwork(handle: PeerHandle) {
        if (!owner.current(this) || callback != null) return
        val discoverySession = sessions.discovery ?: return
        try {
            if (listener) {
                server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(Inet6Address.getByAddress(ByteArray(16)), 0))
                }
            }
            @Suppress("DEPRECATION")
            val specifier = if (Build.VERSION.SDK_INT >= 29) {
                WifiAwareNetworkSpecifier.Builder(discoverySession, handle).setPskPassphrase(passphrase).apply {
                    if (listener) { setPort(server!!.localPort); setTransportProtocol(OsConstants.IPPROTO_TCP) }
                }.build()
            } else discoverySession.createNetworkSpecifierPassphrase(handle, passphrase)
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                .setNetworkSpecifier(specifier).build()
            val callbacks = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(value: Network) { owner.main.post { if (owner.current(this@AwareTransfer)) { network = value; maybeConnect() } } }
                override fun onCapabilitiesChanged(value: Network, caps: NetworkCapabilities) {
                    owner.main.post {
                        if (!owner.current(this@AwareTransfer)) return@post
                        network = value
                        if (Build.VERSION.SDK_INT >= 29) {
                            val info = caps.transportInfo as? WifiAwareNetworkInfo
                            if (info?.peerIpv6Addr != null) remoteAddress = info.peerIpv6Addr
                            if (!listener && info != null && info.port > 0) remotePort = info.port
                        }
                        maybeConnect()
                    }
                }
                override fun onLinkPropertiesChanged(value: Network, links: LinkProperties) {
                    owner.main.post {
                        if (!owner.current(this@AwareTransfer)) return@post
                        network = value; properties = links
                        publishEndpoint(); maybeConnect()
                    }
                }
                override fun onUnavailable() { fail("CONNECTION") }
                override fun onLost(value: Network) { fail("CONNECTION") }
            }
            callback = callbacks
            owner.connectivity.requestNetwork(request, callbacks, NETWORK_REQUEST_TIMEOUT_MS)
            if (listener) discoverySession.sendMessage(handle, 1, publicNonce)
        } catch (_: Exception) { fail("CONNECTION") }
    }
    fun parameters(value: Map<String, Any?>) {
        if (closed.get() || listener) return
        val ip = value["ipv6"] as? String ?: return
        val port = (value["port"] as? Number)?.toInt() ?: return
        if (!Regex("^fe[89ab][0-9a-f]{29}$").matches(ip) || port !in 1..65535 || connectionStarted) return
        val address = ByteArray(16) { ip.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        remoteAddress = Inet6Address.getByAddress(null, address, 0)
        remotePort = port
        maybeConnect()
    }
    private fun publishEndpoint() {
        if (!listener || endpointSent) return
        val port = server?.localPort ?: return
        val ip = properties?.linkAddresses?.map { it.address }?.filterIsInstance<Inet6Address>()?.firstOrNull { it.isLinkLocalAddress } ?: return
        endpointSent = true
        val hex = ip.address.joinToString("") { "%02x".format(it.toInt() and 255) }
        owner.emit(mapOf("type" to "parameters", "token" to token,
            "parameters" to mapOf("port" to port, "ipv6" to hex)))
    }
    private fun maybeConnect() {
        if (!owner.current(this) || connectionStarted) return
        val selectedNetwork = network ?: return
        val links = properties ?: owner.connectivity.getLinkProperties(selectedNetwork) ?: return
        if (listener) {
            val listening = server ?: return
            val localAddresses = links.linkAddresses.map { it.address }.filterIsInstance<Inet6Address>().filter { it.isLinkLocalAddress }
            if (localAddresses.isEmpty()) return
            connectionStarted = true
            connector.execute {
                try {
                    val deadline = SystemClock.elapsedRealtime() + ACCEPT_TIMEOUT_MS
                    var accepted: Socket? = null
                    while (!closed.get() && accepted == null) {
                        val remaining = deadline - SystemClock.elapsedRealtime()
                        if (remaining <= 0) throw IOException("Aware accept deadline")
                        listening.soTimeout = remaining.coerceAtMost(ACCEPT_TIMEOUT_MS.toLong()).toInt()
                        val candidate = listening.accept()
                        // A wildcard socket is required before NDP to advertise
                        // its ephemeral port. Never admit a prequeued LAN/VPN
                        // connection: its local address must belong to this NAN
                        // interface, and its remote address must be link-local.
                        if (AwareSocketAdmission.accepts(candidate.localAddress,
                            candidate.inetAddress, localAddresses, remoteAddress)) {
                            accepted = candidate
                        } else candidate.close()
                    }
                    if (accepted == null) throw IOException("Aware cancelled")
                    listening.close(); server = null
                    connected(accepted)
                } catch (_: Exception) { if (!closed.get()) fail("CONNECTION") }
            }
        } else {
            val address = remoteAddress ?: return
            val port = remotePort
            if (port !in 1..65535 || !address.isLinkLocalAddress) return
            val scope = links.interfaceName?.let { NetworkInterface.getByName(it) } ?: return
            val scoped = Inet6Address.getByAddress(null, address.address, scope)
            connectionStarted = true
            connector.execute {
                var connectedSocket: Socket? = null
                for (attempt in 1..CLIENT_SOCKET_ATTEMPTS) {
                    if (closed.get()) break
                    var candidate: Socket? = null
                    try {
                        Thread.sleep(CLIENT_SOCKET_RETRY_DELAY_MS)
                        if (closed.get()) break
                        candidate = selectedNetwork.socketFactory.createSocket()
                        socket = candidate // close cancels an outstanding connect
                        candidate.tcpNoDelay = true
                        candidate.keepAlive = true
                        candidate.connect(InetSocketAddress(scoped, port), CLIENT_CONNECT_TIMEOUT_MS)
                        connectedSocket = candidate
                        break
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        try { candidate?.close() } catch (_: Exception) { }
                        break
                    } catch (_: Exception) {
                        try { candidate?.close() } catch (_: Exception) { }
                    }
                }
                if (connectedSocket == null) { if (!closed.get()) fail("CONNECTION") }
                else connected(connectedSocket)
            }
        }
    }
    private fun connected(value: Socket) {
        socket = value
        // Publish the socket before the cancellation check so a concurrent
        // cleanup cannot miss a just-completed accept/connect.
        if (closed.get()) { value.close(); return }
        value.tcpNoDelay = true; value.keepAlive = true
        value.soTimeout = READ_TIMEOUT_MS
        val codec = AwareSocketFrames(value.getInputStream(), value.getOutputStream())
        frames = codec
        owner.main.post {
            if (owner.current(this)) owner.emit(mapOf("type" to "connected", "token" to token))
        }
        reader.execute {
            try {
                while (!closed.get()) {
                    val bytes = codec.read()
                    val delivered = CountDownLatch(1)
                    owner.main.post {
                        if (!owner.current(this)) delivered.countDown()
                        else owner.emit(mapOf("type" to "packet", "token" to token, "bytes" to bytes)) { delivered.countDown() }
                    }
                    // Exactly one native packet awaits Dart admission. Shutdown
                    // interrupts this wait even if the engine disappeared.
                    delivered.await()
                }
            } catch (_: Exception) { if (!closed.get()) fail("CONNECTION") }
        }
    }
    private val pendingWrites = mutableSetOf<WriteRequest>()
    private inner class WriteRequest(val bytes: ByteArray, val result: MethodChannel.Result) : Runnable {
        private val completed = AtomicBoolean(false)
        fun finish(success: Boolean) {
            if (!completed.compareAndSet(false, true)) return
            owner.main.post {
                pendingWrites.remove(this)
                if (success && !closed.get()) result.success(null)
                else result.error("CLOSED", "Aware write unavailable", null)
            }
        }
        override fun run() {
            try {
                if (closed.get()) throw IOException("Aware closed")
                val codec = frames ?: throw IOException("Aware not connected")
                codec.write(bytes); finish(true)
            } catch (_: Exception) { finish(false); if (!closed.get()) fail("CONNECTION") }
        }
    }
    fun write(bytes: ByteArray, result: MethodChannel.Result) {
        if (closed.get() || frames == null || bytes.isEmpty() || bytes.size > AwareSocketFrames.MAX_FRAME_BYTES || pendingWrites.size >= MAX_PENDING_WRITES) {
            result.error("UNAVAILABLE", "Aware write window unavailable", null); return
        }
        val request = WriteRequest(bytes.copyOf(), result)
        pendingWrites.add(request)
        try { writer.execute(request) } catch (_: RejectedExecutionException) { request.finish(false) }
    }
    fun fail(code: String) {
        owner.main.post {
            if (!owner.current(this)) return@post
            owner.emit(mapOf("type" to "failed", "token" to token, "code" to code))
            close { _ -> }
        }
    }
    fun close(done: (Boolean) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) { owner.main.post { close(done) }; return }
        if (cleanupDone) { done(true); return }
        closingCallbacks.add(done)
        if (cleanupRunning) return
        cleanupRunning = true
        closed.set(true)
        pendingWrites.toList().forEach { it.finish(false) }
        callback?.let { try { owner.connectivity.unregisterNetworkCallback(it) } catch (_: Exception) { } }
        callback = null
        sessions.close()
        Thread({
            // Socket close and executor drain never run on the Android UI thread.
            try { socket?.close() } catch (_: Exception) { }
            try { server?.close() } catch (_: Exception) { }
            socket = null; server = null; frames = null
            connector.shutdownNow(); reader.shutdownNow(); writer.shutdownNow()
            // close() must settle before releasing ownership. The existing
            // application close/write bound is 90s; a failed drain retains the
            // native reservation rather than overlapping a new callback owner.
            val until = SystemClock.elapsedRealtime() + READ_TIMEOUT_MS
            val drained = try {
                val attached = attachFinished.await((until - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                val discovered = discoveryFinished.await((until - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                attached && discovered && listOf<ExecutorService>(connector, reader, writer).all {
                    val remaining = until - SystemClock.elapsedRealtime()
                    remaining > 0 && it.awaitTermination(remaining, TimeUnit.MILLISECONDS)
                }
            } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
            owner.main.post {
                cleanupRunning = false
                val success = drained && sessions.released
                if (success) {
                    cleanupDone = true
                    owner.released(this)
                }
                // A failed drain replies explicitly but keeps the reservation.
                // A later stop can finish a previously stuck native worker.
                val callbacks = closingCallbacks.toList(); closingCallbacks.clear()
                callbacks.forEach { it(success) }
            }
        }, "nonet-aware-close").apply { isDaemon = true; start() }
    }
    companion object {
        // Bitchat Android 6ade682 WifiAwareMeshService and SyncedSocket.
        private const val NETWORK_REQUEST_TIMEOUT_MS = 30_000
        private const val ACCEPT_TIMEOUT_MS = 30_000
        private const val CLIENT_CONNECT_TIMEOUT_MS = 7_000
        private const val CLIENT_SOCKET_RETRY_DELAY_MS = 750L
        private const val CLIENT_SOCKET_ATTEMPTS = 3
        private const val READ_TIMEOUT_MS = 90_000
        // Existing CommittedChannel.capacity, not an unbounded executor queue.
        private const val MAX_PENDING_WRITES = 24
    }
}

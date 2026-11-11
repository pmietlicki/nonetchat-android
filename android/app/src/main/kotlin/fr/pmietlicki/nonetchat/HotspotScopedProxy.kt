package fr.pmietlicki.nonetchat

import android.net.Network
import android.os.Handler
import android.os.SystemClock
import java.security.SecureRandom
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One loopback TCP bridge, bound remotely to the requested app-only Network.
 * Dart's existing WebSocket remains the HTTP/frame parser. No process binding,
 * arbitrary destination, proxy configuration or raw credential logging.
 */
internal class HotspotScopedProxy(
    private val network: Network,
    private val target: Inet4Address,
    private val port: Int,
    private val main: Handler,
    private val lost: () -> Unit
) {
    private val closed = AtomicBoolean(false)
    val secret = ByteArray(HotspotProxyAdmission.SECRET_BYTES).also { SecureRandom().nextBytes(it) }
    private val workers = Executors.newFixedThreadPool(3) { task ->
        Thread(task, "nonet-hotspot-socket").apply { isDaemon = true }
    }
    @Volatile private var server: ServerSocket? = null
    @Volatile private var local: Socket? = null
    @Volatile private var remote: Socket? = null

    fun start(ready: (Int) -> Unit) {
        workers.execute {
            try {
                val listener = ServerSocket()
                server = listener
                if (closed.get()) { listener.close(); return@execute }
                listener.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0))
                main.post { if (!closed.get()) ready(listener.localPort) }
                val accepted = HotspotProxyAdmission.acceptSocket(listener, secret,
                    CONNECT_MS, INTRODUCTION_MS, { closed.get() }, { local = it },
                    { SystemClock.elapsedRealtime() })
                listener.close(); server = null
                if (closed.get() || !accepted.inetAddress.isLoopbackAddress) {
                    accepted.close(); throw IOException("Local proxy closed")
                }
                val outbound = network.socketFactory.createSocket()
                remote = outbound // cancellation also owns a pending connect
                if (closed.get()) { outbound.close(); return@execute }
                outbound.connect(InetSocketAddress(target, port), CONNECT_MS)
                for (socket in listOf(accepted, outbound)) {
                    socket.tcpNoDelay = true
                    socket.keepAlive = true
                    socket.soTimeout = SOCKET_IDLE_MS
                }
                workers.execute { pipe(accepted, outbound) }
                workers.execute { pipe(outbound, accepted) }
            } catch (_: Exception) { if (!closed.get()) main.post(lost) }
        }
    }

    private fun pipe(source: Socket, destination: Socket) {
        try {
            val input = source.getInputStream()
            val output = destination.getOutputStream()
            val buffer = ByteArray(AwareSocketFrames.MAX_FRAME_BYTES)
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        } catch (_: Exception) { }
        finally { if (!closed.get()) main.post(lost) }
    }

    /** Called only by the owner's cleanup worker, never by the UI or a pipe. */
    fun closeBlocking(deadline: Long): Boolean {
        closed.set(true)
        var success = true
        for (socket in listOf<java.io.Closeable?>(server, local, remote)) {
            try { socket?.close() } catch (_: Exception) { success = false }
        }
        workers.shutdownNow()
        val drained = try { workers.awaitTermination((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        return success && drained
    }

    companion object {
        // Existing LAN connect and application socket/close bounds.
        private const val CONNECT_MS = 10_000
        // Existing authenticated fast-lane introduction budget.
        private const val INTRODUCTION_MS = 5_000
        private const val SOCKET_IDLE_MS = 90_000
    }
}

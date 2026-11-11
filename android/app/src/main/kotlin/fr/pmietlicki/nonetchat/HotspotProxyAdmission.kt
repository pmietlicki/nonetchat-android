package fr.pmietlicki.nonetchat

import java.io.EOFException
import java.io.InputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest

/** Internal local preface only, never a mesh frame or private peer credential. */
internal object HotspotProxyAdmission {
    private val MAGIC = byteArrayOf(0x4e, 0x43, 0x48, 0x50) // NCHP
    const val SECRET_BYTES = 32 // Independent 256-bit, per-proxy CSPRNG nonce.
    fun accept(input: InputStream, secret: ByteArray, beforeRead: () -> Unit = {}): Boolean {
        require(secret.size == SECRET_BYTES)
        val preface = ByteArray(MAGIC.size + SECRET_BYTES)
        var offset = 0
        while (offset < preface.size) {
            beforeRead()
            val count = input.read(preface, offset, preface.size - offset)
            if (count < 0) throw EOFException()
            offset += count
        }
        return MessageDigest.isEqual(MAGIC, preface.copyOfRange(0, MAGIC.size)) &&
            MessageDigest.isEqual(secret, preface.copyOfRange(MAGIC.size, preface.size))
    }

    fun acceptSocket(server: ServerSocket, secret: ByteArray,
        timeoutMillis: Int, proofMillis: Int, closed: () -> Boolean,
        candidateOwned: (Socket) -> Unit,
        now: () -> Long = { System.nanoTime() / 1_000_000 }): Socket {
        val deadline = now() + timeoutMillis
        while (!closed()) {
            val remaining = deadline - now()
            if (remaining <= 0) throw SocketTimeoutException("Local proxy accept deadline")
            server.soTimeout = remaining.toInt()
            val candidate = server.accept()
            candidateOwned(candidate)
            var admitted = false
            try {
                val proofDeadline = minOf(deadline, now() + proofMillis)
                val valid = candidate.inetAddress.isLoopbackAddress && accept(candidate.getInputStream(), secret) {
                    val left = proofDeadline - now()
                    if (left <= 0 || closed()) throw SocketTimeoutException("Local proxy proof deadline")
                    candidate.soTimeout = left.toInt()
                }
                if (valid && !closed()) { admitted = true; return candidate }
            } catch (_: IOException) { /* Invalid/absent proof never consumes the sole slot. */ }
            finally { if (!admitted) candidate.close() }
        }
        throw IOException("Local proxy closed")
    }
}

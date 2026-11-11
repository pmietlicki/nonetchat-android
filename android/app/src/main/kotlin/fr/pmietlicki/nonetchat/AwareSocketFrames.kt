package fr.pmietlicki.nonetchat

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Transfer-only TCP framing, never an identity or a durable receipt.
 * Bitchat Android 6ade682 SyncedSocket: big-endian length then <= 64 KiB.
 * Noise already supplies keepalives, so an empty raw frame is invalid here.
 */
internal class AwareSocketFrames(input: InputStream, output: OutputStream) {
    private val reader = DataInputStream(input)
    private val writer = DataOutputStream(output)
    private val writeLock = Any()

    fun read(): ByteArray {
        val length = reader.readInt()
        if (length <= 0 || length > MAX_FRAME_BYTES) throw IOException("Invalid Aware frame length")
        return ByteArray(length).also { reader.readFully(it) }
    }
    fun write(bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > MAX_FRAME_BYTES) throw IOException("Invalid Aware frame length")
        synchronized(writeLock) {
            writer.writeInt(bytes.size)
            writer.write(bytes)
            writer.flush()
        }
    }
    companion object {
        // Same transport bound as SecureSession.maxPacketBytes. Application
        // payloads retain the smaller existing 32-KiB limit.
        const val MAX_FRAME_BYTES = 65_536
    }
}

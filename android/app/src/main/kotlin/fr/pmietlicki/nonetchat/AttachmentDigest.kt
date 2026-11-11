package fr.pmietlicki.nonetchat

import java.io.File
import java.security.MessageDigest

internal class AttachmentLengthException : java.io.IOException("Attachment size changed")

internal object OwnedAttachmentFiles {
    fun resolve(roots: List<File>, requested: File): File {
        val source = requested.canonicalFile
        require(source.isFile && roots.any {
            val root = it.canonicalFile
            root.isDirectory && source.parentFile == root
        })
        return source
    }
}

/** Local owned files only. No caller-provided digest and no file-sized buffer. */
internal object AttachmentDigest {
    private const val MAX_BYTES = 2_000_000_000L

    fun sha256(root: File, requested: File, expectedSize: Long): String {
        require(expectedSize in 0..MAX_BYTES)
        val source = OwnedAttachmentFiles.resolve(listOf(root), requested)
        if (source.length() != expectedSize) throw AttachmentLengthException()
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        source.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                count += size
                if (count > expectedSize) throw AttachmentLengthException()
                digest.update(buffer, 0, size)
            }
        }
        if (count != expectedSize || source.length() != expectedSize) throw AttachmentLengthException()
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

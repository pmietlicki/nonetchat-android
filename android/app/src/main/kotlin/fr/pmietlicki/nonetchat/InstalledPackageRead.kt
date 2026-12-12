package fr.pmietlicki.nonetchat

import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Private installed-file selector, never returned in HTTP or diagnostics. */
internal data class InstalledPackageDescriptor(
    val path: String, val versionName: String, val versionCode: Long,
    val certificateSha256: String, val device: Long, val inode: Long, val length: Long,
)

internal data class InstalledPackageIdentity(val device: Long, val inode: Long, val length: Long)

/** Implementations retain one original read-only descriptor, not a pathname. */
internal interface InstalledPackageFile {
    fun identity(): InstalledPackageIdentity
    fun read(offset: Long, target: ByteArray): Int
    fun close()
}

internal data class InstalledPackageManifest(
    val versionName: String, val versionCode: Long, val length: Long,
    val sha256: String, val certificateSha256: String,
)

/** One original operation on the existing serial storage executor.
 * Retirement is immediate on the calling thread; closing is queued behind the
 * original open/hash/reads. A failed original close retains its reservation.
 * Flow: Briar WebServer.serveApk, without copying GPL implementation.
 */
internal class InstalledPackageReads(
    private val describe: () -> InstalledPackageDescriptor?,
    private val acquire: (InstalledPackageDescriptor) -> InstalledPackageFile,
    private val execute: (() -> Unit) -> Unit,
    private val deliver: (() -> Unit) -> Unit,
) {
    companion object {
        // nonet_transport FileTransferLayout.segmentBytes. This is a bounded
        // method-channel read buffer, not a new APK size or protocol quota.
        const val READ_BYTES = 16 * 1024
        private val TOKEN = Regex("^[A-Za-z0-9_-]{24}$") // InventoryIds.idBytes=18
        private val DIGEST = Regex("^[0-9a-f]{64}$")
    }

    private class Operation(val token: String) {
        val retired = AtomicBoolean(false)
        var file: InstalledPackageFile? = null // serial executor only
        var descriptor: InstalledPackageDescriptor? = null
        var ready = false
        var closing = false
        var closeAttempted = false
        var closeFinished = false
        var closeError: Throwable? = null
        val closers = mutableListOf<(Throwable?) -> Unit>()
    }

    @Volatile private var active: Operation? = null
    @Volatile private var disposed = false

    private fun check(operation: Operation) {
        if (disposed || active !== operation || operation.retired.get()) {
            throw IOException("Installed application read ended")
        }
    }

    private fun identity(operation: Operation, file: InstalledPackageFile) {
        val original = operation.descriptor ?: throw IOException("Installed application unavailable")
        if (file.identity() != InstalledPackageIdentity(original.device, original.inode, original.length)) {
            throw IOException("Installed application changed")
        }
        check(operation)
    }

    @Synchronized fun open(token: String, done: (InstalledPackageManifest?, Throwable?) -> Unit) {
        require(TOKEN.matches(token))
        check(!disposed && active == null)
        val operation = Operation(token)
        active = operation // Publish before the executor/acquirer can reenter.
        try {
            execute {
                try {
                    check(operation)
                    val original = describe()
                    check(operation)
                    if (original == null) {
                        operation.retired.set(true) // e.g. an installed split set
                        deliver { done(null, null) }
                    } else {
                        require(original.path.isNotEmpty() && original.versionName.isNotBlank() &&
                            original.versionCode >= 0 && original.length > 0 &&
                            DIGEST.matches(original.certificateSha256))
                        operation.descriptor = original
                        val file = acquire(original)
                        operation.file = file // Own even a late acquisition.
                        identity(operation, file)
                        val hash = MessageDigest.getInstance("SHA-256")
                        var position = 0L
                        while (position < original.length) {
                            check(operation)
                            val block = ByteArray(minOf(READ_BYTES.toLong(), original.length - position).toInt())
                            val count = file.read(position, block)
                            identity(operation, file)
                            if (count != block.size) throw IOException("Installed application truncated")
                            hash.update(block)
                            position += count
                        }
                        if (describe() != original) throw IOException("Installed application changed")
                        identity(operation, file)
                        val digest = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                        val manifest = InstalledPackageManifest(original.versionName, original.versionCode,
                            original.length, digest, original.certificateSha256)
                        operation.ready = true
                        deliver {
                            if (active === operation && !operation.retired.get() && !disposed) done(manifest, null)
                            else done(null, IOException("Installed application read ended"))
                        }
                    }
                } catch (error: Throwable) {
                    operation.retired.set(true)
                    deliver { done(null, error) }
                }
            }
        } catch (error: Throwable) {
            operation.retired.set(true)
            // No acquisition can have started if the original executor rejects.
            deliver { done(null, error) }
        }
    }

    fun read(token: String, offset: Long, length: Int, done: (ByteArray?, Throwable?) -> Unit) {
        val operation = active ?: throw IOException("Installed application unavailable")
        require(operation.token == token && offset >= 0 && length in 1..READ_BYTES)
        check(operation)
        execute {
            try {
                check(operation)
                val original = operation.descriptor ?: throw IOException("Installed application unavailable")
                val file = operation.file ?: throw IOException("Installed application unavailable")
                check(operation.ready)
                require(offset <= original.length && length.toLong() <= original.length - offset)
                identity(operation, file)
                val block = ByteArray(length)
                if (file.read(offset, block) != length) throw IOException("Installed application truncated")
                identity(operation, file)
                if (describe() != original) throw IOException("Installed application changed")
                check(operation)
                deliver {
                    if (active === operation && !operation.retired.get() && !disposed) done(block, null)
                    else done(null, IOException("Installed application read ended"))
                }
            } catch (error: Throwable) {
                operation.retired.set(true)
                deliver { done(null, error) }
            }
        }
    }

    @Synchronized fun close(token: String, done: (Throwable?) -> Unit) {
        val operation = active
        if (operation == null) { deliver { done(null) }; return }
        require(operation.token == token)
        operation.retired.set(true) // Never wait for the executor to retire.
        if (operation.closeFinished) { deliver { done(operation.closeError) }; return }
        operation.closers.add(done)
        if (operation.closing) return
        operation.closing = true
        try {
            execute {
                if (!operation.closeAttempted) {
                    operation.closeAttempted = true
                    try { operation.file?.close() }
                    catch (error: Throwable) { if (operation.closeError == null) operation.closeError = error }
                }
                finishClose(operation)
            }
        } catch (error: Throwable) {
            if (operation.closeError == null) operation.closeError = error
            finishClose(operation) // Explicit retained failure, never a stranded caller.
        }
    }

    private fun finishClose(operation: Operation) {
        deliver {
            synchronized(this) {
                operation.closeFinished = true
                if (operation.closeError == null && active === operation) active = null
                val callbacks = operation.closers.toList()
                operation.closers.clear()
                val failure = operation.closeError
                callbacks.forEach { callback -> deliver { callback(failure) } }
            }
        }
    }

    @Synchronized fun dispose() {
        disposed = true
        active?.let { close(it.token) {} }
    }

    @Synchronized fun stopForPolicy() {
        active?.let { close(it.token) {} }
    }
}

package fr.pmietlicki.nonetchat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.OpenableColumns
import io.flutter.plugin.common.MethodChannel
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors

internal class SharedContentTooLarge : IOException()
internal class SharedContentNoSpace : IOException()

internal fun shouldImportSharedContent(action: String?, restored: Boolean, fromHistory: Boolean) =
    !restored && !fromHistory && (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE)

internal fun <T> sharedContentSources(
    hasTextExtra: Boolean,
    streams: List<T>?,
    readClip: () -> List<T>,
): List<T> = when {
    streams != null -> streams.distinct()
    hasTextExtra -> emptyList()
    else -> readClip().distinct()
}

/** Foreign reads and cancellation may block. The local cache has its own queue. */
internal class SharedContentWorkers : Closeable {
    private var copies = Executors.newSingleThreadExecutor()
    private val storage = Executors.newSingleThreadExecutor()
    private val cancellations = Executors.newCachedThreadPool()

    fun copy(task: () -> Unit) { copies.execute(task) }
    fun local(task: () -> Unit) { storage.execute(task) }
    fun cancel(task: () -> Unit) { cancellations.execute(task) }
    fun prepareDirectory(parent: File, directory: File, current: () -> Boolean) {
        storage.submit {
            if (!current() || (!parent.mkdirs() && !parent.isDirectory) || !directory.mkdir()) {
                throw IOException("Share cache unavailable")
            }
        }.get()
    }

    fun erase(directory: File, replaceReader: Boolean, done: (Boolean) -> Unit) {
        if (replaceReader) {
            copies.shutdown()
            copies = Executors.newSingleThreadExecutor()
        }
        local { done(directory.deleteRecursively()) }
    }

    override fun close() {
        copies.shutdown()
        storage.shutdown()
        cancellations.shutdown()
    }
}

internal class SharedContentRead {
    private val lock = Any()
    private var active: InputStream? = null
    @Volatile var wanted = true
        private set

    fun <T> use(input: InputStream, copy: (InputStream) -> T): T {
        val held = synchronized(lock) {
            if (!wanted) false else {
                active = input
                true
            }
        }
        if (!held) input.use { throw IOException("Share source withdrawn") }
        return Closeable {
            val closeHere = synchronized(lock) {
                if (active !== input) false else {
                    active = null
                    true
                }
            }
            if (closeHere) input.close()
        }.use { copy(input) }
    }

    fun withdraw(cancelOnWorker: (() -> Unit) -> Unit, cancelProvider: () -> Unit) {
        val old = synchronized(lock) {
            if (!wanted) return
            wanted = false
            active.also { active = null }
        }
        cancelOnWorker {
            try {
                old?.close()
            } finally {
                cancelProvider()
            }
        }
    }
}

/** Count the actual bytes, including when the sender has no size metadata. */
internal fun copySharedContent(
    input: InputStream,
    output: OutputStream,
    limit: Long,
    isCurrent: () -> Boolean,
    available: () -> Long,
): Long {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var copied = 0L
    while (isCurrent()) {
        val count = input.read(buffer)
        if (!isCurrent()) break
        if (count < 0) return copied
        if (count == 0) throw IOException("Share source made no progress")
        if (count.toLong() > limit - copied) throw SharedContentTooLarge()
        if (count.toLong() > available()) throw SharedContentNoSpace()
        output.write(buffer, 0, count)
        copied += count
    }
    throw IOException("Share source withdrawn")
}

/** The main thread owns one pending import and one loan to the foreground UI.
 * Only the worker reads providers and owns the temporary directories.
 */
internal object AndroidShareInbox {
    // FileTransferLayout.maxNativeBytes; bound the entire batch before Dart starts.
    internal const val MAX_BYTES = 2_000_000_000L
    private const val MAX_TEXT_UNITS = 12_000 // MessageService.sendMessage rechecks encoded size.

    private class Request(
        val owner: String,
        val text: String?,
        val sources: List<Uri>,
        val malformed: Boolean,
    ) {
        val id = UUID.randomUUID().toString()
        val cancellation = CancellationSignal()
        val read = SharedContentRead()
        val wanted get() = read.wanted
        var outcome: Outcome? = null
        fun withdraw() = read.withdraw(workers::cancel, cancellation::cancel)
    }

    private data class Outcome(
        val directory: File? = null,
        val files: List<Map<String, Any>> = emptyList(),
        val error: String? = null,
    )

    private val main = Handler(Looper.getMainLooper())
    private val workers = SharedContentWorkers()
    private var channel: MethodChannel? = null
    private var prepared = false
    private var pending: Request? = null
    private var copying: Request? = null
    private var loan: Request? = null

    fun bind(next: MethodChannel) {
        channel = next
    }

    fun unbind(original: MethodChannel?) {
        if (channel !== original) return
        channel = null
        retirePending()
        val request = loan ?: return
        release(request.id) {}
    }

    private fun signal() {
        channel?.invokeMethod("sharedContentReady", null)
    }

    private fun root(context: Context) = File(context.cacheDir, "incoming-shares")

    @Suppress("DEPRECATION")
    fun receive(context: Context, owner: String, intent: Intent, restored: Boolean) {
        val app = context.applicationContext
        if (!prepared) {
            prepared = true
            workers.local { root(app).deleteRecursively() }
        }
        if (!shouldImportSharedContent(intent.action, restored, intent.fromHistory) ||
            localResetPending(app)) return
        val multiple = intent.action == Intent.ACTION_SEND_MULTIPLE

        val request = try {
            val rawText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
            val text = rawText?.takeIf { it.isNotBlank() }?.also {
                if (it.length > MAX_TEXT_UNITS) throw IllegalArgumentException()
            }?.toString()
            val extras = if (intent.hasExtra(Intent.EXTRA_STREAM)) {
                if (multiple) {
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                        ?: throw IllegalArgumentException()
                } else {
                    listOf(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                        ?: throw IllegalArgumentException())
                }
            } else null
            val sources = sharedContentSources(intent.hasExtra(Intent.EXTRA_TEXT), extras) {
                val clips = intent.clipData
                if (clips == null) emptyList() else
                    List(clips.itemCount) { clips.getItemAt(it).uri }.filterNotNull()
            }
            if ((!multiple && sources.size > 1) || (text == null && sources.isEmpty()) ||
                sources.any { !externalContent(app, it) }) throw IllegalArgumentException()
            Request(owner, text, sources, malformed = false)
        } catch (_: RuntimeException) {
            Request(owner, null, emptyList(), malformed = true)
        }
        retirePending()
        pending = request
        if (request.sources.isNotEmpty()) signal()
        pump(app)
    }

    fun retire(owner: String) {
        if (pending?.owner != owner) return
        retirePending()
        signal()
    }

    fun take(context: Context): Map<String, Any?>? {
        val request = pending ?: return null
        if (loan != null || localResetPending(context)) return null
        val outcome = request.outcome ?: return if (request.sources.isNotEmpty()) {
            mapOf("copying" to request.id)
        } else null
        pending = null
        if (outcome.error != null) return mapOf("id" to request.id, "error" to outcome.error)
        loan = request
        return mapOf("id" to request.id, "text" to request.text, "files" to outcome.files)
    }

    fun cancelCopy(context: Context, id: String): Boolean {
        if (pending?.id != id || localResetPending(context)) return false
        retirePending()
        signal()
        return true
    }

    fun release(id: String, done: (Boolean) -> Unit) {
        val request = loan
        if (request == null || request.id != id) {
            done(false)
            return
        }
        loan = null
        request.withdraw()
        val directory = request.outcome?.directory
        workers.local {
            val removed = directory == null || directory.deleteRecursively()
            main.post {
                done(removed)
                signal()
            }
        }
    }

    /** Revoke the old reader before deleting the cache through its local queue. */
    fun erase(context: Context, done: (Boolean) -> Unit) {
        val app = context.applicationContext
        retirePending()
        loan?.withdraw()
        loan = null
        val retired = copying
        copying = null
        retired?.withdraw()
        workers.erase(root(app), replaceReader = retired != null) { erased ->
            main.post { done(erased) }
        }
    }

    private fun retirePending() {
        val previous = pending ?: return
        pending = null
        previous.withdraw()
        val directory = previous.outcome?.directory
        if (directory != null) workers.local { directory.deleteRecursively() }
    }

    private fun pump(context: Context) {
        val request = pending ?: return
        if (copying != null || request.outcome != null) return
        copying = request
        workers.copy {
            val outcome = stage(context, request)
            main.post {
                if (copying === request) copying = null
                if (pending === request && request.wanted && !localResetPending(context)) {
                    request.outcome = outcome
                    signal()
                } else {
                    if (pending === request) pending = null
                    if (outcome.directory != null) {
                        workers.local { outcome.directory.deleteRecursively() }
                    }
                }
                pump(context)
            }
        }
    }

    private fun stage(context: Context, request: Request): Outcome {
        if (request.malformed) return Outcome(error = "invalid")
        if (request.sources.isEmpty()) return Outcome()
        val parent = root(context)
        val directory = File(parent, request.id)
        var completed = false
        try {
            workers.prepareDirectory(parent, directory) {
                request.wanted && !localResetPending(context)
            }
            val resolver = context.contentResolver
            var remaining = MAX_BYTES
            val files = request.sources.mapIndexed { index, uri ->
                if (!request.wanted || !externalContent(context, uri)) throw IOException()
                val target = File(directory, index.toString())
                val descriptor = resolver.openAssetFileDescriptor(uri, "r", request.cancellation)
                    ?: throw IOException()
                val input = try {
                    descriptor.createInputStream()
                } catch (error: IOException) {
                    runCatching { descriptor.close() }
                    throw error
                }
                val size = request.read.use(input) { source ->
                    target.outputStream().use { output ->
                        copySharedContent(source, output, remaining, { request.wanted }) {
                            val fs = StatFs(parent.absolutePath)
                            fs.availableBytes - storageReserveBytes(fs.totalBytes)
                        }
                    }
                }
                remaining -= size
                if (!request.wanted) throw IOException()
                val name = try {
                    resolver.query(
                        uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
                        request.cancellation,
                    )?.use { if (it.moveToFirst()) it.getString(0) else null }
                } catch (_: RuntimeException) {
                    null
                }
                mapOf("path" to target.absolutePath, "name" to displayName(name, uri), "size" to size)
            }
            if (!request.wanted || localResetPending(context)) throw IOException()
            completed = true
            return Outcome(directory, files)
        } catch (_: SharedContentTooLarge) {
            return Outcome(error = "limit")
        } catch (_: SharedContentNoSpace) {
            return Outcome(error = "space")
        } catch (_: Exception) {
            return Outcome(error = "invalid")
        } finally {
            if (!completed) directory.deleteRecursively()
        }
    }

    private fun externalContent(context: Context, uri: Uri): Boolean {
        val authority = uri.authority ?: return false
        return uri.scheme == "content" && '@' !in authority &&
            authority != context.packageName && !authority.startsWith(context.packageName + ".") &&
            context.packageManager.resolveContentProvider(authority, 0)?.packageName != context.packageName
    }

    private fun displayName(name: String?, uri: Uri): String =
        (name ?: uri.lastPathSegment.orEmpty())
            .substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
            .trim().takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "file"
}

// The same Syncthing minDiskFree reserve used for ordinary file admissions.
internal fun storageReserveBytes(total: Long): Long = total / 100

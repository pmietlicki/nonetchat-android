package fr.pmietlicki.nonetchat

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** One download and its local file loan, scoped to the original Flutter engine. */
class TranslationDownloadPlugin : FlutterPlugin {
    private lateinit var channel: MethodChannel
    private lateinit var context: Context
    private val main = Handler(Looper.getMainLooper())
    private var active: Download? = null
    private var retired = false

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "com.nonetchat/translation_download")
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "start" -> start(call, result)
                "close" -> close(call.argument<Number>("ticket")?.toLong(), result)
                else -> result.notImplemented()
            }
        }
    }

    private fun start(call: MethodCall, result: MethodChannel.Result) {
        val ticket = call.argument<Number>("ticket")?.toLong() ?: 0
        val name = call.argument<String>("name") ?: ""
        val expected = call.argument<Number>("bytes")?.toLong() ?: 0
        val allowMetered = call.argument<Boolean>("allowMetered") == true
        if (retired || active != null || ticket < 1 || !PACK_NAME.matches(name) ||
            expected !in 1..MAX_BYTES) {
            result.error("UNAVAILABLE", null, null)
            return
        }
        val manager = context.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            result.error("UNAVAILABLE", null, null)
            return
        }
        val original = manager.activeNetwork
        val capabilities = original?.let(manager::getNetworkCapabilities)
        if (original == null || capabilities == null ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            (!allowMetered && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))) {
            result.error(if (allowMetered) "UNAVAILABLE" else "WIFI", null, null)
            return
        }
        val download = Download(ticket, name, expected, original, result)
        active = download
        try {
            Thread({ download.run() }, "nonetchat-translation-data").start()
        } catch (_: Exception) {
            active = null
            result.error("UNAVAILABLE", null, null)
        }
    }

    private fun close(ticket: Long?, result: MethodChannel.Result) {
        val original = active
        if (original == null || original.ticket != ticket) {
            result.success(null)
            return
        }
        original.closing.add(result)
        original.cancelled = true
        original.releaseIfFinished()
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        retired = true
        channel.setMethodCallHandler(null)
        active?.let {
            it.cancelled = true
            it.releaseIfFinished()
        }
    }

    private inner class Download(
        val ticket: Long,
        private val name: String,
        private val expected: Long,
        private val network: Network,
        private val result: MethodChannel.Result,
    ) {
        @Volatile var cancelled = false
        val closing = mutableListOf<MethodChannel.Result>()
        private var finished = false
        private var staged: File? = null

        fun run() {
            var complete = false
            try {
                checkCurrent()
                val directory = File(context.cacheDir, CACHE_DIRECTORY)
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException()
                val file = File.createTempFile(".download-", ".part", directory)
                staged = file
                val connection = network.openConnection(URL("https://nonetchat.com/languages/$name"))
                    as HttpsURLConnection
                try {
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.connectTimeout = 15_000
                    connection.readTimeout = 30_000
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    connection.setRequestProperty("Accept-Language", "*")
                    connection.setRequestProperty("User-Agent", "NoNetChat")
                    connection.setRequestProperty("Cookie", "")
                    checkCurrent()
                    if (connection.responseCode != HttpsURLConnection.HTTP_OK) throw IOException()
                    val encoding = connection.contentEncoding
                    val length = connection.contentLengthLong
                    if ((encoding != null && !encoding.equals("identity", ignoreCase = true)) ||
                        (length >= 0 && length != expected)) {
                        throw IOException()
                    }
                    connection.inputStream.use { input ->
                        FileOutputStream(file).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var remaining = expected
                            while (true) {
                                checkCurrent()
                                val count = input.read(buffer)
                                checkCurrent()
                                if (count < 0) break
                                remaining -= count
                                if (remaining < 0) throw IOException()
                                output.write(buffer, 0, count)
                            }
                            if (remaining != 0L) throw IOException()
                        }
                    }
                    complete = true
                } finally {
                    connection.disconnect()
                }
            } catch (_: Exception) {
                complete = false
            } finally {
                val succeeded = complete
                main.post { receiveResult(succeeded) }
            }
        }

        private fun checkCurrent() {
            if (cancelled) throw IOException()
        }

        private fun receiveResult(succeeded: Boolean) {
            finished = true
            if (succeeded && !cancelled && !retired) {
                result.success(staged?.absolutePath)
                return
            }
            if (!retired) result.error(if (cancelled) "CLOSED" else "UNAVAILABLE", null, null)
            releaseIfFinished()
        }

        fun releaseIfFinished() {
            if (!finished || active !== this) return
            val file = staged
            val released = file == null || file.delete() || !file.exists()
            if (released) {
                staged = null
                active = null
            }
            for (result in closing) {
                if (released) result.success(null) else result.error("CLEANUP", null, null)
            }
            closing.clear()
        }
    }

    companion object {
        private const val CACHE_DIRECTORY = "translation-models"
        private const val MAX_BYTES = 64L * 1024 * 1024
        private val PACK_NAME = Regex("[0-9a-f]{64}\\.nctlang")
    }
}

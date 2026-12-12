package fr.pmietlicki.nonetchat

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.system.Os
import android.system.OsConstants
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ExecutorService

/** Extension of native_utils, not a new plugin or MethodChannel owner.
 * Only this process's installed APK may be selected; Dart supplies no path.
 * Android ApplicationInfo.sourceDir/splitSourceDirs and SigningInfo are the
 * source. Hashing and HTTP reads use one original FileInputStream descriptor.
 */
internal class AndroidInstalledPackageRead(
    private val context: Context,
    executor: ExecutorService,
    handler: Handler,
) {
    private val reads = InstalledPackageReads(
        describe = { describe() },
        acquire = { descriptor -> AndroidFile(FileInputStream(descriptor.path)) },
        execute = { action -> executor.execute(action) },
        deliver = { action -> handler.post(action) },
    )

    @Suppress("DEPRECATION")
    private fun describe(): InstalledPackageDescriptor? {
        if (!DiscoverySettings(context).eligible) return null
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                    else PackageManager.GET_SIGNATURES
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else context.packageManager.getPackageInfo(context.packageName, flags)
        val application = info.applicationInfo ?: return null
        if (info.packageName != context.packageName || application.uid != context.applicationInfo.uid ||
            !application.splitSourceDirs.isNullOrEmpty()) return null
        val path = application.sourceDir ?: return null
        if (path != context.applicationInfo.sourceDir) return null
        val version = info.versionName ?: return null
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        if (signers == null || signers.size != 1 || version.isBlank() || code < 0) return null
        val certificate = MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val file = Os.lstat(path)
        if (!OsConstants.S_ISREG(file.st_mode) || file.st_size <= 0) return null
        return InstalledPackageDescriptor(path, version, code, certificate, file.st_dev, file.st_ino, file.st_size)
    }

    private class AndroidFile(private val input: FileInputStream) : InstalledPackageFile {
        override fun identity(): InstalledPackageIdentity {
            val file = Os.fstat(input.fd)
            if (!OsConstants.S_ISREG(file.st_mode)) throw IOException("Installed application unavailable")
            return InstalledPackageIdentity(file.st_dev, file.st_ino, file.st_size)
        }
        override fun read(offset: Long, target: ByteArray): Int {
            val buffer = ByteBuffer.wrap(target)
            var position = offset
            while (buffer.hasRemaining()) {
                val count = input.channel.read(buffer, position)
                if (count <= 0) break // no spin or guessed retry on a failed file
                position += count
            }
            return buffer.position()
        }
        override fun close() = input.close()
    }

    private fun arguments(call: MethodCall, keys: Set<String>): Map<*, *> {
        val values = call.arguments as? Map<*, *> ?: throw IllegalArgumentException()
        require(values.keys == keys)
        return values
    }

    private fun integer(value: Any?): Long = when (value) {
        is Long -> value
        is Int -> value.toLong()
        else -> throw IllegalArgumentException()
    }

    fun handle(call: MethodCall, result: MethodChannel.Result): Boolean {
        if (call.method !in setOf("appPackageOpen", "appPackageRead", "appPackageClose")) return false
        try {
            val values = arguments(call, if (call.method == "appPackageRead")
                setOf("token", "offset", "length") else setOf("token"))
            val token = values["token"] as? String ?: throw IllegalArgumentException()
            when (call.method) {
                "appPackageOpen" -> reads.open(token) { value, error ->
                    if (error != null) unavailable(result)
                    else result.success(value?.let {
                        mapOf("versionName" to it.versionName, "versionCode" to it.versionCode,
                            "length" to it.length, "sha256" to it.sha256,
                            "certificateSha256" to it.certificateSha256)
                    })
                }
                "appPackageRead" -> {
                    val offset = integer(values["offset"])
                    val length = integer(values["length"])
                    require(length in 1..InstalledPackageReads.READ_BYTES.toLong())
                    reads.read(token, offset, length.toInt()) { value, error ->
                        if (error != null) unavailable(result) else result.success(value)
                    }
                }
                "appPackageClose" -> reads.close(token) { error ->
                    if (error != null) unavailable(result) else result.success(null)
                }
            }
        } catch (_: Exception) { unavailable(result) }
        return true
    }

    private fun unavailable(result: MethodChannel.Result) {
        result.error("UNAVAILABLE", "Installed application unavailable", null)
    }

    fun stopForPolicy() = reads.stopForPolicy()
    fun dispose() = reads.dispose()
}

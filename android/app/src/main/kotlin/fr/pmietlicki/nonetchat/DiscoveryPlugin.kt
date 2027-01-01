package fr.pmietlicki.nonetchat

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.PluginRegistry
import androidx.core.content.ContextCompat

/** Platform controls have one owner, with an activity only for user actions. */
class DiscoveryPlugin(private val onEligibilityRevoked: () -> Unit = {}) : FlutterPlugin, ActivityAware, PluginRegistry.ActivityResultListener {
    private lateinit var context: android.content.Context
    private lateinit var channel: MethodChannel
    private var utilityChannel: MethodChannel? = null
    private var notificationChannel: MethodChannel? = null
    private var contrastChannel: EventChannel? = null
    private var systemContrast: SystemContrast? = null
    private var storageExecutor: java.util.concurrent.ExecutorService? = null
    private var installedPackage: AndroidInstalledPackageRead? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var activity: Activity? = null
    private var activityBinding: ActivityPluginBinding? = null
    private var bluetoothResult: MethodChannel.Result? = null
    private var contactCardResult: MethodChannel.Result? = null
    private class Export(val source: java.io.File, val result: MethodChannel.Result) {
        @Volatile var cancelled = false
    }
    private var export: Export? = null

    private fun exportSource(path: java.io.File): java.io.File = OwnedAttachmentFiles.resolve(
        listOf(
            java.io.File(context.getDir("flutter", android.content.Context.MODE_PRIVATE), "NoNetChatFiles"),
            java.io.File(context.cacheDir, "NoNetChatAudio"),
        ), path,
    )

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        notificationChannel = MethodChannel(binding.binaryMessenger,
            "fr.pmietlicki.nonetchat/notification_actions").also { notifications ->
            PhoneNotifications.bind(notifications)
            notifications.setMethodCallHandler { call, result ->
                PhoneNotifications.enqueue {
                    try {
                        val presenter = PhoneNotifications(context)
                        val value: Any? = when (call.method) {
                            "configure" -> {
                                presenter.configure(call.argument<String>("owner") ?: "")
                                null
                            }
                            "purge" -> {
                                presenter.purge(call.argument<String>("scope"), call.argument<String>("target"),
                                    call.argument<String>("reference"))
                                null
                            }
                            "post" -> presenter.post(call.arguments as Map<*, *>)
                            "dismissReadPreviews" -> {
                                presenter.dismissReadPreviews(
                                    call.argument<String>("owner") ?: "",
                                    call.argument<String>("scope") ?: "",
                                    call.argument<String>("target") ?: "",
                                    call.argument<List<String>>("references") ?: emptyList(),
                                )
                                null
                            }
                            "retireEnrichedPreviews" -> presenter.retireEnrichedPreviews(
                                call.argument<String>("owner") ?: "",
                                call.argument<String>("sosTitle") ?: "",
                                call.argument<String>("sosBody") ?: "",
                            )
                            "pending" -> presenter.pending(call.argument<Number>("now")?.toLong() ?: -1L)
                            "complete" -> {
                                presenter.complete(call.argument<String>("token") ?: "",
                                    call.argument<String>("feedback") ?: "")
                                null
                            }
                            "deferred" -> {
                                presenter.deferred(call.argument<String>("token") ?: "",
                                    call.argument<String>("feedback") ?: "")
                                null
                            }
                            else -> {
                                mainHandler.post { result.notImplemented() }
                                return@enqueue
                            }
                        }
                        mainHandler.post { result.success(value) }
                    } catch (error: Exception) {
                        val origin = error.stackTrace.firstOrNull { it.className.startsWith("fr.pmietlicki.nonetchat.") }
                        android.util.Log.w("NoNetNotifications", "${call.method}: ${error.javaClass.simpleName} at $origin")
                        mainHandler.post { result.error("UNAVAILABLE", "Notification action unavailable", null) }
                    }
                }
            }
        }
        systemContrast = SystemContrast(context)
        contrastChannel = EventChannel(binding.binaryMessenger, "com.nonetchat/contrast").apply {
            setStreamHandler(systemContrast)
        }
        storageExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        installedPackage = AndroidInstalledPackageRead(context, storageExecutor!!, mainHandler)
        channel = MethodChannel(binding.binaryMessenger, "fr.pmietlicki.nonetchat/discovery")
        DiscoveryRuntime.bind(channel)
        channel.setMethodCallHandler { call, result ->
            val settings = DiscoverySettings(context)
            try {
                when (call.method) {
                    "attention" -> result.success(playAttention(context, activity,
                        call.argument<String>("kind") ?: "", call.argument<String>("channelId") ?: "",
                        call.argument<LongArray>("pattern") ?: longArrayOf()))
                    "state" -> result.success(settings.snapshot())
                    "lockWindowIdentity" -> result.success(
                        (activity as? MainActivity)?.takeUnless {
                            it.isFinishing || it.isDestroyed
                        }?.lockWindowIdentity,
                    )
                    "protectTaskPreview" -> result.success(
                        (activity as? MainActivity)?.takeIf {
                            !it.isFinishing && !it.isDestroyed &&
                                it.lockWindowIdentity == call.argument<String>("window")
                        }?.protectTaskPreview(
                            call.argument<Boolean>("enabled") ?: error("Missing window mode"),
                        ) == true,
                    )
                    "blocksLocalScreenshots" -> result.success(
                        android.os.Build.VERSION.SDK_INT < 33,
                    )
                    "googlePlayServices" -> result.success(
                        com.google.android.gms.common.GoogleApiAvailability.getInstance()
                            .isGooglePlayServicesAvailable(context) == com.google.android.gms.common.ConnectionResult.SUCCESS)
                    "ready" -> { DiscoveryRuntime.markReady(call.argument<Boolean>("success") == true); result.success(null) }
                    "eligibility" -> {
                        val eligible = call.argument<Boolean>("eligible") == true
                        settings.setEligibility(eligible)
                        if (!eligible) installedPackage?.stopForPolicy()
                        if (!eligible) onEligibilityRevoked()
                        if (!eligible) context.stopService(Intent(context, DiscoveryService::class.java))
                        result.success(null)
                    }
                    "configure" -> {
                        settings.configure(call.arguments as? Map<*, *> ?: emptyMap<String, Any>())
                        val armed = settings.armScan()
                        if (settings.enabled && DiscoveryRuntime.owners.ui) {
                            ContextCompat.startForegroundService(context, Intent(context, DiscoveryService::class.java))
                        }
                        result.success(armed)
                    }
                    "backgroundAllowed" -> {
                        val enabled = call.argument<Boolean>("enabled") == true
                        settings.setAllowed(enabled)
                        if (!enabled) {
                            context.stopService(Intent(context, DiscoveryService::class.java))
                        } else if (settings.eligible && DiscoveryRuntime.owners.ui) {
                            settings.armScan()
                            ContextCompat.startForegroundService(context, Intent(context, DiscoveryService::class.java))
                        }
                        result.success(settings.snapshot())
                    }
                    "relayMode" -> {
                        val enable = call.argument<Boolean>("enabled") == true
                        if (enable) {
                            check(activity != null) { "Visible activity required" }
                            if (call.argument<Number>("stopRevision")?.toLong() != settings.relayStopRevision) {
                                result.error("CANCELLED", "Relay activation superseded by a stop", null)
                                return@setMethodCallHandler
                            }
                            check(settings.eligible && settings.hasBluetoothPermission()) { "Relay unavailable" }
                            settings.setAllowed(true) // This explicit gesture renews background permission only.
                        }
                        settings.setRelayEnabled(enable)
                        try {
                            if (settings.enabled) ContextCompat.startForegroundService(context, Intent(context, DiscoveryService::class.java))
                        } catch (error: Exception) {
                            settings.setRelayEnabled(false)
                            throw error
                        }
                        DiscoveryRuntime.relayChanged()
                        result.success(settings.snapshot())
                    }
                    "batterySettings" -> {
                        val host = activity ?: throw IllegalStateException("Visible activity required")
                        host.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        result.success(null)
                    }
                    "claimNotification" -> result.success(settings.claimNotification(
                        call.argument<String>("id") ?: "", call.argument<Int>("minutes") ?: 5))
                    "forgetNotification" -> { settings.forgetNotification(call.argument<String>("id") ?: ""); result.success(null) }
                    "arrivalSchedule" -> result.success(ArrivalAlarms(context).schedule(
                        call.argument<String>("key") ?: "",
                        call.argument<Int>("revision") ?: -1,
                        call.argument<Number>("remainingMs")?.toLong() ?: -1L,
                        call.argument<String>("title") ?: "",
                        call.argument<String>("body") ?: "",
                        call.argument<String>("channelName") ?: "",
                        call.argument<String>("channelDescription") ?: "",
                        call.argument<Map<String, Any?>>("presentation")?.let { org.json.JSONObject(it) }))
                    "journeyReconcile" -> {
                        ArrivalAlarms(context).reconcileJourneys(call.argument<String>("owner") ?: "",
                            call.argument<String>("keep"))
                        result.success(null)
                    }
                    "arrivalRemaining" -> result.success(ArrivalAlarms(context).remaining(
                        call.argument<String>("key") ?: "", call.argument<Int>("revision") ?: -1))
                    "arrivalCancel" -> { ArrivalAlarms(context).cancel(call.argument<String>("key") ?: ""); result.success(null) }
                    "resetLocalData" -> {
                        settings.setEligibility(false)
                        onEligibilityRevoked()
                        context.stopService(Intent(context, DiscoveryService::class.java))
                        // Up to 1,000 durable watches: binder/disk cancellation
                        // must not block the Flutter activity's main thread.
                        AndroidShareInbox.erase(context) { erased ->
                            if (!erased) {
                                result.error("UNAVAILABLE", "Local reset unavailable", null)
                                return@erase
                            }
                            ArrivalAlarms.enqueue {
                                try {
                                    ArrivalAlarms(context).clearAll()
                                    PhoneNotifications.enqueue {
                                        try {
                                            PhoneNotifications(context).reset()
                                            settings.clearLocalState()
                                            // ImagePickerCache in image_picker_android 0.8.13+25.
                                            val pickerCache = context.getSharedPreferences(
                                                "flutter_image_picker_shared_preference", android.content.Context.MODE_PRIVATE)
                                            check(pickerCache.edit().clear().commit() && pickerCache.all.isEmpty())
                                            result.success(null)
                                        } catch (_: Exception) {
                                            result.error("UNAVAILABLE", "Local reset unavailable", null)
                                        }
                                    }
                                } catch (_: Exception) {
                                    result.error("UNAVAILABLE", "Local reset unavailable", null)
                                }
                            }
                        }
                    }
                    "confirmLocalSecretErasure" -> {
                        check(localResetPending(context))
                        // The app uses the default FlutterSecureStorage options.
                        // Its delete uses apply(); commit the same removal before
                        // we allow Flutter to clear the durable reset marker.
                        val config = com.it_nomads.fluttersecurestorage.FlutterSecureStorageConfig(emptyMap())
                        val store = context.getSharedPreferences(
                            config.effectiveDataPrefsName, android.content.Context.MODE_PRIVATE)
                        check(store.edit().clear().commit() && store.all.isEmpty())
                        result.success(null)
                    }
                    "enableBluetooth" -> enableBluetooth(result)
                    "wifiSettings" -> {
                        val host = activity ?: throw IllegalStateException("Activity required")
                        val action = if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
                        host.startActivity(Intent(action))
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            } catch (_: SecurityException) { result.error("PERMISSION", "Radio permission required", null) }
              catch (_: Exception) { result.error("UNAVAILABLE", "Device controls unavailable", null) }
        }
        // Attachments use the application resolver, so the native utility remains
        // available to the same engine while no activity is attached.
        utilityChannel = MethodChannel(binding.binaryMessenger, "com.nonetchat/native_utils")
        AndroidShareInbox.bind(utilityChannel!!)
        utilityChannel!!.setMethodCallHandler { call, result ->
            if (installedPackage?.handle(call, result) == true) return@setMethodCallHandler
            if (call.method == "claimSharedContent") {
                val host = activity
                val visible = host != null && !host.isFinishing && !host.isDestroyed &&
                    host.hasWindowFocus()
                result.success(if (visible) AndroidShareInbox.take(context) else null)
                return@setMethodCallHandler
            }
            if (call.method == "cancelSharedContentCopy") {
                val host = activity
                val id = call.arguments as? String
                val visible = host != null && !host.isFinishing && !host.isDestroyed &&
                    host.hasWindowFocus()
                result.success(visible && id != null && AndroidShareInbox.cancelCopy(context, id))
                return@setMethodCallHandler
            }
            if (call.method == "releaseSharedContent") {
                val id = call.arguments as? String
                if (id == null) {
                    result.success(false)
                } else {
                    AndroidShareInbox.release(id) { result.success(it) }
                }
                return@setMethodCallHandler
            }
            if (call.method == "shareText") {
                val host = activity
                val text = (call.arguments as? Map<*, *>)?.get("text") as? String
                if (host == null || host.isFinishing || host.isDestroyed || !host.hasWindowFocus() ||
                    localResetPending(context) || text.isNullOrBlank()) {
                    result.success(false)
                    return@setMethodCallHandler
                }
                try {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    host.startActivity(Intent.createChooser(share, null))
                    result.success(true)
                } catch (_: android.content.ActivityNotFoundException) {
                    result.success(false)
                } catch (_: SecurityException) {
                    result.success(false)
                }
                return@setMethodCallHandler
            }
            if (call.method == "presentContactCard") {
                val host = activity
                if (host == null || contactCardResult != null || localResetPending(context)) {
                    result.success(false)
                    return@setMethodCallHandler
                }
                contactCardResult = result
                if (!ContactCardEditor.present(host, call.arguments, PRESENT_CONTACT_CARD)) {
                    contactCardResult = null
                    result.success(false)
                }
                return@setMethodCallHandler
            }
            if (call.method == "systemHighContrast") {
                // AOSP Settings.Secure.ACCESSIBILITY_HIGH_TEXT_CONTRAST_ENABLED
                // is a stable system setting, but its constant is @hide.
                // Read only; never change accessibility preferences.
                result.success(SystemContrast.read(context))
                return@setMethodCallHandler
            }
            if (call.method == "confirmDeferredPrekeyWrite") {
                val owner = context
                val executor = storageExecutor
                if (executor == null) {
                    result.error("UNAVAILABLE", "Secure storage unavailable", null)
                    return@setMethodCallHandler
                }
                executor.execute {
                    val committed = confirmSecureStorageWrite(owner)
                    mainHandler.post {
                        if (committed && storageExecutor === executor) {
                            result.success(null)
                        } else {
                            result.error("UNAVAILABLE", "Secure storage unavailable", null)
                        }
                    }
                }
                return@setMethodCallHandler
            }
            if (call.method == "attachmentDigest") {
                val path = call.argument<String>("path")
                val size = call.argument<Number>("size")?.toLong()
                val executor = storageExecutor
                if (path == null || size == null || executor == null) {
                    result.error("INVALID_ARGUMENT", "Digest unavailable", null)
                    return@setMethodCallHandler
                }
                executor.execute {
                    try {
                        val root = java.io.File(context.getDir("flutter", android.content.Context.MODE_PRIVATE), "NoNetChatFiles")
                        val hash = AttachmentDigest.sha256(root, java.io.File(path), size)
                        mainHandler.post { result.success(mapOf("hash" to hash, "size" to size)) }
                    } catch (_: AttachmentLengthException) {
                        mainHandler.post { result.error("SIZE_MISMATCH", "Attachment size changed", null) }
                    } catch (_: Exception) {
                        mainHandler.post { result.error("IO_ERROR", "Attachment verification failed", null) }
                    }
                }
                return@setMethodCallHandler
            }
            if (call.method == "exportAttachment") {
                val host = activity
                val path = call.argument<String>("path")
                val name = call.argument<String>("name")
                if (host == null || path == null || name == null || export != null) {
                    result.error("UNAVAILABLE", "Export unavailable", null)
                    return@setMethodCallHandler
                }
                try {
                    val source = exportSource(java.io.File(path))
                    val pending = Export(source, result)
                    export = pending
                    host.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/octet-stream"
                        putExtra(Intent.EXTRA_TITLE, java.io.File(name.replace('\\', '/')).name)
                    }, EXPORT_ATTACHMENT)
                } catch (_: Exception) {
                    export = null
                    result.error("IO_ERROR", "Export unavailable", null)
                }
                return@setMethodCallHandler
            }
            if (call.method == "storageFreeBytes" || call.method == "storageAllocateBytes") {
                val allocate = call.method == "storageAllocateBytes"
                val requested = if (allocate) call.argument<Number>("bytes")?.toLong() else null
                val executor = storageExecutor
                if (executor == null || (allocate && (requested == null || requested < 0))) {
                    result.error("INVALID_ARGUMENT", "Storage request unavailable", null)
                    return@setMethodCallHandler
                }
                executor.execute {
                    try {
                        val fs = android.os.StatFs(context.filesDir.absolutePath)
                        val reserve = storageReserveBytes(fs.totalBytes)
                        if (Build.VERSION.SDK_INT >= 26) {
                            val manager = context.getSystemService(android.os.storage.StorageManager::class.java)
                            val uuid = manager.getUuidForPath(context.filesDir)
                            val available = manager.getAllocatableBytes(uuid)
                            if (allocate) {
                                val needed = requested!!
                                if (needed > 4_000_000_000L || available < needed + reserve) {
                                    throw java.io.IOException("Insufficient storage")
                                }
                                manager.allocateBytes(uuid, needed + reserve)
                                mainHandler.post { result.success(null) }
                            } else {
                                mainHandler.post { result.success((available - reserve).coerceAtLeast(0)) }
                            }
                        } else if (allocate) {
                            if (requested!! > fs.availableBytes - reserve) throw java.io.IOException("Insufficient storage")
                            mainHandler.post { result.success(null) }
                        } else {
                            mainHandler.post { result.success((fs.availableBytes - reserve).coerceAtLeast(0)) }
                        }
                    } catch (_: Exception) {
                        mainHandler.post { result.error("IO_ERROR", "Storage unavailable", null) }
                    }
                }
                return@setMethodCallHandler
            }
            if (call.method != "getBytesFromContentUri") { result.notImplemented(); return@setMethodCallHandler }
            val uri = call.argument<String>("uri")
            if (uri == null) { result.error("INVALID_ARGUMENT", "URI required", null); return@setMethodCallHandler }
            try {
                context.contentResolver.openInputStream(Uri.parse(uri))?.use { result.success(it.readBytes()) }
                    ?: result.error("FILE_NOT_FOUND", "Attachment unavailable", null)
            } catch (_: Exception) { result.error("IO_ERROR", "Attachment unavailable", null) }
        }
    }
    private fun enableBluetooth(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(context,
                android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            result.error("PERMISSION", "Radio permission required", null)
            return
        }
        if (DiscoverySettings(context).bluetooth() == true) { result.success(true); return }
        if (bluetoothResult != null) { result.success(false); return }
        val host = activity ?: throw IllegalStateException("Activity required")
        bluetoothResult = result
        try { host.startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BLUETOOTH) }
        catch (e: Exception) { bluetoothResult = null; throw e }
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode == PRESENT_CONTACT_CARD) {
            val pending = contactCardResult
            contactCardResult = null
            // Both Cancel and Save close the sheet. Only Contacts owns the save.
            pending?.success(true)
            return true
        }
        if (requestCode == EXPORT_ATTACHMENT) {
            val pending = export ?: return true
            val uri = data?.data
            val executor = storageExecutor
            if (resultCode != Activity.RESULT_OK || uri == null || executor == null) {
                export = null
                pending.result.success(false)
                return true
            }
            executor.execute {
                var success = false
                try {
                    // Recheck after the system picker: the path may have changed.
                    val source = exportSource(pending.source)
                    context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                        source.inputStream().use { input ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                if (pending.cancelled) throw java.io.IOException("Export cancelled")
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                            output.flush()
                        }
                    } ?: throw java.io.IOException("Destination unavailable")
                    success = true
                } catch (_: Exception) {
                    // Only the newly created destination chosen for this export.
                    try { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
                    catch (_: Exception) { }
                }
                mainHandler.post {
                    if (export === pending) {
                        export = null
                        if (success) pending.result.success(true)
                        else pending.result.error("IO_ERROR", "Export unavailable", null)
                    }
                }
            }
            return true
        }
        if (requestCode != ENABLE_BLUETOOTH) return false
        bluetoothResult?.success(DiscoverySettings(context).bluetooth() == true)
        bluetoothResult = null
        DiscoveryRuntime.radiosChanged()
        return true
    }
    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
        activityBinding = binding
        binding.addActivityResultListener(this)
        DiscoveryRuntime.uiAttached()
    }
    private fun detach() {
        activityBinding?.removeActivityResultListener(this)
        activityBinding = null
        activity = null
        bluetoothResult?.success(false)
        bluetoothResult = null
        DiscoveryRuntime.uiDetached()
    }
    private fun retireContactCard() {
        val pending = contactCardResult ?: return
        contactCardResult = null
        try {
            activity?.finishActivity(PRESENT_CONTACT_CARD)
            pending.success(true)
        } catch (_: RuntimeException) {
            pending.success(false)
        }
    }

    override fun onDetachedFromActivity() {
        retireContactCard()
        detach()
    }
    override fun onDetachedFromActivityForConfigChanges() = detach()
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = onAttachedToActivity(binding)
    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        retireContactCard()
        contrastChannel?.setStreamHandler(null)
        contrastChannel = null
        systemContrast?.close()
        systemContrast = null
        export?.let { it.cancelled = true; it.result.success(false) }
        export = null
        bluetoothResult?.success(false)
        bluetoothResult = null
        channel.setMethodCallHandler(null)
        AndroidShareInbox.unbind(utilityChannel)
        utilityChannel?.setMethodCallHandler(null)
        utilityChannel = null
        notificationChannel?.setMethodCallHandler(null)
        notificationChannel = null
        PhoneNotifications.bind(null)
        installedPackage?.dispose()
        installedPackage = null
        storageExecutor?.shutdown()
        storageExecutor = null
    }
    companion object {
        private const val ENABLE_BLUETOOTH = 45822
        private const val EXPORT_ATTACHMENT = 45823
        private const val PRESENT_CONTACT_CARD = 45824
    }
}

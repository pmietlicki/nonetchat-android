package fr.pmietlicki.nonetchat

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.baseflow.permissionhandler.PermissionHandlerPlugin
import com.github.dart_lang.jni.JniPlugin
import com.github.dart_lang.jni_flutter.JniFlutterPlugin
import com.it_nomads.fluttersecurestorage.FlutterSecureStoragePlugin
import com.navideck.universal_ble.UniversalBlePlugin
import com.tekartik.sqflite.SqflitePlugin
import dev.dint.cryptography_flutter.CryptographyFlutterPlugin
import dev.fluttercommunity.android_id.AndroidIdPlugin
import dev.fluttercommunity.plus.device_info.DeviceInfoPlusPlugin
import dev.fluttercommunity.plus.packageinfo.PackageInfoPlugin
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import io.flutter.plugins.sharedpreferences.SharedPreferencesPlugin
import java.util.UUID

/** One process engine and one connected-device service for the BLE graph. */
internal object WearRuntime {
    private const val CHANNEL = "fr.pmietlicki.nonetchat/discovery"
    internal const val REQUEST = "fr.pmietlicki.nonetchat.wear.foreground"
    private lateinit var application: Context
    private var engine: FlutterEngine? = null
    private lateinit var channel: MethodChannel
    private lateinit var input: MethodChannel
    private lateinit var fall: WearFallRuntime
    private var activity: WearActivity? = null
    private var service: WearDiscoveryService? = null
    private var eligible = false
    private var pending: ForegroundRequest? = null
    private var sleepRequested = false

    internal data class Notice(val title: String, val body: String, val stopLabel: String)
    private data class ForegroundRequest(
        val token: String,
        val activity: WearActivity,
        val copy: Notice,
        val reply: MethodChannel.Result,
    )

    fun engine(context: Context): FlutterEngine {
        engine?.let { return it }
        application = context.applicationContext
        val loader = FlutterInjector.instance().flutterLoader()
        loader.startInitialization(application)
        loader.ensureInitializationComplete(application, null)
        val created = FlutterEngine(application, null, false)
        engine = created
        created.plugins.apply {
            add(AndroidIdPlugin())
            add(CryptographyFlutterPlugin())
            add(DeviceInfoPlusPlugin())
            add(FlutterSecureStoragePlugin())
            add(JniPlugin())
            add(JniFlutterPlugin())
            add(PackageInfoPlugin())
            add(PermissionHandlerPlugin())
            add(SharedPreferencesPlugin())
            add(SqflitePlugin())
            add(UniversalBlePlugin())
        }
        val messenger = created.dartExecutor.binaryMessenger
        val storageOwner = application
        MethodChannel(
            messenger,
            "com.nonetchat/native_utils",
            StandardMethodCodec.INSTANCE,
            messenger.makeBackgroundTaskQueue(),
        ).setMethodCallHandler { call, result ->
            if (call.method != "confirmDeferredPrekeyWrite") {
                result.notImplemented()
            } else if (engine === created && confirmSecureStorageWrite(storageOwner) && engine === created) {
                result.success(null)
            } else {
                result.error("UNAVAILABLE", "Secure storage unavailable", null)
            }
        }
        channel = MethodChannel(messenger, CHANNEL)
        input = MethodChannel(created.dartExecutor.binaryMessenger, "fr.pmietlicki.nonetchat/wear_input")
        val protection = MethodChannel(created.dartExecutor.binaryMessenger, "fr.pmietlicki.nonetchat/wear_protection")
        fall = WearFallRuntime(application, protection, { activity?.takeIf { eligible } }) { original ->
            val originalService = service
            val retainsOriginal = {
                eligible && !localResetPending(application) &&
                    (activity === original || originalService != null && service === originalService)
            }
            retainsOriginal
        }
        protection.setMethodCallHandler(fall::handle)
        fall.recoverInterruption()
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "state" -> result.success(state())
                "enableBluetooth" -> {
                    val original = activity
                    if (!eligible || original == null || !canConnectBluetooth()) result.success(false)
                    else original.enableBluetooth(result)
                }
                "ready" -> {
                    if (call.argument<Boolean>("success") != true) {
                        eligible = false
                        stopForeground()
                    }
                    result.success(null)
                }
                "eligibility" -> {
                    eligible = call.argument<Boolean>("eligible") == true
                    if (!eligible) stopForeground()
                    result.success(null)
                }
                "startWearForeground" -> {
                    val title = call.argument<String>("title")
                    val body = call.argument<String>("body")
                    val stopLabel = call.argument<String>("stopLabel")
                    if (title == null || body == null || stopLabel == null) {
                        result.success(false)
                    } else {
                        startForeground(Notice(title, body, stopLabel), result)
                    }
                }
                "arrivalSchedule", "arrivalRemaining", "arrivalCancel", "journeyReconcile" ->
                    arrivalCall(call, result)
                "resetLocalData" -> {
                    eligible = false
                    stopForeground()
                    if (fall.eraseStatus()) arrivalCall(call, result)
                    else result.error("UNAVAILABLE", "Protection reset unavailable", null)
                }
                else -> result.notImplemented()
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                channel.invokeMethod("radiosChanged", null)
            }
        }
        ContextCompat.registerReceiver(
            application,
            receiver,
            IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(Intent.ACTION_BATTERY_CHANGED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        ArrivalAlarms.enqueue {
            try { ArrivalAlarms(application).restore() } catch (_: Exception) {
                // A later admission can still schedule the original durable watch.
            }
        }
        created.dartExecutor.executeDartEntrypoint(
            DartExecutor.DartEntrypoint(loader.findAppBundlePath(), "main")
        )
        return created
    }

    private fun arrivalCall(call: MethodCall, reply: MethodChannel.Result) {
        ArrivalAlarms.enqueue {
            try {
                val alarms = ArrivalAlarms(application)
                val key = call.argument<String>("key") ?: ""
                val revision = call.argument<Int>("revision") ?: -1
                val owner = call.argument<String>("owner")
                when (call.method) {
                    "arrivalSchedule" -> {
                        check(!localResetPending(application))
                        reply.success(alarms.schedule(
                            key, revision, call.argument<Number>("remainingMs")?.toLong() ?: -1L,
                            call.argument<String>("title") ?: "",
                            call.argument<String>("body") ?: "",
                            call.argument<String>("channelName") ?: "",
                            call.argument<String>("channelDescription") ?: "",
                            journeyOwner = if (call.argument<Boolean>("journey") == true) requireNotNull(owner) else null,
                        ))
                    }
                    "arrivalRemaining" -> reply.success(alarms.remaining(key, revision))
                    "arrivalCancel" -> { alarms.cancel(key); reply.success(null) }
                    "journeyReconcile" -> {
                        alarms.reconcileJourneys(requireNotNull(owner), call.argument<String>("keep"))
                        reply.success(null)
                    }
                    "resetLocalData" -> { alarms.clearAll(); reply.success(null) }
                    else -> reply.notImplemented()
                }
            } catch (_: Exception) {
                reply.error("UNAVAILABLE", "Arrival alarms unavailable", null)
            }
        }
    }

    fun attach(original: WearActivity) {
        activity = original
        fall.ownerChanged()
        sleepRequested = false
        channel.invokeMethod("uiAttached", null)
    }

    fun refresh(original: WearActivity) {
        if (activity !== original) return
        fall.ownerChanged()
        channel.invokeMethod("radiosChanged", null)
    }

    fun fallWindowDestroyed(original: WearActivity) {
        if (activity === original) detach(original)
    }

    fun fallAction(id: String, action: String) {
        if (::fall.isInitialized) fall.action(id, action)
    }

    fun rotary(original: WearActivity, scroll: Float) {
        if (activity === original) input.invokeMethod("rotary", scroll.toDouble())
    }

    fun detach(original: WearActivity) {
        if (activity !== original) return
        activity = null
        fall.ownerChanged()
        channel.invokeMethod("uiDetached", null)
        sleepIfUnused()
    }

    private fun state(): Map<String, Any?> {
        val battery = application.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val bluetooth = if (canConnectBluetooth()) {
            application.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
        } else null
        return mapOf(
            "uiAttached" to (activity != null),
            "bluetooth" to bluetooth,
            "batteryPercent" to if (level in 0..scale && scale > 0) 100 * level / scale else null,
            "charging" to when (status) {
                BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> true
                BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
                else -> null
            },
            "backgroundAllowed" to (service != null),
        )
    }

    private fun canConnectBluetooth() =
        ContextCompat.checkSelfPermission(application, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun startForeground(copy: Notice, reply: MethodChannel.Result) {
        val original = activity
        if (!eligible || original == null || !original.hasWindowFocus() || !canConnectBluetooth()) {
            reply.success(false)
            return
        }
        if (service != null || pending != null) {
            reply.success(service != null)
            return
        }
        val request = ForegroundRequest(UUID.randomUUID().toString(), original, copy, reply)
        pending = request
        try {
            ContextCompat.startForegroundService(
                application, Intent(application, WearDiscoveryService::class.java).putExtra(REQUEST, request.token)
            )
        } catch (_: IllegalStateException) {
            finish(request.token, null)
        } catch (_: SecurityException) {
            finish(request.token, null)
        }
    }

    fun check(token: String?): Notice? {
        val request = pending ?: return null
        if (token != request.token || request.activity !== activity ||
            request.activity.isFinishing || !eligible || !canConnectBluetooth()) return null
        return request.copy
    }

    fun finish(token: String?, original: WearDiscoveryService?) {
        val request = pending ?: return
        if (token != request.token) return
        pending = null
        service = original
        request.reply.success(original != null)
    }

    fun released(original: WearDiscoveryService) {
        if (service === original) service = null
        fall.ownerChanged()
        sleepIfUnused()
    }

    private fun stopForeground() {
        fall.ownerChanged()
        finish(pending?.token, null)
        application.stopService(Intent(application, WearDiscoveryService::class.java))
        sleepIfUnused()
    }

    private fun sleepIfUnused() {
        if (activity == null && service == null && pending == null && !sleepRequested && ::channel.isInitialized) {
            sleepRequested = true
            channel.invokeMethod("sleepRuntime", null)
        }
    }
}

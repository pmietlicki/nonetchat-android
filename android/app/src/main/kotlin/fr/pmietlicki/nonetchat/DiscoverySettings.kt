package fr.pmietlicki.nonetchat

import android.annotation.SuppressLint
import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.BatteryManager
import android.os.ParcelUuid
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.it_nomads.fluttersecurestorage.FlutterSecureStorageConfig
import org.json.JSONObject
import java.security.MessageDigest
import java.io.File
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

internal fun localPathAbsent(path: File): Boolean = try {
    Os.lstat(path.path)
    false
} catch (error: ErrnoException) {
    if (error.errno != OsConstants.ENOENT) throw error
    true
}

internal fun localResetPending(context: Context): Boolean = try {
    // path_provider_android 2.3.1 resolves support through Context.filesDir.
    !localPathAbsent(File(context.filesDir, ".NoNetChatResetPending"))
} catch (_: Exception) {
    true
}

internal fun confirmSecureStorageWrite(context: Context): Boolean = try {
    // Match flutter_secure_storage 10.3.4's default data preferences.
    // commit waits for the plugin's apply before Dart reads the key back.
    val config = FlutterSecureStorageConfig(emptyMap())
    val store = context.getSharedPreferences(config.effectiveDataPrefsName, Context.MODE_PRIVATE)
    !localResetPending(context) && store.edit().commit() && !localResetPending(context)
} catch (_: Exception) {
    false
}

internal fun profileMigrationBlocksCommunication(context: Context): Boolean = try {
    !localPathAbsent(File(context.filesDir, ".NoNetChatProfileMoved")) ||
        !localPathAbsent(File(context.filesDir, ".NoNetChatProfileReceiving"))
} catch (_: Exception) {
    true
}

internal class DiscoverySettings(private val context: Context) {
    private val prefs = context.getSharedPreferences("nonet_discovery", Context.MODE_PRIVATE)
    val eligible get() = prefs.getBoolean("eligible", false) &&
        !localResetPending(context) && !profileMigrationBlocksCommunication(context)
    val enabled get() = eligible && prefs.getBoolean("enabled", false)
    val allowed get() = !prefs.getBoolean("optedOut", false)
    val relayEnabled get() = prefs.getBoolean("relayEnabled", false)
    val relayStopRevision get() = prefs.getLong("relayStopRevision", 0L)
    fun setRelayEnabled(value: Boolean) {
        val editor = prefs.edit().putBoolean("relayEnabled", value)
        if (!value) editor.putLong("relayStopRevision", relayStopRevision + 1)
        check(editor.commit()) { "Could not save relay mode" }
    }
    fun externallyPowered(): Boolean? = context.registerReceiver(null,
        IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let {
            it.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1).takeIf { plugged -> plugged >= 0 }?.let { plugged -> plugged != 0 }
        }
    private val boot get() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
    fun text(key: String, fallback: String) = prefs.getString(key, fallback) ?: fallback
    fun recordUserLaunch() {
        if (userStopped()) setRelayEnabled(false) // Opening the UI never revives a manually stopped relay.
        val timestamp = if (Build.VERSION.SDK_INT >= 30) try {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()?.timestamp ?: 0L
        } catch (_: SecurityException) { 0L } else 0L
        prefs.edit().putLong("acknowledgedExit", timestamp).apply()
    }
    fun configure(values: Map<*, *>) {
        val editor = prefs.edit()
        for (key in listOf("serviceTitle", "serviceBody", "stopLabel", "relayBody", "relayStopLabel")) {
            (values[key] as? String)?.takeIf { it.length <= 500 }?.let { editor.putString(key, it) }
        }
        editor.putBoolean("enabled", allowed && values["enabled"] == true).apply()
    }
    fun setAllowed(value: Boolean) {
        prefs.edit().putBoolean("optedOut", !value).putBoolean("enabled", value).apply()
        if (!value) { setRelayEnabled(false); stopScan() }
    }
    fun setEligibility(value: Boolean) {
        check(prefs.edit().putBoolean("eligible", value).commit()) { "Could not save eligibility" }
        if (!value) { setRelayEnabled(false); stopScan() }
    }
    fun clearLocalState() {
        setEligibility(false)
        val stopped = relayStopRevision
        check(prefs.edit().clear().putBoolean("eligible", false).putLong("relayStopRevision", stopped).commit()) {
            "Could not clear discovery state"
        }
    }
    fun userStopped(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return try {
            val exit = manager.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
            exit?.reason == ApplicationExitInfo.REASON_USER_REQUESTED &&
                exit.timestamp != prefs.getLong("acknowledgedExit", 0)
        } catch (_: SecurityException) { true } // Fail closed if the reason is inaccessible.
    }
    fun hasBluetoothPermission(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE).all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    } else ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    @SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is checked below before adapter access.
    fun bluetooth(): Boolean? = try {
        if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(context,
                Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) null
        else (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled
    } catch (_: SecurityException) { null }
    fun wifi(): Boolean = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).isWifiEnabled
    fun canWake() = enabled && !userStopped() && ((hasBluetoothPermission() && bluetooth() == true) || wifi())
    fun snapshot(): Map<String, Any?> {
        // Reading the sticky battery state neither starts a receiver/service
        // nor asks for permissions or activates a radio.
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return mapOf("uiAttached" to DiscoveryRuntime.owners.ui,
        "bluetooth" to bluetooth(), "wifi" to wifi(), "backgroundAllowed" to allowed,
        "wakeSupported" to (Build.VERSION.SDK_INT >= 31), "enabled" to enabled,
        "relayEnabled" to relayEnabled, "relayActive" to DiscoveryRuntime.relayActive,
        "relayStopRevision" to relayStopRevision,
        "externallyPowered" to externallyPowered(),
        "batteryOptimized" to !(context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .isIgnoringBatteryOptimizations(context.packageName),
        "batteryPercent" to if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null,
        "charging" to if (status < 0) null else (status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL))
    }

    private fun pendingScan(): PendingIntent {
        val intent = Intent(context, DiscoveryReceiver::class.java).setAction(DiscoveryReceiver.SCAN)
        // Bluetooth must fill scan result extras; this explicit, unexported target
        // is intentionally mutable. Never use FLAG_CANCEL_CURRENT with stopScan.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, 45821, intent, flags)
    }
    @SuppressLint("MissingPermission") // API and runtime scan/connect permissions are checked below.
    fun armScan(): Boolean {
        // API 29/30 require background location for autonomous discovery. Do not
        // add it: those versions retain only live-engine BLE and LAN fallback.
        if (Build.VERSION.SDK_INT < 31 || !enabled || userStopped() ||
            !hasBluetoothPermission() || bluetooth() != true) return false
        if (DiscoveryRuntime.scanArmed) return true
        return try {
            val scanner = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner ?: return false
            val code = scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(
                ParcelUuid.fromString(SERVICE_UUID)).build()), ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).setReportDelay(10_000L).build(), pendingScan())
            val armed = code == 0 || code == 1 // Existing registration survives a process restart.
            DiscoveryRuntime.scanArmed = armed
            armed
        } catch (_: SecurityException) { false } catch (_: IllegalStateException) { false }
    }
    @SuppressLint("MissingPermission") // Guarded by hasBluetoothPermission().
    fun stopScan() {
        DiscoveryRuntime.scanArmed = false
        if (Build.VERSION.SDK_INT >= 26 && hasBluetoothPermission()) {
            try { (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
                .adapter?.bluetoothLeScanner?.stopScan(pendingScan()) } catch (_: Exception) { }
        }
        WorkManager.getInstance(context).cancelUniqueWork(WAKE_WORK)
    }
    fun scheduleWake(force: Boolean = false) {
        if (!canWake()) return
        armScan()
        if (DiscoveryRuntime.owners.ui || DiscoveryRuntime.owners.service) return
        val now = SystemClock.elapsedRealtime()
        val sameBoot = prefs.getInt("wakeBoot", -1) == boot
        val previous = prefs.getLong("wakeTime", -120_000)
        if (!force && sameBoot && now >= previous && now - previous < 120_000) return
        prefs.edit().putInt("wakeBoot", boot).putLong("wakeTime", now).apply()
        val request = OneTimeWorkRequestBuilder<DiscoveryWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()
        WorkManager.getInstance(context).enqueueUniqueWork(WAKE_WORK, ExistingWorkPolicy.KEEP, request)
    }
    /** Persist the per-person cooldown using a boot-relative monotonic clock. */
    @Synchronized fun claimNotification(id: String, minutes: Int): Boolean {
        val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val now = SystemClock.elapsedRealtime()
        val sameBoot = prefs.getInt("notificationBoot", -1) == boot
        val entries = if (sameBoot) try { JSONObject(text("notificationTimes", "{}")) }
            catch (_: Exception) { JSONObject() } else JSONObject()
        val previous = entries.optLong(digest, -1)
        if (previous >= 0 && now >= previous && now - previous < minutes.coerceIn(0, 1440) * 60_000L) return false
        if (entries.length() >= 512 && !entries.has(digest)) {
            val oldest = entries.keys().asSequence().minByOrNull { entries.optLong(it, 0) }
            if (oldest != null) entries.remove(oldest)
        }
        entries.put(digest, now)
        prefs.edit().putInt("notificationBoot", boot).putString("notificationTimes", entries.toString()).apply()
        return true
    }
    fun forgetNotification(id: String) {
        val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        val entries = try { JSONObject(text("notificationTimes", "{}")) } catch (_: Exception) { return }
        entries.remove(digest)
        prefs.edit().putString("notificationTimes", entries.toString()).apply()
    }
    companion object {
        const val SERVICE_UUID = "b8a0e872-91d0-4b2b-a69e-3f8c94294f21"
        const val WAKE_WORK = "nonet-discovery-wake"
    }
}

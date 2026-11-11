package fr.pmietlicki.nonetchat

import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.BluetoothLeScanner
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager

/** Explicit PendingIntent scan target; never opens an activity or trusts a scan ID. */
class DiscoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val settings = DiscoverySettings(context)
        when (intent.action) {
            SCAN -> {
                if (intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0) != 0) {
                    DiscoveryRuntime.scanArmed = false
                    settings.scheduleWake()
                    return
                }
                settings.scheduleWake()
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (settings.relayEnabled && settings.canWake() && settings.externallyPowered() == true) {
                    try {
                        androidx.core.content.ContextCompat.startForegroundService(context, Intent(context, DiscoveryService::class.java))
                    } catch (_: IllegalStateException) { settings.scheduleWake(force = true) }
                      catch (_: SecurityException) { settings.scheduleWake(force = true) }
                } else settings.scheduleWake(force = true)
            }
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                DiscoveryRuntime.scanArmed = false
                DiscoveryRuntime.radiosChanged()
                if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF) == BluetoothAdapter.STATE_ON) settings.scheduleWake()
            }
            WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                DiscoveryRuntime.radiosChanged()
                if (intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_DISABLED) == WifiManager.WIFI_STATE_ENABLED) settings.scheduleWake()
            }
        }
    }
    companion object { const val SCAN = "fr.pmietlicki.nonetchat.BLE_DISCOVERY" }
}

/** Protected Android broadcasts may originate from the Bluetooth system UID,
 * not just UID 1000. Keep this exported receiver separate from the private scan.
 */
class SystemDiscoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val result = goAsync()
            ArrivalAlarms.enqueue {
                try { ArrivalAlarms(context).restore() }
                catch (_: Exception) { /* Keep records for foreground recovery. */ }
                finally { result.finish() }
            }
        }
        if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                BluetoothAdapter.ACTION_STATE_CHANGED, WifiManager.WIFI_STATE_CHANGED_ACTION)) {
            DiscoveryReceiver().onReceive(context, intent)
        }
    }
}

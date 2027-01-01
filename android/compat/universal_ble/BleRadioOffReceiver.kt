package com.navideck.universal_ble

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/** The protected LE broadcast distinguishes shutdown from Classic-only OFF. */
internal class BleRadioOffReceiver(
    private val context: Context,
    private val captureOriginal: () -> (() -> Unit),
) {
    private var registered = false
    private var offConfirmed = false
    private var completeOriginal: (() -> Unit)? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!registered || intent.action != ACTION_LE_STATE) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF -> captureDescent()
                BluetoothAdapter.STATE_OFF -> {
                    offConfirmed = true
                    val complete = completeOriginal
                    completeOriginal = null
                    complete?.invoke()
                }
                BluetoothAdapter.STATE_ON -> {
                    offConfirmed = false
                    completeOriginal = null
                }
            }
        }
    }

    init {
        registered = runCatching {
            context.registerReceiverCompat(receiver, IntentFilter(ACTION_LE_STATE), exported = false)
        }.isSuccess
    }

    fun captureDescent() {
        if (registered && !offConfirmed && completeOriginal == null) {
            completeOriginal = captureOriginal()
        }
    }

    fun close() {
        if (!registered) return
        registered = false
        completeOriginal = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    private companion object {
        // AOSP's system API identifies the broadcast. No hidden method is used.
        const val ACTION_LE_STATE = "android.bluetooth.adapter.action.BLE_STATE_CHANGED"
    }
}

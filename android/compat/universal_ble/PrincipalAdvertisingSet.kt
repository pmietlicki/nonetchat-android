package com.navideck.universal_ble

import android.annotation.TargetApi
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.os.Handler

/** The API 26+ equivalent of the principal peripheral's legacy SDK call. */
@TargetApi(26)
internal class PrincipalAdvertisingSet(
    advertiser: BluetoothLeAdvertiser,
    handler: Handler,
    data: AdvertiseData,
    scanResponse: AdvertiseData,
    private val timeoutMs: Int,
    current: () -> Boolean,
    released: () -> Unit,
) {
    class StartFailure(val code: Int) : IllegalStateException()

    private val callback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            owner.started(set, if (status == ADVERTISE_SUCCESS) null else StartFailure(status))
        }

        override fun onAdvertisingSetStopped(set: AdvertisingSet) = owner.stopped(set)

        override fun onAdvertisingEnabled(set: AdvertisingSet, enabled: Boolean, status: Int) =
            owner.advertisingEnabled(set, enabled, status == ADVERTISE_SUCCESS)
    }

    private val owner: OwnedAdvertisingSet<AdvertisingSet> = OwnedAdvertisingSet(
        current = current,
        submitStart = {
            val parameters = AdvertisingSetParameters.Builder()
                .setLegacyMode(true)
                .setConnectable(true)
                .setScannable(true)
                .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
                .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                .build()
            // Android expresses the legacy timeout in milliseconds and the
            // set duration in 10 ms units. Never expire earlier than requested.
            val duration = (timeoutMs + 9) / 10
            advertiser.startAdvertisingSet(
                parameters, data, scanResponse, null, null, duration, 0, callback, handler,
            )
        },
        submitStop = { _, _ -> advertiser.stopAdvertisingSet(callback) },
        submitEnable = { set, enabled -> set.enableAdvertising(enabled, 0, 0) },
        onClosed = released,
    )

    fun open(done: (Result<AdvertisingSet>) -> Unit) = owner.open(done)

    val retired: Boolean
        get() = owner.retired

    fun retire() = owner.retire()

    fun close(done: (Result<Unit>) -> Unit) = owner.close(done)

    fun retryClose(done: (Result<Unit>) -> Unit) = owner.retryClose(done)

    fun confirmRadioStopped() = owner.confirmRadioStopped()

    fun refresh() {
        // Refreshing would reset an explicitly time-limited advertisement.
        if (timeoutMs == 0) owner.refresh()
    }
}

package com.navideck.universal_ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattService
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.UUID

/** Borrowed original server; the future backend must bind current to its epoch. */
class BitchatGattOrigin @JvmOverloads constructor(
    val server: BluetoothGattServer,
    val context: Context,
    val current: () -> Boolean,
    val callbackEpoch: Long = 0,
    val client: (String) -> BluetoothDevice? = { null },
    val principalClient: (String) -> Boolean = { false },
) {
    // Set only after the original BluetoothGattServer.close actually returns.
    @Volatile var serverClosed = false
}

/** Cuts an incoming link. Android only drops one that this server holds
 * (gatt_update_app_use_link_flag), so hold it for the cut and no longer, with
 * the direct request of Nordic's BleServerManager.useConnection: since Android
 * 13 a background one refuses a rotating address, the link stays, and the other
 * phone goes on believing that it is connected.
 *
 * Two links stay up, and their callers keep their deadline: one that another
 * client of this phone also uses, and one of a dual-mode device, which Android
 * would call over classic Bluetooth (btif_gatts_open_impl) and could ask the
 * person to pair.
 */
@SuppressLint("MissingPermission") // Both callers own the running server.
internal fun BluetoothGattServer.cutIncomingLink(device: BluetoothDevice) {
    if (device.type != BluetoothDevice.DEVICE_TYPE_DUAL) connect(device, false)
    cancelConnection(device)
}

/** Internal SDK binding, not installed by the advertising bridge or backend yet.
 * The caller owns one reservation before construction, routes its original
 * onServiceAdded to added(), and drains links/advertising before close().
 * It must retain this object and original server after failed cleanup.
 */
class BitchatGattService(
    private val origin: BitchatGattOrigin,
    serviceUuid: String,
    onClosed: () -> Unit,
) {
    companion object {
        const val PRODUCTION_UUID = "f47b5e2d-4a9e-4c5a-9b3f-8e1d2c3a4b5c"
        const val TEST_UUID = "f47b5e2d-4a9e-4c5a-9b3f-8e1d2c3a4b5a"
        const val CHARACTERISTIC_UUID = "a1b2c3d4-e5f6-4a5b-8c9d-0e1f2a3b4c5d"
    }

    // Bitchat iOS04995f68 BLEService+LinkLayerPeripheralRole.swift. The CCCD
    // UUID/permissions are those of universal_ble UniversalBlePeripheralExtensions.
    val service: BluetoothGattService = run {
        require(serviceUuid == PRODUCTION_UUID || serviceUuid == TEST_UUID)
        val characteristic = BluetoothGattCharacteristic(
            UUID.fromString(CHARACTERISTIC_UUID),
            BluetoothGattCharacteristic.PROPERTY_READ or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_READ or
                BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        check(characteristic.addDescriptor(BluetoothGattDescriptor(
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"),
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )))
        BluetoothGattService(UUID.fromString(serviceUuid), BluetoothGattService.SERVICE_TYPE_PRIMARY)
            .also { check(it.addCharacteristic(characteristic)) }
    }

    private val owner = OwnedGattService(
        service = service,
        current = origin.current,
        findService = { if (origin.serverClosed) null else origin.server.getService(service.uuid) },
        submitAdd = { original ->
            if (Build.VERSION.SDK_INT >= 31 &&
                origin.context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED) false
            else origin.server.addService(original)
        },
        submitRemove = { original ->
            if (origin.serverClosed) true else {
            if (Build.VERSION.SDK_INT >= 31 &&
                origin.context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Bitchat service unavailable")
            }
            origin.server.removeService(original)
            }
        },
        onClosed = onClosed,
    )

    val closed: Boolean get() = owner.closed
    val retired: Boolean get() = owner.retired
    fun open(done: (Result<BluetoothGattService>) -> Unit) = owner.open(done)
    fun added(reported: BluetoothGattService, status: Int) {
        owner.added(reported, if (status == BluetoothGatt.GATT_SUCCESS) null
            else IllegalStateException("Bitchat service unavailable"))
    }
    fun confirmRadioStopped() = owner.confirmRadioStopped()
    fun close(done: (Result<Unit>) -> Unit) = owner.close(done)
    fun retryClose(done: (Result<Unit>) -> Unit) = owner.retryClose(done)
}

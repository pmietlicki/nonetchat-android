package com.navideck.universal_ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Handler
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.BinaryMessenger
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.mockito.Mockito

@Suppress("DEPRECATION") // The JVM Android stub exercises the pre-33 write call.
internal class CentralWriteTest {
    private val address = "AA:BB:CC:DD:EE:01"
    private val serviceId = UUID(0, 1)
    private val charId = UUID(0, 2)
    private val plugin = UniversalBlePlugin()
    private val posted = ArrayDeque<Runnable>()
    private val pending: List<WriteResultFuture>
        get() = plugin.getField("writeResultFutureList")

    init {
        val handler = Mockito.mock(Handler::class.java)
        Mockito.doAnswer { call ->
            posted.addLast(call.getArgument<Runnable>(0))
            true
        }.`when`(handler).post(Mockito.any())
        plugin.setField("mainThreadHandler", handler)
    }

    private inner class Link {
        val client = Mockito.mock(BluetoothGatt::class.java)
        val characteristic = Mockito.mock(BluetoothGattCharacteristic::class.java)
        val replies = mutableListOf<Result<Unit>>()

        init {
            val device = Mockito.mock(BluetoothDevice::class.java)
            val service = Mockito.mock(BluetoothGattService::class.java)
            Mockito.`when`(device.address).thenReturn(address)
            Mockito.`when`(client.device).thenReturn(device)
            Mockito.`when`(client.getService(serviceId)).thenReturn(service)
            Mockito.`when`(service.uuid).thenReturn(serviceId)
            Mockito.`when`(service.getCharacteristic(charId)).thenReturn(characteristic)
            Mockito.`when`(characteristic.uuid).thenReturn(charId)
            Mockito.`when`(characteristic.service).thenReturn(service)
            Mockito.`when`(characteristic.properties).thenReturn(
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            )
            Mockito.`when`(client.writeCharacteristic(characteristic)).thenReturn(true)
            plugin.gattRegistry().put(client)
        }

        fun write(mode: BleOutputProperty = BleOutputProperty.WITHOUT_RESPONSE) {
            plugin.writeValue(address, serviceId.toString(), charId.toString(), byteArrayOf(1), mode) {
                assertTrue(!Thread.holdsLock(pending))
                replies.add(it)
            }
        }

        fun result(status: Int) = plugin.onCharacteristicWrite(client, characteristic, status)

        fun disconnected() = plugin.onConnectionStateChange(
            client, BluetoothGatt.GATT_SUCCESS, BluetoothGatt.STATE_DISCONNECTED,
        )
    }

    private fun drain() {
        while (posted.isNotEmpty()) posted.removeFirst().run()
    }

    @Test
    fun lateSuccessCannotCompleteTheReplacementAtTheSameAddress() {
        val first = Link()
        first.write()
        plugin.disconnect(address)
        val second = Link()
        second.write(BleOutputProperty.WITH_RESPONSE)
        first.result(BluetoothGatt.GATT_SUCCESS)
        drain()
        assertTrue(first.replies.single().isFailure)
        assertEquals(0, second.replies.size, "late G1 success acknowledged G2")
        second.result(BluetoothGatt.GATT_WRITE_NOT_PERMITTED)
        drain()
        assertTrue(second.replies.single().isFailure)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun lateFailureCannotFailAWriteWithoutResponse() {
        val first = Link()
        first.write(BleOutputProperty.WITH_RESPONSE)
        plugin.disconnect(address)
        val second = Link()
        second.write()
        first.result(BluetoothGatt.GATT_FAILURE)
        first.disconnected()
        drain()
        assertEquals(0, second.replies.size, "late G1 failure rejected G2")
        second.result(BluetoothGatt.GATT_SUCCESS)
        drain()
        assertTrue(second.replies.single().isSuccess)
        assertTrue(first.replies.single().isFailure)
    }

    @Test
    fun replacementCompletesBeforeSupersededClientDisconnects() {
        val first = Link()
        first.write()
        val second = Link()
        second.write()
        second.result(BluetoothGatt.GATT_SUCCESS)
        drain()
        assertEquals(0, first.replies.size)
        assertTrue(second.replies.single().isSuccess)
        first.disconnected()
        drain()
        assertTrue(first.replies.single().isFailure)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun staleCleanupDrainsOnlyTheSupersededClient() {
        val first = Link()
        first.write()
        val second = Link()
        second.write()
        first.disconnected()
        drain()
        assertEquals(1, first.replies.size)
        assertTrue(first.replies.single().isFailure)
        assertTrue(second.replies.isEmpty())
        second.result(BluetoothGatt.GATT_SUCCESS)
        drain()
        assertTrue(second.replies.single().isSuccess)
    }

    @Test
    fun postedSuccessExpiresButPostedNativeFailureKeepsItsStatus() {
        val first = Link()
        first.write()
        first.result(BluetoothGatt.GATT_SUCCESS)
        first.write()
        first.result(BluetoothGatt.GATT_WRITE_NOT_PERMITTED)
        val second = Link()
        second.write()
        drain()
        assertEquals(2, first.replies.size)
        assertTrue(first.replies.first().isFailure)
        val error = first.replies.last().exceptionOrNull() as FlutterError
        assertEquals(BluetoothGatt.GATT_WRITE_NOT_PERMITTED.toString(), error.details)
        assertTrue(second.replies.isEmpty())
        second.result(BluetoothGatt.GATT_SUCCESS)
        drain()
        assertTrue(second.replies.single().isSuccess)
    }

    @Test
    fun thrownSubmissionLeavesNoPendingReply() {
        val link = Link()
        val error = SecurityException("permission withdrawn")
        Mockito.`when`(link.client.writeCharacteristic(link.characteristic)).thenThrow(error)
        assertSame(error, assertFailsWith<SecurityException> { link.write() })
        assertTrue(pending.isEmpty())
        link.result(BluetoothGatt.GATT_SUCCESS)
        drain()
        assertTrue(link.replies.isEmpty())
    }

    @Test
    fun synchronousDisconnectAndRefusalOnlyReplyOnce() {
        val link = Link()
        Mockito.`when`(link.client.writeCharacteristic(link.characteristic)).thenAnswer {
            plugin.disconnect(address)
            false
        }
        link.write()
        drain()
        assertEquals(1, link.replies.size)
        assertTrue(link.replies.single().isFailure)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun earlierCleanupCannotFailRegisteredReplacementIncludingMissingClientLookup() {
        val first = Link()
        first.write()
        val second = Link()
        second.write()
        val cleanup = UniversalBlePlugin::class.java.getDeclaredMethod(
            "cleanUpConnection", String::class.java, BluetoothGatt::class.java,
        ).apply { isAccessible = true }
        cleanup.invoke(plugin, address, first.client)
        cleanup.invoke(plugin, address, null)
        drain()
        assertTrue(first.replies.single().isFailure)
        assertTrue(second.replies.isEmpty())
        second.result(BluetoothGatt.GATT_SUCCESS)
        drain()
        assertTrue(second.replies.single().isSuccess)
    }

    @Test
    fun closingOwnerRefusesAdmissionAndImmediateRefusalDoesNotConsumeNextReply() {
        val link = Link()
        Mockito.`when`(link.client.writeCharacteristic(link.characteristic)).thenReturn(false, true)
        link.write()
        assertTrue(link.replies.single().isFailure)
        link.write(BleOutputProperty.WITH_RESPONSE)
        link.result(BluetoothGatt.GATT_SUCCESS)
        drain()
        assertTrue(link.replies.last().isSuccess)
        plugin.disconnect(address)
        link.write()
        drain()
        assertEquals(3, link.replies.size)
        assertTrue(link.replies.last().isFailure)
        assertTrue(pending.isEmpty())
        Mockito.verify(link.client, Mockito.times(2)).writeCharacteristic(link.characteristic)
    }

    @Test
    fun detachDrainsPendingAndInvalidatesAlreadyPostedSuccess() {
        val link = Link()
        link.write()
        link.result(BluetoothGatt.GATT_SUCCESS)
        link.write(BleOutputProperty.WITH_RESPONSE)
        val manager = Mockito.mock(BluetoothManager::class.java)
        val adapter = Mockito.mock(BluetoothAdapter::class.java)
        Mockito.`when`(manager.adapter).thenReturn(adapter)
        plugin.setField("bluetoothManager", manager)
        plugin.setField("context", Mockito.mock(Context::class.java))
        plugin.setField("peripheralPlugin", Mockito.mock(UniversalBlePeripheralPlugin::class.java))
        val binding = Mockito.mock(FlutterPlugin.FlutterPluginBinding::class.java)
        val messenger = Mockito.mock(BinaryMessenger::class.java)
        Mockito.`when`(binding.binaryMessenger).thenReturn(messenger)
        plugin.onDetachedFromEngine(binding)
        link.result(BluetoothGatt.GATT_SUCCESS)
        drain()
        assertEquals(2, link.replies.size)
        assertTrue(link.replies.all { it.isFailure })
        assertTrue(pending.isEmpty())
    }
}

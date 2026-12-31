package com.navideck.universal_ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattService
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito

internal class CentralDiscoveryTest {
    private class Bench {
        val peer = "AA:BB:CC:DD:EE:01"
        val plugin = UniversalBlePlugin()
        private val posted = ArrayDeque<Runnable>()
        val context: Context = Mockito.mock(Context::class.java)
        val editor: SharedPreferences.Editor =
            Mockito.mock(SharedPreferences.Editor::class.java, Mockito.RETURNS_SELF)

        init {
            val handler = Mockito.mock(Handler::class.java)
            Mockito.doAnswer { call ->
                posted.addLast(call.getArgument<Runnable>(0))
                true
            }.`when`(handler).post(any())
            plugin.setField("mainThreadHandler", handler)

            val preferences = Mockito.mock(SharedPreferences::class.java)
            Mockito.`when`(context.getSharedPreferences(anyString(), anyInt())).thenReturn(preferences)
            Mockito.`when`(preferences.edit()).thenReturn(editor)
            plugin.setField("context", context)
        }

        fun gatt(address: String, service: UUID): BluetoothGatt {
            val device = Mockito.mock(BluetoothDevice::class.java)
            Mockito.`when`(device.address).thenReturn(address)
            val nativeService = Mockito.mock(BluetoothGattService::class.java)
            Mockito.`when`(nativeService.uuid).thenReturn(service)
            Mockito.`when`(nativeService.characteristics).thenReturn(emptyList())
            val gatt = Mockito.mock(BluetoothGatt::class.java)
            Mockito.`when`(gatt.device).thenReturn(device)
            Mockito.`when`(gatt.services).thenReturn(listOf(nativeService))
            Mockito.`when`(gatt.discoverServices()).thenReturn(true)
            plugin.gattRegistry().put(gatt)
            return gatt
        }

        fun drain() {
            while (posted.isNotEmpty()) posted.removeFirst().run()
        }
    }

    @Test
    fun closingOriginalDuringDeliveryCannotAnswerReplacementOrOtherDevice() {
        val bench = Bench()
        val plugin = bench.plugin
        val firstService = UUID(0, 1)
        val first = bench.gatt(bench.peer, firstService)
        val firstResults = mutableListOf<Result<List<UniversalBleService>>>()
        plugin.discoverServices(bench.peer, true, null, firstResults::add)
        plugin.onServicesDiscovered(first, BluetoothGatt.GATT_SUCCESS)
        plugin.onServicesDiscovered(first, BluetoothGatt.GATT_SUCCESS)

        val secondService = UUID(0, 2)
        val second = bench.gatt(bench.peer, secondService)
        val secondResults = mutableListOf<Result<List<UniversalBleService>>>()
        plugin.discoverServices(bench.peer, true, null, secondResults::add)
        val otherAddress = "AA:BB:CC:DD:EE:02"
        val otherService = UUID(0, 3)
        val other = bench.gatt(otherAddress, otherService)
        val otherResults = mutableListOf<Result<List<UniversalBleService>>>()
        plugin.discoverServices(otherAddress, false, null, otherResults::add)

        plugin.onConnectionStateChange(
            first, BluetoothGatt.GATT_SUCCESS, BluetoothGatt.STATE_DISCONNECTED,
        )
        plugin.onServicesDiscovered(first, BluetoothGatt.GATT_SUCCESS)
        bench.drain()
        assertTrue(firstResults.single().isFailure)
        assertTrue(secondResults.isEmpty())
        assertTrue(otherResults.isEmpty())
        assertTrue(plugin.getField<Map<String, List<String>>>("cachedServicesMap").isEmpty())

        plugin.onServicesDiscovered(other, BluetoothGatt.GATT_SUCCESS)
        plugin.onServicesDiscovered(second, BluetoothGatt.GATT_SUCCESS)
        bench.drain()
        assertEquals(otherService.toString(), otherResults.single().getOrThrow().single().uuid)
        assertEquals(secondService.toString(), secondResults.single().getOrThrow().single().uuid)
        assertEquals(
            mapOf(bench.peer to listOf(secondService.toString()), otherAddress to listOf(otherService.toString())),
            plugin.getField<Map<String, List<String>>>("cachedServicesMap"),
        )
    }

    @Test
    fun throwingReplyLeavesTheOriginalSlotAvailableForANewOperation() {
        val bench = Bench()
        val plugin = bench.plugin
        val service = UUID(0, 1)
        val gatt = bench.gatt(bench.peer, service)
        var replies = 0
        plugin.discoverServices(bench.peer, false, null) {
            replies++
            error("Reply already submitted")
        }
        plugin.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        plugin.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        bench.drain()
        assertEquals(1, replies)

        val outcomes = mutableListOf<Result<List<UniversalBleService>>>()
        plugin.discoverServices(bench.peer, false, null, outcomes::add)
        plugin.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        bench.drain()
        assertEquals(service.toString(), outcomes.single().getOrThrow().single().uuid)
        Mockito.verify(gatt, Mockito.times(2)).discoverServices()
    }

    @Test
    fun addressesOfNearbyDevicesNeverReachTheDisk() {
        val bench = Bench()
        val service = UUID(0, 1)
        val gatt = bench.gatt(bench.peer, service)
        val results = mutableListOf<Result<List<UniversalBleService>>>()
        bench.plugin.discoverServices(bench.peer, false, null, results::add)
        bench.plugin.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        bench.drain()
        assertTrue(results.single().isSuccess)
        assertEquals(
            mapOf(bench.peer to listOf(service.toString())),
            bench.plugin.getField<Map<String, List<String>>>("cachedServicesMap"),
        )
        Mockito.verifyNoInteractions(bench.editor)
    }

    @Test
    fun startupClearsTheAddressesWrittenByEarlierVersions() {
        val bench = Bench()
        val read = UniversalBlePlugin::class.java.getDeclaredMethod("getCachedServicesMap")
        read.isAccessible = true
        assertEquals(emptyMap<String, List<String>>(), read.invoke(bench.plugin))
        Mockito.verify(bench.context)
            .getSharedPreferences("com.navideck.universal_ble.services", Context.MODE_PRIVATE)
        Mockito.verify(bench.editor).clear()
        Mockito.verify(bench.editor).apply()
    }
}

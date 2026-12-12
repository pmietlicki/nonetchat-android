package com.navideck.universal_ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito

internal class ScanStopTest {
    private class Bench {
        val plugin = UniversalBlePlugin()
        val manager = Mockito.mock(BluetoothManager::class.java)
        val adapter = Mockito.mock(BluetoothAdapter::class.java)
        val nativeScanner = Mockito.mock(BluetoothLeScanner::class.java)
        val callback = plugin.getField<ScanCallback>("scanCallback")
        val pending = ArrayDeque<Runnable>()
        private val settings = Mockito.mock(ScanSettings::class.java)
        private val scanner: SafeScanner

        init {
            Mockito.`when`(manager.adapter).thenReturn(adapter)
            radio(BluetoothAdapter.STATE_ON, nativeScanner, notify = false)
            Mockito.mockStatic(Looper::class.java).use { loopers ->
                val looper = Mockito.mock(Looper::class.java)
                loopers.`when`<Looper> { Looper.myLooper() }.thenReturn(looper)
                Mockito.mockConstruction(Handler::class.java).use { handlers ->
                    scanner = SafeScanner(manager)
                    val handler = handlers.constructed().single()
                    Mockito.doAnswer { call ->
                        pending.addLast(call.getArgument<Runnable>(0))
                        true
                    }.`when`(handler).postDelayed(any(), anyLong())
                    Mockito.doAnswer {
                        pending.clear()
                        null
                    }.`when`(handler).removeCallbacksAndMessages(null)
                }
            }
            plugin.setField("bluetoothManager", manager)
            plugin.setField("safeScanner", scanner)
            plugin.setField("peripheralPlugin", Mockito.mock(UniversalBlePeripheralPlugin::class.java))
        }

        fun start() = scanner.startScan(emptyList(), settings, callback)

        fun radio(state: Int, availableScanner: BluetoothLeScanner?, notify: Boolean = true) {
            Mockito.`when`(adapter.state).thenReturn(state)
            Mockito.`when`(adapter.isEnabled).thenReturn(state == BluetoothAdapter.STATE_ON)
            Mockito.`when`(adapter.bluetoothLeScanner).thenReturn(availableScanner)
            if (notify) {
                val intent = Mockito.mock(Intent::class.java)
                Mockito.`when`(intent.action).thenReturn(BluetoothAdapter.ACTION_STATE_CHANGED)
                Mockito.`when`(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)).thenReturn(state)
                val context = Mockito.mock(Context::class.java)
                plugin.getField<BroadcastReceiver>("broadcastReceiver").onReceive(context, intent)
            }
        }
    }

    @Test
    fun confirmedRadioOffRetiresBothActiveAndDeferredScan() {
        val bench = Bench()
        Mockito.mockStatic(Log::class.java).use { logs ->
            logs.`when`<Int> { Log.e(anyString(), anyString()) }.thenReturn(0)
            repeat(6) { bench.start() }
        }
        assertEquals(1, bench.pending.size)
        assertTrue(bench.plugin.isScanning())
        bench.radio(BluetoothAdapter.STATE_OFF, null)
        bench.plugin.stopScan()
        assertTrue(bench.pending.isEmpty())
        assertFalse(bench.plugin.isScanning())
        bench.radio(BluetoothAdapter.STATE_ON, bench.nativeScanner)
        Mockito.verify(bench.nativeScanner, Mockito.times(5)).startScan(any(), any(), Mockito.same(bench.callback))
        Mockito.verify(bench.nativeScanner, Mockito.never()).stopScan(bench.callback)
    }

    @Test
    fun availableScannerStopsItsOwnCallbackEvenInBleOnlyMode() {
        for (state in listOf(BluetoothAdapter.STATE_ON, BluetoothAdapter.STATE_OFF)) {
            val bench = Bench()
            bench.start()
            bench.radio(state, bench.nativeScanner)
            bench.plugin.stopScan()
            Mockito.verify(bench.nativeScanner).stopScan(bench.callback)
            assertFalse(bench.plugin.isScanning())
        }
    }

    @Test
    fun nativeRefusalSurvivesAndTheSameCallbackCanBeRetried() {
        val bench = Bench()
        bench.start()
        val refusal = SecurityException("Original scan stop refused")
        Mockito.doThrow(refusal).doNothing().`when`(bench.nativeScanner).stopScan(bench.callback)
        assertSame(refusal, assertFailsWith<SecurityException> { bench.plugin.stopScan() })
        assertTrue(bench.plugin.isScanning())
        bench.plugin.stopScan()
        assertFalse(bench.plugin.isScanning())
        Mockito.verify(bench.nativeScanner, Mockito.times(2)).stopScan(bench.callback)
    }

    @Test
    fun aScanStartWithdrawsAnOldOffReport() {
        val bench = Bench()
        bench.radio(BluetoothAdapter.STATE_OFF, null)
        bench.radio(BluetoothAdapter.STATE_ON, bench.nativeScanner, notify = false)
        bench.start()
        bench.radio(BluetoothAdapter.STATE_OFF, null, notify = false)
        val refusal = assertFailsWith<FlutterError> { bench.plugin.stopScan() }
        assertEquals(UniversalBleErrorCode.BLUETOOTH_NOT_ENABLED.raw.toString(), refusal.code)
        assertTrue(bench.plugin.isScanning())
        bench.radio(BluetoothAdapter.STATE_OFF, null)
        bench.plugin.stopScan()
        assertFalse(bench.plugin.isScanning())
    }

    @Test
    fun anOffReportDoesNotCloseADifferentCurrentRadioState() {
        val bench = Bench()
        bench.start()
        bench.radio(BluetoothAdapter.STATE_OFF, null)
        bench.radio(BluetoothAdapter.STATE_TURNING_OFF, null, notify = false)
        assertFailsWith<FlutterError> { bench.plugin.stopScan() }
        assertTrue(bench.plugin.isScanning())
    }
}

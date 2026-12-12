    fun onAdapterStateChanged(state: Int) {
        adapterReportedOff = state == BluetoothAdapter.STATE_OFF
    }

    fun stopScan(callback: ScanCallback) {
        awaitingScan = false
        handler.removeCallbacksAndMessages(null)

        val adapter = bluetoothManager.adapter
        val scanner = adapter?.bluetoothLeScanner
        // The adapter can still expose its scanner in BLE-only mode.
        if (scanner != null) {
            scanner.stopScan(callback)
        } else if (!adapterReportedOff || adapter?.state != BluetoothAdapter.STATE_OFF) {
            throw createFlutterError(
                UniversalBleErrorCode.BLUETOOTH_NOT_ENABLED,
                "Bluetooth not enabled"
            )
        }
        isScanning = false
    }

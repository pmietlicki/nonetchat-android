    private val radioEpoch = PeripheralRadioEpoch()

    fun onAdapterStateChanged(state: Int) {
        if (state != BluetoothAdapter.STATE_ON) resetPeripheralRadio()
    }

    private fun currentGattServer(epoch: Long): BluetoothGattServer? =
        synchronized(radioEpoch) {
            if (radioEpoch.isCurrent(epoch)) gattServer else null
        }

    private fun resetPeripheralRadio() {
        // Retire ownership before releasing an old Binder. No callback may
        // repopulate these caches while another server is being created.
        val previous = synchronized(radioEpoch) {
            radioEpoch.advance()
            val previous = Pair(gattServer, bluetoothLeAdvertiser)
            gattServer = null
            bluetoothLeAdvertiser = null
            synchronized(bluetoothDevicesMap) { bluetoothDevicesMap.clear() }
            synchronized(mtuByDeviceId) { mtuByDeviceId.clear() }
            clearPeripheralCaches()
            advertisingState = PeripheralAdvertisingState.IDLE
            isEnableBluetoothPromptPending = false
            previous
        }
        notificationGate.cancelAll()
        // Bluetooth may already have stopped its system service. Cleanup must
        // still release every local reference if a native close call fails.
        kotlin.runCatching { previous.second?.stopAdvertising(advertiseCallback) }
        kotlin.runCatching { restoreAdapterNameIfNeeded() }
        kotlin.runCatching { previous.first?.close() }
    }

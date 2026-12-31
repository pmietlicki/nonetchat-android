    private fun cleanConnection(gatt: BluetoothGatt) {
        val job = centralJob(gatt)
        synchronized(job) {
            if (job.result?.isSuccess == true) return
            if (!closingGatts.add(gatt)) return
        }
        // Keep original identity until actual close and its final posted state.
        // A replacement put() still retires these event guards immediately.
        if (gattRegistry.find(gatt.device.address) === gatt) {
            cleanUpConnection(gatt.device.address, gatt)
        } else {
            retireCentralDiscovery(gatt)
            retireCentralWrites(gatt)
        }
        try {
            gatt.disconnect()
        } catch (error: Throwable) {
            synchronized(job) { if (job.disconnectFailure == null) job.disconnectFailure = error }
            throw error
        } finally {
            job.handler.postDelayed({
                if (closingGatts.contains(gatt) && finishCentralClose(gatt)) {
                    postCentralDisconnected(gatt, BluetoothGatt.GATT_SUCCESS, false)
                }
            }, gattCloseTimeoutMs) // Original pinned SDK fallback, unchanged.
        }
    }

    override fun onConnectionStateChange(
        gatt: BluetoothGatt,
        status: Int,
        newState: Int,
    ) {
        if (newState == BluetoothGatt.STATE_CONNECTED) {
            if (!centralCurrent(gatt)) {
                // A superseded successful opening still owes its own cleanup.
                cleanConnection(gatt)
                return
            }
            connectedGatts.add(gatt)
            mainThreadHandler?.post {
                if (!centralCurrent(gatt)) return@post
                callbackChannel?.onConnectionChanged(
                    gatt.device.address, true, status.parseHciErrorCode(),
                    status.toConnectionErrorCode(), status.toGattErrorCode(),
                ) {}
            }
        } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
            val wasConnected = connectedGatts.remove(gatt)
            val owned = gattRegistry.find(gatt.device.address) === gatt
            val closingByRequest = closingGatts.contains(gatt)
            if (owned) {
                cleanUpConnection(gatt.device.address, gatt)
            } else {
                retireCentralDiscovery(gatt)
            }
            // Never return before an old client's original close job drains.
            if (closingByRequest || !owned || !autoConnectDevices.contains(gatt.device.address)) {
                if (finishCentralClose(gatt)) postCentralDisconnected(gatt, status, wasConnected)
            } else {
                // Keep the original automatic client for Android's reconnect.
                mainThreadHandler?.post {
                    if (!centralCurrent(gatt)) return@post
                    callbackChannel?.onConnectionChanged(
                        gatt.device.address, false, status.parseHciErrorCode(),
                        status.toConnectionErrorCode(wasConnected), status.toGattErrorCode(),
                    ) {}
                }
            }
        }
    }

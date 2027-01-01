        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val completed = if (newState == BluetoothProfile.STATE_DISCONNECTED)
                bitchatAdvertising.queueClientDisconnected(epoch, device) else ({})
            try {
                synchronized(radioEpoch) {
                    if (!radioEpoch.isCurrent(epoch)) return
                    super.onConnectionStateChange(device, status, newState)
                    val originalClient = synchronized(bluetoothDevicesMap) {
                        bluetoothDevicesMap[device.address]
                    } ?: device
                    when (newState) {
                        BluetoothProfile.STATE_CONNECTED -> {
                            synchronized(bluetoothDevicesMap) {
                                bluetoothDevicesMap[device.address] = device
                            }
                            // universal_ble 3.1.0 calls server.connect(device, true) here.
                            // Android reports our own outgoing links to the server too, and
                            // Android 10 to 12 then keep each of them after our client has
                            // closed: a neighbour changes its address every 15 minutes, and
                            // seven such links leave no place for anyone. An incoming link
                            // needs no such call. Bitchat Android never makes it
                            // (BluetoothGattServerManager.kt).
                            onConnectionUpdate(device, status, newState)
                        }
                        BluetoothProfile.STATE_DISCONNECTED -> {
                            synchronized(bluetoothDevicesMap) {
                                bluetoothDevicesMap.remove(device.address)
                            }
                            onConnectionUpdate(originalClient, status, newState)
                        }
                    }
                }
            } finally {
                completed() // Original cleanup replies survive radio retirement.
            }
            if (newState == BluetoothProfile.STATE_CONNECTED ||
                newState == BluetoothProfile.STATE_DISCONNECTED
            ) {
                refreshAdvertisements(epoch)
            }
        }

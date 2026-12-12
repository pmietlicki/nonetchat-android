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
                            handler.post {
                                if (!radioEpoch.isCurrent(epoch)) return@post
                                if (synchronized(bluetoothDevicesMap) { bluetoothDevicesMap[device.address] !== device }) return@post
                                currentGattServer(epoch)?.connect(device, true)
                            }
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
        }

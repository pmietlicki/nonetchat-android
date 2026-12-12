    override fun updateCharacteristic(
        characteristicId: String,
        value: ByteArray,
        deviceId: String?,
        completion: (Result<Unit>) -> Unit,
    ) {
        try {
            val server = requireGattServer()
            val principal = characteristicId.findGattCharacteristic()
            val foreign = if (principal == null)
                bitchatAdvertising.notification(server, characteristicId, deviceId) else null
            val characteristic = principal ?: foreign?.characteristic
                ?: throw IllegalStateException("Characteristic not found")
            val targets = if (foreign != null) listOf(foreign.device) else synchronized(bluetoothDevicesMap) {
                if (deviceId != null) {
                    listOf(bluetoothDevicesMap[deviceId]
                        ?: bluetoothDevicesMap[deviceId.uppercase()]
                        ?: bluetoothDevicesMap[deviceId.lowercase()]
                        ?: throw IllegalStateException("Device not found"))
                } else {
                    bluetoothDevicesMap.values.toList()
                }
            }
            val indicate = (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
            var deadline: Runnable? = null
            val token = notificationGate.begin(targets, value, { device, bytes ->
                check(foreign == null || foreign.current()) { "Characteristic not found" }
                if (Build.VERSION.SDK_INT >= 33) {
                    server.notifyCharacteristicChanged(device, characteristic, indicate, bytes) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    // On the main dispatcher, set and submit this private
                    // snapshot atomically. Binder marshals it during the call;
                    // another client's submission never mutates these bytes.
                    characteristic.value = bytes
                    server.notifyCharacteristicChanged(device, characteristic, indicate)
                }
            }) { result ->
                deadline?.let { handler.removeCallbacks(it) }
                completion(result)
            }
            if (token != null) {
                val timeout = Runnable {
                    notificationGate.expire(token)?.let { device ->
                        // Abandon only the stalled client, preserving other neighbours.
                        if (foreign != null && !foreign.current()) return@let
                        synchronized(bluetoothDevicesMap) { bluetoothDevicesMap.remove(device.address) }
                        kotlin.runCatching { server.cancelConnection(device) }
                        onConnectionUpdate(device, BluetoothGatt.GATT_FAILURE, BluetoothProfile.STATE_DISCONNECTED)
                    }
                }
                deadline = timeout
                // Same bound as BleSendQueue's existing physical-write timeout.
                handler.postDelayed(timeout, 10_000L)
            }
        } catch (error: Exception) {
            completion(Result.failure(error))
        }
    }

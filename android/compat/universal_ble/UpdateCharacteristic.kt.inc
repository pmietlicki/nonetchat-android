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
                        ?: throw FlutterError("device-not-found", "Device not found"))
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
            }, room = foreign != null) { result ->
                deadline?.let { handler.removeCallbacks(it) }
                completion(result)
            }
            if (token != null) {
                val timeout = Runnable {
                    notificationGate.expire(token)?.let { device ->
                        // Abandon only the stalled client, preserving other neighbours.
                        if (foreign != null && !foreign.current()) return@let
                        synchronized(bluetoothDevicesMap) { bluetoothDevicesMap.remove(device.address) }
                        kotlin.runCatching { server.cutIncomingLink(device) }
                        onConnectionUpdate(device, BluetoothGatt.GATT_FAILURE, BluetoothProfile.STATE_DISCONNECTED)
                        // Android keeps one congestion flag for the whole server and
                        // never clears it when the congested client leaves
                        // (GattService.onServerCongestion, Android 12 to main). It then
                        // withholds onNotificationSent from every later client, and this
                        // deadline would cut each of them. Only a new server recovers.
                        // Only subscribers count: Android reports every link of the phone
                        // here, our own outgoing ones and other apps' devices included,
                        // and a client without a subscription is owed no notification.
                        // Nor is a room subscriber the app never took: this method
                        // cannot write to it, so its silence would prove nothing and
                        // keep a dead server for ever.
                        val subscriptions = synchronized(subscribedCharDevicesMap) {
                            subscribedCharDevicesMap.mapValues { it.value.toList() }
                        }
                        val room = subscriptions.filter { (address, ids) ->
                            ids.any { bitchatAdvertising.notification(server, it, address) != null }
                        }.keys
                        val own = subscriptions.filterValues { ids ->
                            ids.any { it.findGattCharacteristic() != null }
                        }.keys
                        fun devices(addresses: Set<String>) = synchronized(bluetoothDevicesMap) {
                            addresses.mapNotNull { bluetoothDevicesMap[it] }
                        }
                        if (gattServer === server &&
                            notificationGate.serverSilent(devices(own + room), devices(room))) {
                            resetPeripheralRadio()
                            // No STOPPING came first: Dart knows it did not ask for this.
                            callback.onAdvertisingStateChange(PeripheralAdvertisingState.IDLE, null) {}
                        }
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

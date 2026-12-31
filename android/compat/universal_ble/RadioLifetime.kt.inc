    var centralClose: ((String, (Result<Unit>) -> Unit) -> Unit)? = null
    private val radioEpoch = PeripheralRadioEpoch()
    private val bitchatAdvertising = BitchatAdvertisingHost(messenger, handler, origin = { service ->
        val epoch = radioEpoch.capture()
        val server = currentGattServer(epoch)
        val advertiser = bluetoothLeAdvertiser
        val foreignId = java.util.UUID.fromString(service)
        val foreign = server?.getService(foreignId)
        val characteristicId = java.util.UUID.fromString("a1b2c3d4-e5f6-4a5b-8c9d-0e1f2a3b4c5d")
        val characteristic = foreign?.getCharacteristic(characteristicId)
        if (server == null || advertiser == null ||
            foreign == null || characteristic == null ||
            !hasRequiredPermissions() ||
            advertisingState != PeripheralAdvertisingState.ADVERTISING) null
        else BitchatAdvertisingOrigin(advertiser, applicationContext) {
            radioEpoch.isCurrent(epoch) && gattServer === server &&
                hasRequiredPermissions() &&
                bluetoothLeAdvertiser === advertiser &&
                server.getService(foreignId) === foreign &&
                foreign.getCharacteristic(characteristicId) === characteristic &&
                advertisingState == PeripheralAdvertisingState.ADVERTISING
        }
    }, centralClose = { device, done ->
        val close = centralClose
        if (close == null) done(Result.failure(IllegalStateException("Central unavailable")))
        else close(device, done)
    }, peripheralRelease = { address ->
        synchronized(bluetoothDevicesMap) { bluetoothDevicesMap[address] }
            ?.let(notificationGate::release)
    }, serviceOrigin = { _ ->
        val epoch = radioEpoch.capture()
        val server = currentGattServer(epoch)
        val principalId = java.util.UUID.fromString("b8a0e872-91d0-4b2b-a69e-3f8c94294f21")
        val principal = server?.getService(principalId)
        val characteristicId = java.util.UUID.fromString("b8a0e873-91d0-4b2b-a69e-3f8c94294f21")
        val characteristic = principal?.getCharacteristic(characteristicId)
        if (server == null || principal == null || characteristic == null ||
            !hasRequiredPermissions() ||
            advertisingState != PeripheralAdvertisingState.ADVERTISING) null
        else BitchatGattOrigin(server, applicationContext, current = {
            radioEpoch.isCurrent(epoch) && gattServer === server &&
                hasRequiredPermissions() &&
                server.getService(principalId) === principal &&
                principal.getCharacteristic(characteristicId) === characteristic &&
                advertisingState == PeripheralAdvertisingState.ADVERTISING
        }, callbackEpoch = epoch, client = { address ->
            synchronized(bluetoothDevicesMap) {
                bluetoothDevicesMap[address] ?: bluetoothDevicesMap[address.uppercase()]
                    ?: bluetoothDevicesMap[address.lowercase()]
            }
        }, principalClient = { address ->
                synchronized(subscribedCharDevicesMap) {
                    subscribedCharDevicesMap[address]?.any {
                        it.equals(characteristicId.toString(), ignoreCase = true)
                    } == true
                }
            })
    })

    fun onAdapterStateChanged(state: Int) {
        if (state != BluetoothAdapter.STATE_ON) resetPeripheralRadio()
    }

    private fun currentGattServer(epoch: Long): BluetoothGattServer? =
        synchronized(radioEpoch) {
            if (radioEpoch.isCurrent(epoch)) gattServer else null
        }

    private fun resetPeripheralRadio() {
        bitchatAdvertising.retireRadio()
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
        previous.first?.let { original ->
            val outcome = kotlin.runCatching { original.close() }
            bitchatAdvertising.serverClosed(original, outcome)
        }
    }

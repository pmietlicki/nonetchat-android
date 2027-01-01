    var centralClose: ((String, (Result<Unit>) -> Unit) -> Unit)? = null
    private val radioEpoch = PeripheralRadioEpoch()
    @Volatile private var principalAdvertising: PrincipalAdvertisingSet? = null
    private var principalAdvertisingRevision = 0L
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
    private val bleRadioOff = BleRadioOffReceiver(applicationContext, ::captureAdvertisingRadioStopped)
    private var classicDescentReset = false

    private fun reportAdvertisingStartFailure(errorCode: Int) {
        bitchatAdvertising.retireRadio()
        restoreAdapterNameIfNeeded()
        val message = when (errorCode) {
            AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "Already started"
            AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "Data too large"
            AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "Feature unsupported"
            AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "Internal error"
            AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "Too many advertisers"
            else -> "Failed to start advertising: $errorCode"
        }
        advertisingState = PeripheralAdvertisingState.ERROR
        callback.onAdvertisingStateChange(PeripheralAdvertisingState.ERROR, message) {}
    }

    private fun startPrincipalAdvertising(
        epoch: Long,
        revision: Long,
        advertiser: BluetoothLeAdvertiser,
        settings: AdvertiseSettings,
        data: AdvertiseData,
        scanResponse: AdvertiseData,
    ) {
        lateinit var original: PrincipalAdvertisingSet
        fun ownsAttempt() = principalAdvertising === original &&
            revision == principalAdvertisingRevision && radioEpoch.isCurrent(epoch) &&
            bluetoothLeAdvertiser === advertiser
        original = PrincipalAdvertisingSet(
            advertiser, handler, data, scanResponse, settings.timeout,
            current = { ownsAttempt() && hasRequiredPermissions() },
            released = { if (principalAdvertising === original) principalAdvertising = null },
        )
        principalAdvertising = original
        original.open { outcome ->
            if (!ownsAttempt()) return@open
            val failure = outcome.exceptionOrNull()
            if (failure == null) {
                advertisingState = PeripheralAdvertisingState.ADVERTISING
                callback.onAdvertisingStateChange(PeripheralAdvertisingState.ADVERTISING, null) {}
            } else {
                val code = (failure as? PrincipalAdvertisingSet.StartFailure)?.code
                    ?: AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR
                reportAdvertisingStartFailure(code)
            }
        }
    }

    private fun refreshAdvertisements(epoch: Long) {
        if (Build.VERSION.SDK_INT < 26) return
        val original = principalAdvertising
        val refreshForeign = bitchatAdvertising.captureAdvertisingRefresh()
        handler.post {
            if (!radioEpoch.isCurrent(epoch)) return@post
            original?.refresh()
            refreshForeign()
        }
    }

    private fun captureAdvertisingRadioStopped(): () -> Unit {
        val original = principalAdvertising
        val completeForeignStop = bitchatAdvertising.captureRadioStopped()
        return {
            original?.confirmRadioStopped()
            completeForeignStop()
        }
    }

    fun onAdapterStateChanged(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_ON -> classicDescentReset = false
            BluetoothAdapter.STATE_TURNING_OFF -> {
                bleRadioOff.captureDescent()
                resetPeripheralRadio()
                classicDescentReset = true
            }
            BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_ON -> {
                val adapter = kotlin.runCatching { bluetoothManager.adapter }.getOrNull()
                val liveState = kotlin.runCatching { adapter?.state }.getOrNull()
                // Ignore a delayed Classic broadcast only if this descent has
                // already dropped its old server.
                val restarted = liveState == BluetoothAdapter.STATE_ON ||
                    (state == BluetoothAdapter.STATE_OFF && liveState == BluetoothAdapter.STATE_TURNING_ON)
                if (classicDescentReset && restarted) return
                // Classic OFF can also mean that LE is still running.
                val radioStopped = state == BluetoothAdapter.STATE_OFF &&
                    liveState == BluetoothAdapter.STATE_OFF && kotlin.runCatching {
                        adapter != null && adapter.bluetoothLeAdvertiser == null
                    }.getOrDefault(false)
                resetPeripheralRadio(radioStopped)
            }
            else -> resetPeripheralRadio()
        }
    }

    private fun currentGattServer(epoch: Long): BluetoothGattServer? =
        synchronized(radioEpoch) {
            if (radioEpoch.isCurrent(epoch)) gattServer else null
        }

    private fun resetPeripheralRadio(radioStopped: Boolean = false) {
        val originalAdvertising = principalAdvertising
        val completeAdvertisingStop = if (radioStopped) {
            captureAdvertisingRadioStopped()
        } else {
            bitchatAdvertising.retireRadio()
            null
        }
        // Retire ownership before releasing an old Binder. No callback may
        // repopulate these caches while another server is being created.
        val previous = synchronized(radioEpoch) {
            radioEpoch.advance()
            principalAdvertisingRevision++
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
        if (originalAdvertising == null) {
            kotlin.runCatching { previous.second?.stopAdvertising(advertiseCallback) }
        } else if (!radioStopped) {
            originalAdvertising.close {}
        }
        kotlin.runCatching { restoreAdapterNameIfNeeded() }
        previous.first?.let { original ->
            val outcome = kotlin.runCatching { original.close() }
            bitchatAdvertising.serverClosed(original, outcome)
        }
        completeAdvertisingStop?.invoke()
    }

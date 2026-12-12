    private class CentralDiscovery(
        val withDescriptors: Boolean,
        val handler: Handler?,
        val reply: (Result<List<UniversalBleService>>) -> Unit,
    ) {
        var resultClaimed = false // Discovery monitor only.
    }

    private val centralDiscoveries = java.util.IdentityHashMap<BluetoothGatt, CentralDiscovery>()

    private fun discoveryDisconnected() = createFlutterError(
        UniversalBleErrorCode.DEVICE_DISCONNECTED, "Device Disconnected",
    )

    // False means the framework rejected the submission. The SDK's system-
    // device lookup can still use its original standalone discovery in that case.
    private fun startCentralDiscovery(
        gatt: BluetoothGatt, withDescriptors: Boolean, handler: Handler?,
        clearCache: Boolean, reply: (Result<List<UniversalBleService>>) -> Unit,
    ): Boolean {
        val owner = CentralDiscovery(withDescriptors, handler, reply)
        val refusal = synchronized(centralDiscoveries) {
            when {
                !centralCurrent(gatt) -> discoveryDisconnected()
                centralDiscoveries.containsKey(gatt) ->
                    createFlutterError(UniversalBleErrorCode.FAILED, "Failed to discover services")
                else -> {
                    centralDiscoveries[gatt] = owner
                    null
                }
            }
        }
        if (refusal != null) {
            deliverCentralDiscovery(owner) { Result.failure(refusal) }
            return true
        }
        try {
            val failure = when {
                clearCache && !gatt.refreshGattCache() ->
                    createFlutterError(UniversalBleErrorCode.FAILED, "Failed to clear GATT cache")
                !centralCurrent(gatt) -> discoveryDisconnected()
                else -> null
            }
            if (failure != null) {
                if (takeCentralDiscovery(gatt, owner) != null) {
                    deliverCentralDiscovery(owner) { Result.failure(failure) }
                }
                return true
            }
            if (gatt.discoverServices()) return true
            // A synchronous result or close can already have consumed this request.
            return takeCentralDiscovery(gatt, owner) == null
        } catch (error: Throwable) {
            if (takeCentralDiscovery(gatt, owner) != null) throw error
            return true
        }
    }

    private fun takeCentralDiscovery(
        gatt: BluetoothGatt, expected: CentralDiscovery? = null,
    ): CentralDiscovery? = synchronized(centralDiscoveries) {
        if (expected == null || centralDiscoveries[gatt] === expected) {
            centralDiscoveries.remove(gatt)
        } else null
    }

    private fun deliverCentralDiscovery(
        owner: CentralDiscovery, result: () -> Result<List<UniversalBleService>>?,
    ) {
        val deliver: () -> Unit = {
            // Remove the matching entry before invoking its reply. An exception
            // in one Flutter reply must never strand another native request.
            val outcome = result()
            if (outcome != null) {
                try {
                    owner.reply(outcome)
                } catch (_: Exception) {
                    UniversalBleLogger.logError("Service discovery completion delivery failed")
                }
            }
        }
        // The SDK's synchronous system-device filter waits on a latch.
        // Its local callback must not be posted back to the waiting looper.
        val handler = owner.handler
        if (handler == null) deliver() else handler.post(deliver)
    }

    private fun retireCentralDiscovery(gatt: BluetoothGatt) {
        val owner = takeCentralDiscovery(gatt) ?: return
        deliverCentralDiscovery(owner) { Result.failure(discoveryDisconnected()) }
    }

    private fun retireCentralDiscoveries() {
        val owners = synchronized(centralDiscoveries) {
            centralDiscoveries.values.toList().also { centralDiscoveries.clear() }
        }
        for (owner in owners) deliverCentralDiscovery(owner) { Result.failure(discoveryDisconnected()) }
    }

    override fun discoverServices(
        deviceId: String,
        withDescriptors: Boolean,
        platformConfig: DiscoverServicesPlatformConfig?,
        callback: (Result<List<UniversalBleService>>) -> Unit,
    ) {
        val submitted = try {
            val gatt = gattRegistry.get(deviceId)
            val handler = mainThreadHandler ?: Handler(Looper.getMainLooper())
            val clearCache = platformConfig?.android?.clearGattCache == true
            startCentralDiscovery(gatt, withDescriptors, handler, clearCache, callback)
        } catch (error: FlutterError) {
            callback(Result.failure(error))
            return
        }
        if (!submitted) {
            callback(Result.failure(createFlutterError(
                UniversalBleErrorCode.FAILED, "Failed to discover services",
            )))
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        val owner = synchronized(centralDiscoveries) {
            val request = centralDiscoveries[gatt] ?: return
            if (request.resultClaimed) return
            request.resultClaimed = true
            request
        }
        deliverCentralDiscovery(owner) {
            if (takeCentralDiscovery(gatt, owner) == null) return@deliverCentralDiscovery null
            kotlin.runCatching {
                if (!centralCurrent(gatt)) throw discoveryDisconnected()
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    throw createFlutterError(UniversalBleErrorCode.FAILED, "Failed to discover services")
                }
                val services = gatt.services
                if (!centralCurrent(gatt)) throw discoveryDisconnected()
                setCachedServices(gatt.device.address, services.map { it.uuid.toString() })
                val result = services.map { service ->
                    UniversalBleService(
                        uuid = service.uuid.toString(),
                        characteristics = service.characteristics.map { characteristic ->
                            UniversalBleCharacteristic(
                                uuid = characteristic.uuid.toString(),
                                properties = characteristic.getPropertiesList(),
                                descriptors = if (owner.withDescriptors) {
                                    characteristic.descriptors.map { UniversalBleDescriptor(it.uuid.toString()) }
                                } else emptyList(),
                            )
                        },
                    )
                }
                if (!centralCurrent(gatt)) throw discoveryDisconnected()
                result
            }
        }
    }

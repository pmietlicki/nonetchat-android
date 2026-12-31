    // Android reports both write modes through onCharacteristicWrite.
    // Only the original client can claim the oldest matching ATT operation.
    private fun submitCentralWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        reply: (Result<Unit>) -> Unit,
        submit: () -> Int,
    ) {
        val handler = mainThreadHandler ?: throw writeDisconnected()
        val pending = WriteResultFuture(
            gatt, handler, gatt.device.address, characteristic.uuid.toString(),
            characteristic.service.uuid.toString(), reply,
        )
        synchronized(writeResultFutureList) {
            if (!centralCurrent(gatt)) throw writeDisconnected()
            writeResultFutureList.add(pending)
        }
        // A synchronous callback or a concurrent disconnect can win even
        // when the native call subsequently refuses or throws. Never reply twice.
        val status = try {
            if (!centralCurrent(gatt)) throw writeDisconnected()
            submit()
        } catch (error: Throwable) {
            if (synchronized(writeResultFutureList) { writeResultFutureList.remove(pending) }) {
                throw error
            }
            return
        }
        if (status != BluetoothGatt.GATT_SUCCESS &&
            synchronized(writeResultFutureList) { writeResultFutureList.remove(pending) }
        ) {
            reply(Result.failure(writeFailure(status)))
        }
    }

    private fun writeDisconnected() = createFlutterError(
        UniversalBleErrorCode.DEVICE_DISCONNECTED, "Device Disconnected",
    )

    private fun writeFailure(status: Int) = createFlutterError(
        gattStatusToUniversalBleErrorCode(status), "Failed to write", status.toString(),
    )

    private fun finishCentralWrite(pending: WriteResultFuture, error: FlutterError?) {
        pending.handler.post {
            try {
                val failure = when {
                    error != null -> error
                    mainThreadHandler !== pending.handler || !centralCurrent(pending.gatt) ->
                        writeDisconnected()
                    else -> null
                }
                pending.result(if (failure == null) Result.success(Unit) else Result.failure(failure))
            } catch (e: Exception) {
                UniversalBleLogger.logError("Write completion delivery failed: $e")
            }
        }
    }

    private fun retireCentralWrites(gatt: BluetoothGatt) = retireCentralWrites { it.gatt === gatt }

    private fun retireCentralWrites(matches: (WriteResultFuture) -> Boolean) {
        val retired = synchronized(writeResultFutureList) {
            writeResultFutureList.filter(matches).also { writeResultFutureList.removeAll(it) }
        }
        for (pending in retired) finishCentralWrite(pending, writeDisconnected())
    }

    override fun onCharacteristicWrite(
        gatt: BluetoothGatt?,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (gatt == null) return
        val pending = synchronized(writeResultFutureList) {
            val match = writeResultFutureList.firstOrNull {
                it.gatt === gatt && it.deviceId == gatt.device.address &&
                    it.characteristicId == characteristic.uuid.toString() &&
                    it.serviceId == characteristic.service?.uuid?.toString()
            } ?: return
            writeResultFutureList.remove(match)
            match
        }
        val failure = when {
            status != BluetoothGatt.GATT_SUCCESS -> writeFailure(status)
            !centralCurrent(gatt) -> writeDisconnected()
            else -> null
        }
        finishCentralWrite(pending, failure)
    }

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        if (!centralCurrent(gatt)) return
        val originalValue = value.copyOf()
        mainThreadHandler?.post {
            if (!centralCurrent(gatt)) return@post
            callbackChannel?.onValueChanged(
                deviceIdArg = gatt.device.address,
                characteristicIdArg = characteristic.uuid.toString(),
                valueArg = originalValue,
                timestampArg = System.currentTimeMillis(),
            ) {}
        }
    }

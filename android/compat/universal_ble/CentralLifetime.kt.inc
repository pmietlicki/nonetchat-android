    // One job per original GATT. Its handler survives engine detachment; the
    // existing SDK fallback timer owns the same job, never a newer address.
    private class CentralCloseJob(val handler: Handler) {
        val waiting = mutableListOf<(Result<Unit>) -> Unit>()
        var result: Result<Unit>? = null
        var inProgress = false
        var disconnectFailure: Throwable? = null
        var statePosted = false
    }
    // Keep completed object observations weakly: duplicate late callbacks must
    // not submit close again, and no address history survives its SDK object.
    private val centralCloses = java.util.WeakHashMap<BluetoothGatt, CentralCloseJob>()

    private fun centralCurrent(gatt: BluetoothGatt): Boolean =
        gattRegistry.find(gatt.device.address) === gatt && !closingGatts.contains(gatt) &&
            // Native close can finish before its final state reaches main.
            // The original job permanently retires that SDK object's bytes.
            synchronized(centralCloses) { !centralCloses.containsKey(gatt) }

    private fun centralJob(gatt: BluetoothGatt): CentralCloseJob = synchronized(centralCloses) {
        centralCloses.getOrPut(gatt) {
            CentralCloseJob(mainThreadHandler ?: Handler(Looper.getMainLooper()))
        }
    }

    // Private existing host-channel operation. The caller's BLE reservation
    // excludes another owner of this address until this actual SDK close ends.
    private fun closeCentral(deviceId: String, done: (Result<Unit>) -> Unit) {
        val gatt = gattRegistry.find(deviceId)
        if (gatt == null) { done(Result.success(Unit)); return }
        val job = centralJob(gatt)
        synchronized(job) {
            val previous = job.result
            if (previous?.isSuccess == true) { done(previous); return }
            job.waiting.add(done) // Own before disconnect/close can call back.
            if (previous?.isFailure == true) {
                job.result = null // Explicit same-original retry only.
                if (finishCentralClose(gatt)) {
                    postCentralDisconnected(gatt, BluetoothGatt.GATT_SUCCESS, false)
                }
                return
            }
        }
        if (!closingGatts.contains(gatt)) {
            try { cleanConnection(gatt) } catch (_: Throwable) {
                // The original fallback still drains it; report its first
                // disconnect failure only after the actual close observation.
            }
        }
    }

    private fun finishCentralClose(gatt: BluetoothGatt): Boolean {
        val job = centralJob(gatt)
        val outcome: Result<Unit>
        synchronized(job) {
            job.result?.let { return it.isSuccess }
            if (job.inProgress) return false
            job.inProgress = true // Own before a synchronous SDK callback.
            closingGatts.add(gatt)
        }
        outcome = kotlin.runCatching { gatt.close() }
        synchronized(job) {
            job.result = outcome // Commit before replies or SDK reentrancy.
            job.inProgress = false
        }
        // A failed close keeps the GATT, registry and job for explicit Retry.
        if (outcome.isSuccess) closingGatts.remove(gatt)
        else job.handler.post { answerCentralClose(job, outcome) }
        return outcome.isSuccess
    }

    private fun answerCentralClose(job: CentralCloseJob, outcome: Result<Unit>) {
        val replies = synchronized(job) {
            job.waiting.toList().also { job.waiting.clear() }
        }
        val failure = job.disconnectFailure
        val reported = if (outcome.isSuccess && failure != null)
            Result.failure<Unit>(failure) else outcome
        replies.forEach { reply -> kotlin.runCatching { reply(reported) } }
    }

    private fun postCentralDisconnected(gatt: BluetoothGatt, status: Int, wasConnected: Boolean) {
        val job = centralJob(gatt)
        synchronized(job) {
            if (job.statePosted) return
            job.statePosted = true
        }
        job.handler.post {
            try {
                if (gattRegistry.find(gatt.device.address) === gatt) {
                    callbackChannel?.onConnectionChanged(
                        gatt.device.address, false, status.parseHciErrorCode(),
                        status.toConnectionErrorCode(wasConnected), status.toGattErrorCode(),
                    ) {}
                }
            } finally {
                gattRegistry.remove(gatt) // Identity removal preserves a replacement.
                // Answer last, as disconnect() does: the caller may connect this
                // address at once, and connect() refuses one still registered.
                answerCentralClose(job, Result.success(Unit))
            }
        }
    }

package com.navideck.universal_ble

/** One original service on a borrowed GATT server, not a server owner.
 * addService(true) only submits; added() must come from the original SDK
 * callback and exact service object. All entry points share the peripheral
 * handler. The caller must close advertising and links before close().
 * The future SDK binding must retain the original server/epoch and permissions
 * in these callbacks. This primitive installs neither a service nor a radio.
 */
class OwnedGattService<H : Any>(
    private val service: H,
    private val current: () -> Boolean,
    private val findService: () -> H?,
    private val submitAdd: (H) -> Boolean,
    private val submitRemove: (H) -> Boolean,
    onClosed: () -> Unit,
) {
    private var acquired = false
    // Both SDK operations share the same original-callback acquisition/drain
    // contract. GATT removal is synchronous and has no stopped callback.
    private val acquisition = OwnedAdvertisingSet<H>(
        current = { current() && (!acquired || findService() === service) },
        submitStart = start@ { operation ->
            val eligible = try {
                findService() == null && current() && !operation.retired
            } catch (_: Throwable) { false }
            if (!eligible) {
                operation.started(null, IllegalStateException("GATT service unavailable"))
                return@start
            }
            // A thrown SDK call is uncertain: the original engine retains it.
            if (!submitAdd(service)) {
                operation.started(null, IllegalStateException("GATT service refused"))
            }
        },
        submitStop = { original, operation ->
            if (findService() === original) {
                check(submitRemove(original)) { "GATT service removal refused" }
                check(findService() !== original) { "GATT service still registered" }
            }
            // The original add callback has already drained. Confirmed absence
            // cannot remove or acquire another generation's service.
            operation.stopped(original)
        },
        onClosed = onClosed,
    )

    val retired: Boolean get() = acquisition.retired
    val closed: Boolean get() = acquisition.closed
    val firstStopError: Throwable? get() = acquisition.firstStopError

    fun open(done: (Result<H>) -> Unit) = acquisition.open(done)

    fun added(reported: H, error: Throwable? = null) {
        if (reported === service && !acquisition.closed) {
            // Android's onServiceAdded caches the original pending object even
            // on failure. Own that possible acquisition before any cleanup.
            acquired = true
            acquisition.started(service, error)
        }
    }

    fun confirmRadioStopped() = acquisition.confirmRadioStopped()
    fun close(done: (Result<Unit>) -> Unit) = acquisition.close(done)
    fun retryClose(done: (Result<Unit>) -> Unit) = acquisition.retryClose(done)
}

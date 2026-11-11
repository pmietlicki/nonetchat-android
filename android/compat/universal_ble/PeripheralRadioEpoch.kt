package com.navideck.universal_ble

/** A GATT server owns its callbacks only until its radio lifetime is retired.
 * Callers serialize native cache changes on this same monitor. A posted reply
 * must check again when it runs, after leaving the Binder callback thread.
 */
class PeripheralRadioEpoch {
    private var epoch = 0L

    @Synchronized
    fun advance(): Long = ++epoch

    @Synchronized
    fun capture(): Long = epoch

    @Synchronized
    fun isCurrent(token: Long): Boolean = token == epoch
}

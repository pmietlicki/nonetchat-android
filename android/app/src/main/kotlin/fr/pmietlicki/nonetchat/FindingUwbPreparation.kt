package fr.pmietlicki.nonetchat

import com.google.android.gms.nearby.uwb.RangingParameters

internal data class FindingUwbChannel(val number: Int, val preamble: Int) {
    init { require(number > 0 && preamble > 0) }
}

/** SDK facts only, never a remote permission or a substitute for the live owner. */
internal class FindingUwbCapabilityFacts(val distance: Boolean, val background: Boolean,
    configIds: Collection<Int>, channels: Collection<Int>, rates: Collection<Int>) {
    private val configurations = configIds.toSet()
    private val channels = channels.toSet()
    private val updateRates = rates.toSet()
    fun supports(backgroundRequired: Boolean): Boolean = distance &&
        (!backgroundRequired || background) &&
        RangingParameters.UwbConfigId.CONFIG_ID_4 in configurations &&
        RangingParameters.RangingUpdateRate.AUTOMATIC in updateRates
    fun supports(channel: FindingUwbChannel): Boolean = channel.number in channels
}

/** One-session local address. Callers cannot mutate the retained parameters. */
internal class FindingUwbLocalParameters(address: ByteArray,
    val channel: FindingUwbChannel, val background: Boolean) {
    private val ownedAddress: ByteArray
    init {
        require(address.size == 2 || address.size == 8)
        ownedAddress = address.copyOf()
    }
    val address get() = ownedAddress.copyOf()
}

/** Implementations retain/wait the original SDK Tasks, without cancellation. */
internal interface FindingUwbPreparationBackend {
    suspend fun available(): Boolean
    suspend fun capabilities(): FindingUwbCapabilityFacts
    suspend fun localAddress(): ByteArray
    suspend fun complexChannel(): FindingUwbChannel
}

/** Constructor reserves metadata only. The enclosing host publishes its one
 * preparation Future before invoking this method and retains it through native
 * cleanup, including a late completion. No ranging or permission prompt here.
 * retire must be invoked on native policy/lifecycle/option loss, even while a
 * Task is blocked; restoring the option cannot revive this original gesture. */
internal class FindingUwbPreparation(private val backend: FindingUwbPreparationBackend,
    private val allowed: () -> Boolean, private val backgroundRequired: () -> Boolean,
    private val controller: Boolean, private val offeredChannel: FindingUwbChannel? = null) {
    private var attempted = false
    private var retired = false
    private var prepared: FindingUwbLocalParameters? = null
    init { require(controller == (offeredChannel == null)) }
    val current: Boolean get() {
        if (retired) return false
        if (!(try { allowed() } catch (_: Exception) { false })) retire()
        return !retired
    }
    val parameters get() = if (current) prepared else null
    fun retire() { retired = true; prepared = null }

    suspend fun prepare(): FindingUwbLocalParameters {
        check(!attempted) // No second metadata read or replacement session.
        attempted = true
        try {
            check(current)
            val available = backend.available()
            check(current && available)
            val capabilities = backend.capabilities()
            fun recheck() {
                check(current && capabilities.supports(backgroundRequired()))
            }
            recheck()
            val address = backend.localAddress()
            recheck()
            require(address.size == 2 || address.size == 8)
            val ownedAddress = address.copyOf() // Before another asynchronous SDK call.
            val channel = if (controller) backend.complexChannel() else offeredChannel!!
            recheck()
            check(capabilities.supports(channel))
            return FindingUwbLocalParameters(ownedAddress, channel, capabilities.background)
                .also { prepared = it }
        } catch (_: Exception) {
            retire()
            throw IllegalStateException("UWB preparation unavailable")
        }
    }
}

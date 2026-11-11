package fr.pmietlicki.nonetchat

import com.google.android.gms.nearby.uwb.UwbClient
import com.google.android.gms.tasks.Task
import java.util.concurrent.Executor

/** Public pinned UwbClient metadata only. The host creates the appropriate
 * controller/controlee client after its native permission and option checks.
 * Reading the address/channel never starts ranging or asks for permission. */
internal class FindingGoogleUwbPreparation(private val createClient: () -> UwbClient,
    private val executor: Executor) : FindingUwbPreparationBackend {
    constructor(client: UwbClient, executor: Executor) : this({ client }, executor)
    private var client: UwbClient? = null
    val originalClient get() = checkNotNull(client)
    private fun bound() = client ?: createClient().also { client = it }
    private suspend fun <T : Any> read(task: Task<T>): T =
        awaitFindingGoogleUwbTask(task, executor) { checkNotNull(it.result) }
    override suspend fun available(): Boolean = read(bound().isAvailable())
    override suspend fun capabilities(): FindingUwbCapabilityFacts {
        val facts = read(bound().rangingCapabilities)
        return FindingUwbCapabilityFacts(facts.supportsDistance(), facts.hasBackgroundRangingSupport(),
            facts.supportedConfigIds, facts.supportedChannels, facts.supportedRangingUpdateRates)
    }
    override suspend fun localAddress(): ByteArray {
        val address = read(bound().localAddress).address
        check(address.size == 2 || address.size == 8)
        return address.copyOf()
    }
    override suspend fun complexChannel(): FindingUwbChannel {
        val channel = read(bound().complexChannel)
        return FindingUwbChannel(channel.channel, channel.preambleIndex)
    }
}

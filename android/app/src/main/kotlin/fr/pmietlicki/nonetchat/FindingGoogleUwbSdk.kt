package fr.pmietlicki.nonetchat

import com.google.android.gms.nearby.uwb.RangingParameters
import com.google.android.gms.nearby.uwb.RangingPosition
import com.google.android.gms.nearby.uwb.RangingSessionCallback
import com.google.android.gms.nearby.uwb.UwbClient
import com.google.android.gms.nearby.uwb.UwbComplexChannel
import com.google.android.gms.nearby.uwb.UwbDevice
import com.google.android.gms.tasks.Task
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** Original prepared peer only. The host obtains local parameters/capabilities
 * under its already authorized owner; this adapter never asks permission. */
internal class FindingUwbRadioParameters(peerAddress: ByteArray, sessionKey: ByteArray,
    val channel: Int, val preamble: Int) {
    private val peer = boundedCopy(peerAddress, setOf(2, 8))
    private val key = boundedCopy(sessionKey, setOf(16))
    init { require(channel > 0 && preamble > 0) }
    val peerAddress get() = peer.copyOf()
    val sessionKey get() = key.copyOf()
    companion object {
        private fun boundedCopy(value: ByteArray, lengths: Set<Int>): ByteArray {
            require(value.size in lengths)
            return value.copyOf()
        }
    }
}

/** Public Google UwbClient 19.2.0, already in the app's Nearby runtime graph.
 * Every call captures its actual Task before returning an idempotent awaiter.
 * The original peer/callback cannot be replaced by another session or address. */
internal class FindingGoogleUwbSdk(private val client: UwbClient,
    configuration: FindingUwbRadioParameters, private val executor: Executor) : FindingUwbSdk {
    private val peer = configuration.peerAddress
    private val parameters = RangingParameters.Builder()
        .setUwbConfigId(RangingParameters.UwbConfigId.CONFIG_ID_4)
        .setSessionId(RangingParameters.SESSION_ID_UNSET)
        .setSessionKeyInfo(configuration.sessionKey)
        .setComplexChannel(UwbComplexChannel.Builder().setChannel(configuration.channel)
            .setPreambleIndex(configuration.preamble).build())
        .setRangingUpdateRate(RangingParameters.RangingUpdateRate.AUTOMATIC)
        .addPeerDevice(UwbDevice.createForAddress(peer.copyOf()))
        .build()
    @Volatile private var observer: FindingUwbSdkObserver? = null
    private fun withPeer(device: UwbDevice, action: (FindingUwbSdkObserver) -> Unit) {
        val original = observer ?: return
        try {
            if (!device.address.address.contentEquals(peer)) original.failed()
            else action(original)
        } catch (_: Exception) { original.failed() }
    }
    private val callback = object : RangingSessionCallback {
        override fun onRangingInitialized(device: UwbDevice) = withPeer(device) { it.initialized() }
        override fun onRangingResult(device: UwbDevice, position: RangingPosition) = withPeer(device) {
            // Missing range is not a zero-distance fix. AoA remains in the raw
            // antenna frame until a separate, verified screen projection.
            val distance = position.distance ?: return@withPeer
            it.reading(FindingUwbRawReading(distance.value.toDouble(),
                position.azimuth?.value?.toDouble(), position.elevation?.value?.toDouble(),
                position.elapsedRealtimeNanos))
        }
        override fun onRangingSuspended(device: UwbDevice, reason: Int) =
            withPeer(device) { it.suspended() }
    }

    override fun start(observer: FindingUwbSdkObserver): FindingUwbSdkCall {
        check(this.observer == null)
        this.observer = observer // Before a synchronous/partial SDK completion.
        return call(client.startRanging(parameters, callback))
    }
    override fun stop(observer: FindingUwbSdkObserver): FindingUwbSdkCall {
        check(this.observer === observer)
        return call(client.stopRanging(callback))
    }
    private fun call(task: Task<Void>): FindingUwbSdkCall = FindingUwbSdkCall {
        awaitFindingGoogleUwbTask(task, executor) { Unit }
    }
}

/** Non-cancelling wait shared by metadata reads and original ranging calls.
 * Owners retain their actual Task/caller Future until the native drain. */
internal suspend fun <T, R> awaitFindingGoogleUwbTask(task: Task<T>, executor: Executor,
    read: (Task<T>) -> R): R = suspendCoroutine { continuation ->
    val completed = AtomicBoolean(false)
    try {
        task.addOnCompleteListener(executor) { result ->
            if (completed.compareAndSet(false, true)) {
                val value = try {
                    check(result.isSuccessful)
                    read(result)
                } catch (_: Exception) {
                    continuation.resumeWithException(IllegalStateException("UWB SDK operation failed"))
                    return@addOnCompleteListener
                }
                continuation.resume(value)
            }
        }
    } catch (_: Exception) {
        if (completed.compareAndSet(false, true)) continuation.resumeWithException(
            IllegalStateException("UWB SDK completion unavailable"))
    }
}

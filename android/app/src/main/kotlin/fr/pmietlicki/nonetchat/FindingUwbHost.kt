package fr.pmietlicki.nonetchat

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.nearby.Nearby
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.security.SecureRandom
import java.util.concurrent.Executor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

/** One optional native participation, OFF at construction. FindingPlugin must
 * authenticate its original messenger/host/account before every entry point.
 * hostCurrent checks that binding only, so cleanup remains callable after
 * eligibility or permission withdrawal. live checks positive admission.
 * The indication port must check the exact original notification and precise
 * text, not merely another notice or a remembered boolean. No permission dialog,
 * capture, background location or automatic restart is performed here. */
internal class FindingUwbHost(private val context: Context,
    private val scope: CoroutineScope, private val hostCurrent: (FindingUwbScope) -> Boolean,
    private val indication: FindingUwbIndication,
    private val retain: () -> Unit, private val release: () -> Unit,
    private val emit: (String, Map<String, Any>) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executor { check(handler.post(it)) }
    private var activity: Activity? = null
    private var lifecycle: Lifecycle? = null
    private var view: View? = null
    private val gate = FindingUwbGate({ SystemClock.elapsedRealtime() })
    private var output: Output? = null
    val optionRevision get() = gate.revision
    val owned get() = output != null
    val optionEnabled get() = gate.enabled
    val canPrepare get() = gate.enabled && permitted()
    val supported get() = try { Build.VERSION.SDK_INT >= 34 &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_UWB) }
        catch (_: Exception) { false }
    private class Output(val binding: FindingUwbScope, val window: FindingSearchWindow,
        val key: ByteArray, val offeredAddress: ByteArray?, val offeredChannel: FindingUwbChannel?,
        val preciseBody: String?) {
        lateinit var participant: FindingUwbParticipant
        var prepared = false
        var background: Boolean? = null
        var retired = false
        var preciselyIndicated = false
        var indicationFenceFailure: Exception? = null
        var retained = false
        var timer: Runnable? = null
        var cleanup: FindingCleanup? = null
        var participantCloseAttempt = -1
    }
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { checkPolicy() }
    private val observer = object : DefaultLifecycleObserver {
        override fun onPause(owner: LifecycleOwner) { backgrounded() }
        override fun onStop(owner: LifecycleOwner) { backgrounded() }
        override fun onDestroy(owner: LifecycleOwner) { detach() }
    }
    private fun visible(): Boolean {
        val host = activity ?: return false
        return !host.isFinishing && !host.isDestroyed && host.hasWindowFocus() &&
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
    }
    private fun backgrounded() {
        output?.takeIf { it.binding.controller }?.let { end(it) }
        checkPolicy()
    }
    private fun permitted(): Boolean = try {
        Build.VERSION.SDK_INT >= 34 && supported && DiscoverySettings(context).eligible &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.UWB_RANGING) ==
                PackageManager.PERMISSION_GRANTED &&
            GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    } catch (_: Exception) { false }
    private fun live(owned: Output): Boolean = try {
        output === owned && !owned.retired && gate.current(owned.binding) &&
            owned.window.current && hostCurrent(owned.binding) && permitted() &&
            (if (owned.binding.controller) visible() else indication.current(owned.binding) &&
                (!owned.preciselyIndicated || indication.preciselyIndicated(owned.binding)) &&
                (visible() || owned.background != false))
    } catch (_: Exception) { false }
    fun setEnabled(value: Boolean): Long {
        val revision = gate.setEnabled(value)
        if (!value) output?.let { end(it) }
        return revision
    }
    fun attach(host: Activity) {
        detach()
        activity = host; lifecycle = (host as? LifecycleOwner)?.lifecycle
        view = host.window.decorView
        view?.viewTreeObserver?.addOnWindowFocusChangeListener(focusListener)
        lifecycle?.addObserver(observer)
    }
    fun detach() {
        view?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        lifecycle?.removeObserver(observer)
        activity = null; lifecycle = null; view = null
        checkPolicy()
    }
    fun checkPolicy() { output?.takeIf { !live(it) }?.let { end(it) } }
    fun retireAll() { output?.let { end(it) } }
    fun retireTargets() { output?.takeIf { !it.binding.controller }?.let { end(it) } }
    private fun echo(owned: Output, state: String) = owned.binding.fields +
        mapOf("version" to 1, state to true, "sequence" to owned.window.sequence)
    private fun integer(call: MethodCall, name: String): Long {
        val raw = call.argument<Any>(name)
        require(raw is Int || raw is Long)
        return (raw as Number).toLong()
    }
    private fun bytes(call: MethodCall, name: String, lengths: Set<Int>): ByteArray {
        val raw = call.argument<ByteArray>(name) ?: error("Missing UWB parameter")
        require(raw.size in lengths)
        return raw.copyOf()
    }
    private fun matching(binding: FindingUwbScope) = output?.takeIf {
        it.binding.matches(binding)
    } ?: error("Foreign UWB participant")
    private fun schedule(owned: Output) {
        owned.timer?.let { handler.removeCallbacks(it) }
        val remaining = owned.window.remaining
        if (remaining == 0L) { end(owned); return }
        val task = Runnable { if (live(owned)) schedule(owned) else end(owned) }
        owned.timer = task
        // Existing finding policy observation/renewal cadence, active owner only.
        handler.postDelayed(task, minOf(10_000L, remaining))
    }
    private fun fence(owned: Output) {
        gate.retire(owned.binding)
        owned.retired = true
        owned.participant.retire()
        owned.timer?.let { handler.removeCallbacks(it) }; owned.timer = null
        if (!owned.binding.controller) {
            try { indication.retire(owned.binding) }
            catch (error: Exception) { owned.indicationFenceFailure = error }
        }
    }
    private fun end(owned: Output) {
        if (owned.retired) return
        fence(owned)
        close(owned, null, 0)
        try { emit("uwbEnded", owned.binding.fields) } catch (_: Exception) { /* Fenced. */ }
    }
    private suspend fun drainCallbacks() {
        val barrier = CompletableDeferred<Unit>()
        executor.execute { barrier.complete(Unit) }
        barrier.await()
    }
    private fun close(owned: Output, result: MethodChannel.Result?, attempt: Int?): Deferred<Unit> {
        fence(owned)
        val cleanup = owned.cleanup ?: FindingCleanup(scope) {
            if (!owned.participant.closed) {
                check(owned.participantCloseAttempt < Int.MAX_VALUE)
                owned.participant.close(++owned.participantCloseAttempt).await()
                check(owned.participant.closed)
            }
            if (!owned.binding.controller) indication.close(owned.binding)
            owned.key.fill(0); owned.offeredAddress?.fill(0)
            gate.release(owned.binding)
            if (output === owned) output = null
            if (owned.retained) { release(); owned.retained = false }
        }.also { owned.cleanup = it }
        val job = cleanup.request(attempt)
        scope.launch {
            try { job.await(); result?.success(echo(owned, "closed")) }
            catch (_: Exception) { result?.error("UNAVAILABLE", "UWB release unconfirmed", null) }
        }
        return job
    }

    /** Parent indication cleanup must await this before removing its notice. */
    fun drainTarget(indication: Map<String, Any>): Deferred<Unit>? =
        output?.takeIf { it.binding.matchesTargetIndication(indication) }
            ?.let { close(it, null, null) }

    fun handle(call: MethodCall, binding: FindingUwbScope, result: MethodChannel.Result) {
        check(hostCurrent(binding))
        val clockAtRequest = SystemClock.elapsedRealtime()
        when (call.method) {
            "prepareUwb" -> prepare(call, binding, clockAtRequest, result)
            "startUwb" -> {
                val owned = matching(binding)
                check(binding.optionRevision == gate.revision)
                check(owned.prepared && live(owned))
                require(!(call.arguments as Map<*, *>).containsKey("sessionKey"))
                val address = if (binding.controller) bytes(call, "peerAddress", setOf(2, 8))
                    else {
                        require(!(call.arguments as Map<*, *>).containsKey("peerAddress"))
                        checkNotNull(owned.offeredAddress)
                    }
                val start = owned.participant.start(address, owned.key)
                scope.launch {
                    try {
                        start.await(); check(live(owned))
                        result.success(echo(owned, "started") + mapOf("clockAtRequestMs" to clockAtRequest))
                    } catch (_: Exception) {
                        end(owned)
                        result.error("UNAVAILABLE", "UWB unavailable", null)
                    }
                }
            }
            "renewUwb" -> {
                val owned = matching(binding)
                check(binding.optionRevision == gate.revision)
                check(owned.prepared && live(owned) && owned.participant.renew(integer(call, "sequence"),
                    integer(call, "remainingMs"), integer(call, "deadlineMs")))
                gate.renew(binding, integer(call, "deadlineMs"))
                schedule(owned)
                result.success(echo(owned, "renewed") + mapOf("clockAtRequestMs" to clockAtRequest))
            }
            "fenceUwb" -> {
                output?.takeIf { it.binding.matches(binding) }?.let { close(it, null, 0) }
                result.success(binding.fields + mapOf("version" to 1, "retired" to true))
            }
            "closeUwb" -> {
                val owned = output
                if (owned == null) result.success(binding.fields + mapOf("version" to 1, "closed" to true))
                else {
                    check(owned.binding.matches(binding))
                    close(owned, result, call.argument<Int>("attempt") ?: error("Missing UWB close attempt"))
                }
            }
            else -> error("Unknown UWB method")
        }
    }
    private fun prepare(call: MethodCall, binding: FindingUwbScope,
        clockAtRequest: Long, result: MethodChannel.Result) {
        val fields = call.arguments as Map<*, *>
        check(binding.optionRevision == gate.revision)
        val offeredAddress: ByteArray?
        val offeredKey: ByteArray?
        val offeredChannel: FindingUwbChannel?
        val preciseBody: String?
        if (binding.controller) {
            require(listOf("peerAddress", "sessionKey", "channel", "preamble").none { fields.containsKey(it) })
            offeredAddress = null; offeredKey = null; offeredChannel = null
            preciseBody = null
        } else {
            offeredAddress = bytes(call, "peerAddress", setOf(2, 8))
            offeredKey = bytes(call, "sessionKey", setOf(16))
            val channel = integer(call, "channel"); val preamble = integer(call, "preamble")
            require(channel in 1..Int.MAX_VALUE.toLong() && preamble in 1..Int.MAX_VALUE.toLong())
            offeredChannel = FindingUwbChannel(channel.toInt(), preamble.toInt())
            preciseBody = (call.argument<String>("preciseBody") ?: "").also {
                // Same presentation budget as FindingPlugin's search labels.
                require(it.isNotBlank() && it.length <= 256)
            }
        }
        val existing = output
        val owned = if (existing != null) {
            check(existing.binding.matches(binding) && live(existing) &&
                existing.window.sequence == integer(call, "sequence"))
            if (!binding.controller) {
                check(offeredAddress.contentEquals(existing.offeredAddress) && offeredKey.contentEquals(existing.key))
                check(offeredChannel == existing.offeredChannel && preciseBody == existing.preciseBody)
            }
            existing
        } else {
            check(gate.enabled && permitted() && hostCurrent(binding) &&
                (if (binding.controller) visible() else indication.current(binding)))
            val deadline = integer(call, "deadlineMs")
            val window = FindingSearchWindow(integer(call, "sequence"), integer(call, "remainingMs"),
                deadline) { SystemClock.elapsedRealtime() }
            val key = offeredKey ?: ByteArray(16).also { SecureRandom().nextBytes(it) }
            val fresh = Output(binding, window, key, offeredAddress, offeredChannel, preciseBody)
            val metadata = FindingGoogleUwbPreparation({
                check(live(fresh))
                if (binding.controller) Nearby.getUwbControllerClient(context)
                else Nearby.getUwbControleeClient(context)
            }, executor)
            val preparation = FindingUwbPreparation(metadata, { live(fresh) }, { !visible() },
                binding.controller, offeredChannel)
            fresh.participant = FindingUwbParticipant(scope, preparation, window, { live(fresh) },
                createBackend = { configuration ->
                    FindingUwbSdkBackend(FindingGoogleUwbSdk(metadata.originalClient, configuration, executor),
                        executor, { SystemClock.elapsedRealtimeNanos() }, { live(fresh) },
                        onReading = { sample ->
                            if (binding.controller && live(fresh) && fresh.participant.admitsSample()) {
                                emit("uwbReading", echo(fresh, "observed") + mapOf(
                                    "distanceMeters" to sample.distance, "sampleNanos" to sample.observedNanos))
                            }
                        }, onEnded = { end(fresh) })
                }, drainCallbacks = { drainCallbacks() }, beforePrepare = {
                    if (!binding.controller) {
                        indication.prepare(binding, checkNotNull(fresh.preciseBody)) { live(fresh) }
                        check(live(fresh) && indication.preciselyIndicated(binding))
                        fresh.preciselyIndicated = true
                        check(live(fresh))
                    }
                })
            gate.reserve(binding, deadline)
            output = fresh // Before retention, client construction or any SDK Task.
            try { retain(); fresh.retained = true }
            catch (error: Exception) { end(fresh); throw error }
            schedule(fresh)
            fresh
        }
        val preparing = owned.participant.prepare()
        scope.launch {
            try {
                val local = preparing.await()
                owned.background = local.background
                check(live(owned))
                if (offeredChannel != null) check(local.channel == offeredChannel)
                owned.prepared = true
                val parameters = mapOf("localAddress" to local.address, "channel" to local.channel.number,
                    "preamble" to local.channel.preamble, "screenDirection" to false,
                    "clockAtRequestMs" to clockAtRequest)
                result.success(echo(owned, "prepared") + parameters +
                    (if (binding.controller) mapOf("sessionKey" to owned.key.copyOf()) else emptyMap()))
            } catch (_: Exception) {
                end(owned)
                result.error("UNAVAILABLE", "UWB preparation unavailable", null)
            }
        }
    }
}

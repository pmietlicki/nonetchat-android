package fr.pmietlicki.nonetchat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred

/** A local option gesture, never a received search or ranging permission.
 * The host reserves this owner before start. Its port factory reserves metadata
 * only; launch owns callback registration and any partial Android permission IO.
 * Closing fences/drains that callback scope, not the global system dialogue. */
internal interface FindingUwbPermissionPort {
    fun readyToAsk(): Boolean
    fun granted(): Boolean
    fun observer(identity: Any, result: (Any, Boolean) -> Unit): FindingUwbPermissionObserver
}
internal interface FindingUwbPermissionObserver {
    fun launch()
    suspend fun close()
}

internal class FindingUwbPermissionRequest(scope: CoroutineScope,
    private val port: FindingUwbPermissionPort, private val current: () -> Boolean,
    private val drainCallbacks: suspend () -> Unit) {
    private val identity = Any()
    private val result = CompletableDeferred<Boolean>()
    private var observer: FindingUwbPermissionObserver? = null
    private var started = false
    private var launching = false
    private var observed = false
    private var callbackAccepted = false
    private var retired = false
    var closed = false
        private set
    private val cleanup = FindingCleanup(scope) {
        observer?.close()
        drainCallbacks()
        closed = true
    }
    private fun live(): Boolean = try { !retired && !closed && current() }
        catch (_: Exception) { false }
    private fun completeObservation() {
        if (launching || !observed || result.isCompleted) return
        val accepted = try { callbackAccepted && live() && port.granted() && live() }
            catch (_: Exception) { false }
        if (!accepted) retired = true
        result.complete(accepted)
    }
    /** The completed Future is an observation, never perpetual authority. */
    val accepted: Boolean get() {
        if (!observed || !callbackAccepted) return false
        val value = try { live() && port.granted() && live() }
            catch (_: Exception) { false }
        if (!value) retired = true
        return value
    }
    fun start(): Deferred<Boolean> {
        if (started) return result
        started = true // The original result exists before any port call.
        try {
            if (!live() || !port.readyToAsk() || !live()) {
                retire(); return result
            }
            if (port.granted()) {
                observed = true
                callbackAccepted = true
                completeObservation()
                return result
            }
            val owned = port.observer(identity) { original, accepted ->
                if (original === identity && !observed) {
                    observed = true
                    callbackAccepted = accepted
                    completeObservation()
                }
            }
            observer = owned // Before registration, request or inline callback.
            if (!live()) { retire(); return result }
            launching = true
            try { owned.launch() }
            finally { launching = false }
            if (!live()) retire() else completeObservation()
        } catch (_: Exception) {
            // An inline positive callback followed by a partial launch failure
            // cannot publish success before the original launch has returned.
            launching = false
            retire()
        }
        return result
    }
    fun retire() {
        retired = true
        result.complete(false)
    }
    fun close(attempt: Int? = null): Deferred<Unit> {
        retire()
        return cleanup.request(attempt)
    }
}

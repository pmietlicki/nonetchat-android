package fr.pmietlicki.nonetchat

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewTreeObserver
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One local seeker's optional output, never a target notification purpose.
 * The original FindingPlugin authenticates the engine/account binding first.
 * Focus/lifecycle fences are native, including while Dart or audio IO waits. */
internal class FindingFeedbackHost(private val context: Context,
    private val scope: CoroutineScope, private val retain: () -> Unit,
    private val release: () -> Unit,
    private val emit: (String, Map<String, Any>) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val focused = AtomicBoolean(false)
    private var activity: Activity? = null
    private var lifecycle: Lifecycle? = null
    private var view: View? = null
    private var output: Output? = null
    val owned get() = output != null
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { on ->
        focused.set(on && visible())
        if (!focused.get()) stopForPolicy()
    }
    private val observer = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) { focused.set(visible()) }
        override fun onPause(owner: LifecycleOwner) { focused.set(false); stopForPolicy() }
        override fun onStop(owner: LifecycleOwner) { focused.set(false); stopForPolicy() }
        override fun onDestroy(owner: LifecycleOwner) { detach() }
    }
    private class Output(val binding: Map<String, Any>, val sound: Boolean,
        val haptic: Boolean, val window: FindingFeedbackWindow) {
        val current = AtomicBoolean(true)
        val pulse = AtomicReference<FindingFeedbackPulse?>(null)
        val audioUntil = AtomicLong(0)
        val mutex = Mutex()
        var player: FindingFeedbackPlayer? = null // IO mutex only.
        var playerBand: Int? = null // IO mutex only.
        var worker: Job? = null
        var dirty = false
        var timer: Runnable? = null
        var nextHaptic = 0L
        var reply: MethodChannel.Result? = null
        var replyState = "prepared"
        var replySequence = -1L
        var cleanup: FindingCleanup? = null
        var closed = false
    }

    private fun visible(): Boolean {
        val host = activity ?: return false
        return !host.isFinishing && !host.isDestroyed && host.hasWindowFocus() &&
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
    }
    private fun ready(): Boolean = try {
        focused.get() && visible() && DiscoverySettings(context).eligible
    } catch (_: Exception) { false }
    fun attach(host: Activity) {
        detach()
        activity = host
        lifecycle = (host as? LifecycleOwner)?.lifecycle
        view = host.window.decorView
        view?.viewTreeObserver?.addOnWindowFocusChangeListener(focusListener)
        lifecycle?.addObserver(observer)
        focused.set(visible())
    }
    fun detach() {
        focused.set(false)
        stopForPolicy()
        view?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        lifecycle?.removeObserver(observer)
        activity = null; lifecycle = null; view = null
    }
    private fun echo(owned: Output, state: String) = owned.binding +
        mapOf("version" to 1, state to true, "sequence" to owned.window.sequence)
    private fun matching(binding: Map<String, Any>) = output?.takeIf {
        !it.closed && it.binding == binding
    } ?: error("Foreign finding feedback")
    private fun updateWindow(owned: FindingFeedbackWindow, call: MethodCall) {
        fun integer(key: String): Long? {
            val raw = call.argument<Any>(key) ?: return null
            require(raw is Int || raw is Long)
            return (raw as Number).toLong()
        }
        val raw = integer("band")
        require(raw == null || raw in 0..2)
        owned.update(integer("sequence") ?: -1, raw?.toInt(),
            integer("remainingMs") ?: -1, integer("deadlineMs"))
    }

    fun handle(call: MethodCall, binding: Map<String, Any>, result: MethodChannel.Result) {
        when (call.method) {
            "prepareFeedback" -> {
                check(output == null && ready())
                val window = FindingFeedbackWindow { SystemClock.elapsedRealtime() }
                updateWindow(window, call) // Validate before reserving/retaining.
                val fresh = Output(binding, binding["sound"] as Boolean,
                    binding["haptic"] as Boolean, window)
                output = fresh
                retain()
                fresh.reply = result; fresh.replySequence = window.sequence
                publish(fresh); queue(fresh)
            }
            "updateFeedback" -> {
                val owned = matching(binding)
                check(owned.current.get() && ready() && owned.reply == null)
                updateWindow(owned.window, call)
                owned.reply = result; owned.replyState = "updated"
                owned.replySequence = owned.window.sequence
                publish(owned); queue(owned)
            }
            "fenceFeedback" -> {
                output?.takeIf { it.binding == binding }?.let { fence(it) }
                result.success(binding + mapOf("version" to 1, "retired" to true))
            }
            "closeFeedback" -> {
                val owned = output
                if (owned == null) result.success(binding + mapOf("version" to 1, "closed" to true))
                else {
                    check(owned.binding == binding)
                    close(owned, result, call.argument<Int>("attempt") ?: error("Missing close attempt"))
                }
            }
            else -> error("Unknown finding feedback method")
        }
    }

    private fun live(owned: Output, pulse: FindingFeedbackPulse) =
        owned.current.get() && focused.get() && owned.pulse.get() === pulse &&
            SystemClock.elapsedRealtime() < pulse.until
    private fun publish(owned: Output) {
        val old = owned.pulse.get()
        val next = owned.window.snapshot()
        owned.pulse.set(next)
        if (old?.band != next?.band || owned.nextHaptic == 0L) {
            owned.nextHaptic = SystemClock.elapsedRealtime()
        }
        schedule(owned)
    }
    private fun queue(owned: Output) {
        owned.dirty = true
        if (owned.worker != null || !owned.current.get() || owned.closed) return
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (owned.dirty && owned.current.get()) {
                    owned.dirty = false
                    val pulse = owned.pulse.get()
                    try {
                        withContext(Dispatchers.IO) { owned.mutex.withLock {
                            val at = SystemClock.elapsedRealtime()
                            val desired = pulse?.takeIf { live(owned, it) && owned.sound }
                            if (owned.player != null && (desired == null ||
                                owned.playerBand != desired.band || owned.audioUntil.get() <= at ||
                                owned.audioUntil.get() > desired.until)) {
                                owned.player!!.close()
                                check(owned.player!!.closed)
                                owned.player = null; owned.playerBand = null; owned.audioUntil.set(0)
                            }
                            if (desired != null && owned.player == null) {
                                val frames = FindingFeedbackPlayer.frames(desired.band)
                                val left = desired.until - SystemClock.elapsedRealtime()
                                if (left > 1 && (left - 1) * FindingFeedbackPlayer.RATE >= frames * 1000L) {
                                    val player = FindingFeedbackPlayer()
                                    owned.player = player // Before any partial native allocation.
                                    player.start(desired.band, desired.until) { live(owned, desired) }
                                    owned.playerBand = desired.band
                                    owned.audioUntil.set(player.endsAtMs)
                                } else owned.audioUntil.set(desired.until)
                            }
                        } }
                    } catch (error: Exception) {
                        // A newer sample may fence an automatic renewal during
                        // allocation. Drain that original before processing it.
                        if (owned.current.get() && owned.pulse.get() !== pulse) {
                            owned.dirty = true
                            continue
                        }
                        throw error
                    }
                    if (!owned.current.get() || !ready()) { requestStop(owned); break }
                    val reply = owned.reply
                    if (reply != null && owned.replySequence == owned.window.sequence) {
                        owned.reply = null
                        reply.success(echo(owned, owned.replyState))
                    }
                }
            } catch (_: Exception) {
                val reply = owned.reply; owned.reply = null
                reply?.error("UNAVAILABLE", "Finding feedback unavailable", null)
                requestStop(owned)
            } finally {
                owned.worker = null
                if (owned.current.get()) {
                    if (owned.dirty) queue(owned)
                    schedule(owned)
                }
            }
        }
        owned.worker = next
        next.start()
    }

    private fun schedule(owned: Output) {
        owned.timer?.let { handler.removeCallbacks(it) }; owned.timer = null
        if (!owned.current.get() || owned.closed) return
        val pulse = owned.pulse.get() ?: return // No idle timer for silence.
        val now = SystemClock.elapsedRealtime()
        var at = pulse.until
        if (owned.haptic) at = minOf(at, owned.nextHaptic)
        if (owned.sound) {
            val audio = owned.audioUntil.get()
            if (audio > now || owned.worker == null) at = minOf(at, audio.coerceAtLeast(now))
        }
        val task = Runnable {
            if (output !== owned || !owned.current.get() || owned.closed) return@Runnable
            if (!ready()) { requestStop(owned); return@Runnable }
            val current = owned.window.snapshot()
            owned.pulse.set(current)
            if (current == null) { queue(owned); return@Runnable }
            val clock = SystemClock.elapsedRealtime()
            if (owned.haptic && clock >= owned.nextHaptic) {
                // No flags bypassing the view/global haptic setting.
                try { view?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                catch (_: Exception) { requestStop(owned); return@Runnable }
                val frames = FindingFeedbackPlayer.frames(current.band)
                owned.nextHaptic = clock + (frames * 1000L + FindingFeedbackPlayer.RATE - 1) /
                    FindingFeedbackPlayer.RATE
            }
            if (owned.sound && owned.audioUntil.get() <= clock) queue(owned)
            schedule(owned)
        }
        owned.timer = task
        handler.postDelayed(task, (at - now).coerceAtLeast(0))
    }

    private fun fence(owned: Output) {
        owned.current.set(false); owned.window.retire(); owned.pulse.set(null)
        owned.timer?.let { handler.removeCallbacks(it) }; owned.timer = null
        // A negative reply releases the IPC waiter, never its native worker.
        // closeFeedback still joins that original worker before proof of close.
        val pending = owned.reply; owned.reply = null
        try { pending?.error("UNAVAILABLE", "Finding feedback retired", null) }
        catch (_: Exception) { /* Retain the original native worker after messenger loss. */ }
    }
    private fun requestStop(owned: Output) {
        if (output !== owned || owned.closed) return
        fence(owned)
        close(owned, null)
        try { emit("feedbackEnded", owned.binding) } catch (_: Exception) { /* Native drain already owns it. */ }
    }
    fun stopForPolicy() { output?.takeIf { it.current.get() }?.let { requestStop(it) } }
    fun checkPolicy() { if (!ready()) stopForPolicy() }
    private fun close(owned: Output, result: MethodChannel.Result?, attempt: Int? = null) {
        fence(owned)
        val cleanup = owned.cleanup ?: FindingCleanup(scope) {
            owned.worker?.join()
            withContext(Dispatchers.IO) { owned.mutex.withLock {
                owned.player?.close()
                check(owned.player?.closed != false)
                owned.player = null; owned.playerBand = null; owned.audioUntil.set(0)
            } }
            val pending = owned.reply; owned.reply = null
            pending?.error("UNAVAILABLE", "Finding feedback retired", null)
            owned.closed = true
            if (output === owned) output = null
            release()
        }.also { owned.cleanup = it }
        val job = cleanup.request(attempt)
        scope.launch {
            try { job.await(); result?.success(echo(owned, "closed")) }
            catch (_: Exception) { result?.error("UNAVAILABLE", "Finding feedback release unconfirmed", null) }
        }
    }
}

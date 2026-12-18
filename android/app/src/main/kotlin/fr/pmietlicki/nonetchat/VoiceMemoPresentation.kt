package fr.pmietlicki.nonetchat

import android.app.Activity
import android.view.ViewTreeObserver
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import fr.pmietlicki.nonetchat.monitor.VoiceMemoNativeProgram
import java.util.concurrent.atomic.AtomicBoolean

/** Separate from every remote media or notification purpose. */
internal data class VoiceMemoKey(val token: String, val account: String, val file: String) {
    fun fields(): Map<String, Any> = mapOf("token" to token, "account" to account, "fileId" to file)

    companion object {
        private val nonce = Regex("[A-Za-z0-9_-]{24}")
        private val hash = Regex("[0-9a-f]{64}")
        fun parse(fields: Map<*, *>): VoiceMemoKey {
            val token = fields["token"] as? String ?: error("Missing memo token")
            val account = fields["account"] as? String ?: error("Missing memo account")
            val file = fields["fileId"] as? String ?: error("Missing memo file")
            require(nonce.matches(token) && hash.matches(account) && nonce.matches(file))
            return VoiceMemoKey(token, account, file)
        }
    }
}

internal class VoiceMemoPresentation(
    val key: VoiceMemoKey, val claim: LocalMediaOwnership.Claim,
    val recordingLabel: String, val pausedLabel: String, val pauseLabel: String,
) {
    var gesture: VoiceMemoGesture? = null
    var program: VoiceMemoNativeProgram? = null
    var closed: Map<String, Any>? = null
    var paused = false
    var audioMillis = 0L
    var since: Long? = null
        private set

    fun recording(now: Long, active: Boolean) {
        if (active && since == null) since = now
        if (!active) {
            since?.let { audioMillis += now - it }
            since = null
        }
    }
}

/** One native opening or Resume. Returning to the window cannot renew it. */
internal class VoiceMemoGesture(activity: Activity) : DefaultLifecycleObserver,
    ViewTreeObserver.OnWindowFocusChangeListener {
    private val lifecycle = (activity as LifecycleOwner).lifecycle
    private val view = activity.window.decorView
    private val tree = view.viewTreeObserver
    private val allowed = AtomicBoolean(true)
    val current: Boolean get() = allowed.get()

    init {
        check(view.hasWindowFocus() && tree.isAlive)
        tree.addOnWindowFocusChangeListener(this)
        lifecycle.addObserver(this)
    }

    override fun onPause(owner: LifecycleOwner) { retire() }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) retire()
    }

    fun retire() {
        if (!allowed.getAndSet(false)) return
        val observer = if (tree.isAlive) tree else view.viewTreeObserver
        if (observer.isAlive) observer.removeOnWindowFocusChangeListener(this)
        lifecycle.removeObserver(this)
    }
}

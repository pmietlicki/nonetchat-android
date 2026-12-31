package fr.pmietlicki.nonetchat

import java.util.UUID

/** UI thread only. The exported activity accepts no sound authority from an
 * action string, saved state or a replay. Only the private launcher entry
 * issues a handoff. The Flutter grant is distinct and bound to one window. */
internal class WhistleShortcut {
    private var handoff: String? = null
    private var window: String? = null
    private var grant: String? = null

    fun issue(action: String?, restored: Boolean, history: Boolean): String? {
        if (action != ACTION || restored || history) return null
        clear()
        return UUID.randomUUID().toString().also { handoff = it }
    }

    fun receive(host: String, action: String?, token: String?, restored: Boolean, history: Boolean) {
        // An ordinary launch of this window supersedes any pending action.
        stop(host)
        if (token == null || token != handoff) return
        handoff = null
        if (action != ACTION || restored || history) return
        window = host
    }

    fun pending(host: String) = window == host && grant == null

    fun claim(host: String): String? {
        if (!pending(host)) return null
        return UUID.randomUUID().toString().also { grant = it }
    }

    fun admit(host: String, candidate: Any?): Boolean {
        if (candidate == null) {
            stop(host)
            return true // The ordinary Start button has its own gesture.
        }
        if (candidate !is String || grant != candidate) return false
        val accepted = window == host
        clear()
        return accepted
    }

    fun lostFocus(host: String, authenticating: Boolean) {
        if (!authenticating || !pending(host)) stop(host)
    }

    fun stop(host: String) {
        if (window == host) clear()
    }

    private fun clear() {
        window = null
        grant = null
    }

    companion object {
        const val ACTION = "fr.pmietlicki.nonetchat.whistle"
        const val EXTRA = "fr.pmietlicki.nonetchat.whistle.HANDOFF"
    }
}

internal val whistleShortcut = WhistleShortcut()

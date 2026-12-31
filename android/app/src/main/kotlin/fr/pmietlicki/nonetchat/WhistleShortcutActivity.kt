package fr.pmietlicki.nonetchat

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle

internal val Intent.fromHistory: Boolean
    get() = flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

/** Android adds CLEAR_TASK to the first static shortcut intent. Keep it
 * outside the existing task, then return to the retained singleTask UI.
 * https://developer.android.com/develop/ui/views/launch/shortcuts/managing-shortcuts */
class WhistleShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) return
            val token = whistleShortcut.issue(
                intent.action, savedInstanceState != null, intent.fromHistory
            ) ?: return
            startActivity(Intent(this, MainActivity::class.java).apply {
                action = WhistleShortcut.ACTION
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(WhistleShortcut.EXTRA, token)
            })
        } finally {
            finish()
        }
    }
}

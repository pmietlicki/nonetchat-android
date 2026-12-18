package fr.pmietlicki.nonetchat

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Only LocalMediaPlugin's fresh visible-purpose claim may start this service.
 * A system restart, boot or stale notification never acquires a microphone. */
class LocalMediaService : Service() {
    private var session: LocalMediaOwnership.Claim? = null
    private var ownStartId = 0
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // stopSelfResult must cover notification intents already delivered to
        // this instance. A newer intent still queued by the OS remains fenced.
        if (session != null) ownStartId = startId
        val plugin = LocalMediaPlugin.bound
        val token = intent?.getStringExtra("token")
        if (intent?.action == STOP) {
            plugin?.requestStop(token)
            if (session == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == PAUSE_MEMO) {
            plugin?.pauseMemoFromNotification(token)
            if (session == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        // A delayed duplicate/stale Intent never tears down a live successor.
        if (session?.released == true) session = null
        if (session != null) return START_NOT_STICKY
        val claim = plugin?.pending(token)
        if (intent?.action != START || plugin == null || claim == null) {
            if (intent?.action == START) plugin?.memoPresentationUnavailable(token)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val notification = plugin.notification(claim, stopping = false)
            if (Build.VERSION.SDK_INT >= 29) {
                val type = if (claim.role.usesMicrophone &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        (if (claim.camera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
                // The parent maintains an explicit Bluetooth/network session,
                // including noise-only mode with no media playback at all.
                // Android FGS service-types#connected-device; the manifest
                // already declares CHANGE_WIFI_STATE and its normal FGS grant.
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                startForeground(ID, notification, type)
            } else startForeground(ID, notification)
            session = claim
            ownStartId = startId
            if (!plugin.presented(claim, this)) {
                session = null
                removeForeground()
                stopSelfResult(startId)
            }
        } catch (error: Exception) {
            try { plugin.failedPresentation(claim) }
            finally { stopSelf(startId) }
        }
        return START_NOT_STICKY
    }

    internal fun releaseFor(owned: LocalMediaOwnership.Claim) {
        if (session !== owned) return
        removeForeground()
        stopSelfResult(ownStartId)
        session = null
    }

    private fun removeForeground() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
    }

    override fun onDestroy() {
        val claim = session
        session = null
        if (claim != null && LocalMediaPlugin.bound?.retains(claim) == true) {
            // Unexpected service destruction is not proof of SDK release.
            // Retire the purpose, request a drain and keep the notification
            // until the actual Dart/native owner acknowledges that release.
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_DETACH)
            else @Suppress("DEPRECATION") stopForeground(false)
            LocalMediaPlugin.bound?.serviceLost(claim)
        }
        super.onDestroy()
    }

    companion object {
        const val ID = 889
        const val START = "fr.pmietlicki.nonetchat.START_LOCAL_MEDIA"
        const val STOP = "fr.pmietlicki.nonetchat.STOP_LOCAL_MEDIA"
        const val PAUSE_MEMO = "fr.pmietlicki.nonetchat.PAUSE_VOICE_MEMO"
    }
}

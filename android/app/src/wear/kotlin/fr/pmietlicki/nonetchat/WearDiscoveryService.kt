package fr.pmietlicki.nonetchat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.net.Uri

class WearDiscoveryService : Service() {
    private var token: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (token == null || token == intent.getStringExtra(WearRuntime.REQUEST)) {
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        val revision = intent?.getStringExtra(WearRuntime.REQUEST)
        val notice = WearRuntime.check(revision)
        if (notice == null) {
            WearRuntime.finish(revision, null)
            if (token == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, notice.title, NotificationManager.IMPORTANCE_LOW)
            )
            val open = PendingIntent.getActivity(
                this, 0, Intent(this, WearActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            val close = PendingIntent.getService(
                this, 1, Intent(this, WearDiscoveryService::class.java).setAction(STOP)
                    .setData(Uri.parse("nonetchat-wear://foreground/$revision"))
                    .putExtra(WearRuntime.REQUEST, revision),
                PendingIntent.FLAG_IMMUTABLE
            )
            startForeground(
                NOTIFICATION,
                Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(notice.title)
                    .setContentText(notice.body)
                    .setContentIntent(open)
                    .setOngoing(true)
                    .addAction(Notification.Action.Builder(null, notice.stopLabel, close).build())
                    .build(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
            token = revision
            WearRuntime.finish(revision, this)
        } catch (_: SecurityException) {
            WearRuntime.finish(revision, null)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        WearRuntime.released(this)
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATION = 888
        const val CHANNEL = "nonetchat_wear_discovery"
        const val STOP = "fr.pmietlicki.nonetchat.wear.STOP"
    }
}

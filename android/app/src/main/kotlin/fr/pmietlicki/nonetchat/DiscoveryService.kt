package fr.pmietlicki.nonetchat

import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.BroadcastReceiver
import androidx.core.content.ContextCompat
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps the shared engine alive; never starts a competing isolate or router. */
class DiscoveryService : Service() {
    private var findingOwner: Any? = null
    private var beaconNotice: DiscoveryBeaconNotice? = null
    private var powerReceiver: BroadcastReceiver? = null
    private var notificationState: List<String>? = null
    private fun notificationState(settings: DiscoverySettings) = listOf(
        settings.relayEnabled.toString(),
        settings.text("serviceTitle", "NoNetChat"),
        settings.text(if (settings.relayEnabled) "relayBody" else "serviceBody", "NoNetChat"),
        settings.text(if (settings.relayEnabled) "relayStopLabel" else "stopLabel", "NoNetChat"))
    private fun syncRelay() {
        val settings = DiscoverySettings(this)
        val active = beaconNotice == null && settings.relayEnabled && settings.enabled &&
            !settings.userStopped() && settings.externallyPowered() == true
        // Bluetooth/socket callbacks already use the platform's kernel wake
        // locks. Measure this powered foreground relay without a permanent
        // manual partial lock (Android identify-wls / Android vitals).
        DiscoveryRuntime.relayActive = active && DiscoveryRuntime.owners.service
        val displayed = notificationState(settings)
        if (displayed != notificationState) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(ID, discoveryNotification(this))
            notificationState = displayed
        }
        DiscoveryRuntime.relayChanged()
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        val notification = discoveryNotification(this)
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(ID, notification)
        notificationState = notificationState(DiscoverySettings(this))
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { syncRelay() }
        }
        powerReceiver = receiver
        ContextCompat.registerReceiver(this, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val settings = DiscoverySettings(this)
        if (intent?.action == STOP_RELAY) {
            settings.setRelayEnabled(false)
            syncRelay()
        }
        if (intent?.action == STOP) {
            if (beaconNotice != null) return START_STICKY
            settings.setAllowed(false)
            DiscoveryRuntime.backgroundDisabled(settings.relayStopRevision)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!settings.enabled || settings.userStopped()) {
            stopSelf()
            return START_NOT_STICKY
        }
        DiscoveryRuntime.owners.serviceStarted()
        active = this
        settings.armScan()
        DiscoveryRuntime.ensure(this)
        syncRelay()
        return START_STICKY
    }
    override fun onDestroy() {
        if (active === this) { active = null; FindingPlugin.serviceLost() }
        powerReceiver?.let { unregisterReceiver(it) }
        powerReceiver = null
        DiscoveryRuntime.relayActive = false
        DiscoveryRuntime.relayChanged()
        DiscoveryRuntime.owners.serviceStopped()
        DiscoveryRuntime.sleepIfUnused()
        super.onDestroy()
    }
    companion object {
        private var active: DiscoveryService? = null
        internal fun visibleBeaconNotice(): DiscoveryBeaconNotice? =
            active?.beaconNotice?.takeIf { it.wanted }

        internal fun publishBeaconNotice(notice: DiscoveryBeaconNotice) {
            val service = active ?: error("Discovery foreground is absent")
            check(DiscoveryRuntime.owners.service && notice.wanted)
            check((service.beaconNotice == null || service.beaconNotice === notice) &&
                (notice.original == null || notice.original === service))
            notice.original = service
            service.beaconNotice = notice
            service.republish()
            service.syncRelay()
        }

        internal fun withdrawBeaconNotice(notice: DiscoveryBeaconNotice) {
            notice.wanted = false
            val service = notice.original ?: return
            if (active === service && service.beaconNotice === notice) service.republish()
        }

        internal fun releaseBeaconNotice(notice: DiscoveryBeaconNotice) {
            val service = notice.original ?: return
            if (service.beaconNotice === notice) {
                service.beaconNotice = null
                if (active === service) service.syncRelay()
            }
            notice.original = null
        }

        internal fun findingAvailable(): Boolean = active != null && DiscoveryRuntime.owners.service
        internal fun findingPlayback(owner: Any, on: Boolean) {
            val service = active
            if (service == null) { check(!on); return }
            if (on) check(service.findingOwner == null || service.findingOwner === owner)
            else if (service.findingOwner !== owner) return
            // Retain even a partially failed foreground-type update.
            if (on) service.findingOwner = owner
            if (Build.VERSION.SDK_INT >= 29) {
                // Android Developers, Launch a foreground service: add declared
                // types to an already-running service via startForeground again.
                service.startForeground(ID, discoveryNotification(service),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        (if (on) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0))
            }
            service.findingOwner = if (on) owner else null
        }
        const val ID = 888
        const val CHANNEL = "nonetchat_service_foreground_discovery"
        const val STOP_RELAY = "fr.pmietlicki.nonetchat.STOP_RELAY"
        const val STOP = "fr.pmietlicki.nonetchat.STOP_DISCOVERY"
    }

    private fun republish() {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(ID, discoveryNotification(this))
    }
}

internal class DiscoveryBeaconNotice(val token: String, val title: String, val body: String) {
    var original: DiscoveryService? = null
    var wanted = true
}

internal const val BEACON_NOTICE_TOKEN = "nonetBeaconNotice"

internal fun discoveryNotification(context: Context): Notification {
    val settings = DiscoverySettings(context)
    val beacon = DiscoveryService.visibleBeaconNotice()
    val title = beacon?.title ?: settings.text("serviceTitle", "NoNetChat")
    val body = beacon?.body ?: settings.text(if (settings.relayEnabled) "relayBody" else "serviceBody", "NoNetChat")
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
        NotificationChannel(DiscoveryService.CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
    val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val stop = PendingIntent.getService(context, 1, Intent(context, DiscoveryService::class.java)
        .setAction(if (settings.relayEnabled) DiscoveryService.STOP_RELAY else DiscoveryService.STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val builder = NotificationCompat.Builder(context, DiscoveryService.CHANNEL)
        .setLocalOnly(true)
        .setSmallIcon(R.drawable.ic_discovery).setContentTitle(title).setContentText(body)
        .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
    if (beacon != null) {
        builder.addExtras(Bundle().apply { putString(BEACON_NOTICE_TOKEN, beacon.token) })
    } else {
        builder.addAction(0, settings.text(if (settings.relayEnabled) "relayStopLabel" else "stopLabel", "NoNetChat"), stop)
    }
    return builder.build()
}

/** A scan PendingIntent must not bypass Android 12+ foreground-service rules.
 * WorkManager owns this bounded off-line task; if quota is unavailable Android
 * may delay it. A later UI/service owner can take over the same engine.
 */
class DiscoveryWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        DiscoveryService.ID, discoveryNotification(applicationContext),
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
    override suspend fun doWork(): Result = withContext(Dispatchers.Main.immediate) {
        val settings = DiscoverySettings(applicationContext)
        if (!settings.canWake()) return@withContext Result.success()
        DiscoveryRuntime.owners.workerStarted()
        try {
            settings.armScan()
            DiscoveryRuntime.ensure(applicationContext)
            val ready = withTimeoutOrNull(30_000L) { DiscoveryRuntime.awaitReady() } == true
            if (ready) delay(45_000L) // Receive signed profiles, relay and resume pending messages.
            if (ready) Result.success() else Result.retry()
        } finally {
            DiscoveryRuntime.owners.workerStopped()
            DiscoveryRuntime.sleepIfUnused()
        }
    }
}

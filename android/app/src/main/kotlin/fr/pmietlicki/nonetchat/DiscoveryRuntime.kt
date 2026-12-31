package fr.pmietlicki.nonetchat

import android.content.Context
import android.app.Activity
import android.content.IntentFilter
import android.bluetooth.BluetoothAdapter
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import android.os.Handler
import android.os.Looper
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CompletableDeferred

/** The activity, foreground service and bounded wake worker reuse ONE engine.
 * If Android kills the process, a sticky service or scan PendingIntent can
 * reconstruct it from the durable profile, identity and message store.
 */
internal object DiscoveryRuntime {
    val owners = RuntimeOwnership()
    private var engine: FlutterEngine? = null
    private var channel: MethodChannel? = null
    private var talkieOutput: TalkiePcmPlugin? = null
    private var ready = CompletableDeferred<Boolean>()
    private val handler = Handler(Looper.getMainLooper())
    private var wakeRequested = false
    private var sleeping = false
    private var readySuccessful = false
    var scanArmed = false
    var relayActive = false
    private var radioReceiver: SystemDiscoveryReceiver? = null
    private var radioContext: Context? = null

    fun forUi(context: Context): FlutterEngine {
        owners.uiAttached()  // Reserve before FlutterActivity attaches its surface.
        DiscoverySettings(context).recordUserLaunch()
        return ensure(context)
    }

    fun ensure(context: Context): FlutterEngine {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (radioReceiver == null) {
            val application = context.applicationContext
            val receiver = SystemDiscoveryReceiver()
            val filter = IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            }
            // These implicit broadcasts are not delivered to manifest receivers
            // on API 26+. Own one runtime registration across UI/service/worker.
            ContextCompat.registerReceiver(application, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            radioContext = application
            radioReceiver = receiver
        }
        engine?.let {
            wake(showUi = owners.ui)
            return it
        }
        val loader = FlutterInjector.instance().flutterLoader()
        loader.startInitialization(context.applicationContext)
        loader.ensureInitializationComplete(context.applicationContext, null)
        val created = FlutterEngine(context.applicationContext)
        engine = created
        ready = CompletableDeferred()
        val aware = WifiAwarePlugin()
        val hotspot = LocalHotspotPlugin()
        val localMedia = LocalMediaPlugin()
        val talkie = TalkiePcmPlugin().also { talkieOutput = it }
        val signals = SosSignalsPlugin()
        val finding = FindingPlugin()
        created.plugins.add(aware)
        created.plugins.add(hotspot)
        created.plugins.add(localMedia)
        created.plugins.add(talkie)
        created.plugins.add(signals)
        created.plugins.add(finding)
        created.plugins.add(MonitorRecordingMetadataPlugin())
        created.plugins.add(TranslationDownloadPlugin())
        created.plugins.add(DiscoveryPlugin(onEligibilityRevoked = {
            aware.stopForPolicy()
            hotspot.stopForPolicy()
            localMedia.stopForPolicy(includeVoiceMemo = false)
            talkie.retire()
            finding.stopForPolicy()
        }))
        created.addEngineLifecycleListener(object : FlutterEngine.EngineLifecycleListener {
            override fun onPreEngineRestart() {
                localMedia.stopForPolicy()
                finding.stopForPolicy()
                talkie.retire()
                signals.retire()
            }
            override fun onEngineWillDestroy() {
                if (engine === created) {
                    engine = null
                    channel = null
                    talkieOutput = null
                    wakeRequested = false
                    sleeping = false
                    radioReceiver?.let { radioContext?.unregisterReceiver(it) }
                    radioReceiver = null
                    radioContext = null
                    if (!ready.isCompleted) ready.complete(false)
                }
            }
        })
        created.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint(loader.findAppBundlePath(), "main"))
        return created
    }

    fun bind(value: MethodChannel) { channel = value }
    fun markReady(success: Boolean) {
        wakeRequested = false
        sleeping = false
        readySuccessful = success
        val first = !ready.isCompleted
        if (first) ready.complete(success)
        if (first && success && owners.ui) channel?.invokeMethod("showUi", null)
        if (success) PhoneNotifications.signal()
    }
    suspend fun awaitReady(): Boolean = ready.await()
    fun uiAttached() {
        owners.uiAttached()
        sleeping = false
        channel?.invokeMethod("uiAttached", null)
        wake(showUi = true)
    }
    fun uiDetached() {
        owners.uiDetached()
        channel?.invokeMethod("uiDetached", null)
        sleepIfUnused()
    }
    fun wake(showUi: Boolean = false) {
        if (channel == null) return // Initial Dart bootstrap is already running.
        if (sleeping || !readySuccessful) {
            if (ready.isCompleted) ready = CompletableDeferred()
            if (!wakeRequested) {
                wakeRequested = true
                channel?.invokeMethod("wakeRuntime", mapOf("showUi" to showUi))
            }
        } else if (showUi) channel?.invokeMethod("showUi", null)
    }
    fun sleepIfUnused() {
        // Covers activity recreation and a worker handing off to the service.
        handler.postDelayed({
            if (!owners.shouldSleep || sleeping || engine == null) return@postDelayed
            sleeping = true
            readySuccessful = false
            ready = CompletableDeferred()
            channel?.invokeMethod("sleepRuntime", null)
        }, 5000L)
    }
    fun radiosChanged() { channel?.invokeMethod("radiosChanged", null) }
    fun signalWindowReady(activity: MainActivity) {
        if (!whistleShortcut.pending(activity.lockWindowIdentity)) return
        val signals = engine?.plugins?.get(SosSignalsPlugin::class.java) as? SosSignalsPlugin
        signals?.windowReady(activity)
    }
    fun signalWindowLost(activity: Activity) {
        val signals = engine?.plugins?.get(SosSignalsPlugin::class.java) as? SosSignalsPlugin
        signals?.windowLost(activity)
    }

    fun talkieWindowLost(activity: Activity) { talkieOutput?.windowLost(activity) }
    fun relayChanged() { channel?.invokeMethod("relayChanged", null) }
    fun backgroundDisabled(stopRevision: Long) {
        channel?.invokeMethod("backgroundDisabled", mapOf("stopRevision" to stopRevision))
    }
}

package fr.pmietlicki.nonetchat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Original engine/account/grant/UID only; not a capture purpose or remote
 * permission prompt. No native operation is installed by a peer directly. */
class FindingPlugin : FlutterPlugin, ActivityAware {
    private lateinit var context: Context
    private var channel: MethodChannel? = null
    private var host: Map<String, Any>? = null
    private var revocations: FindingRevocationController? = null
    private var journalDrain: Deferred<Unit>? = null
    private var journalDrained = false
    private var revocationNoticeQueued = false
    private var ring: Ring? = null
    private val searches = mutableMapOf<String, Search>()
    private lateinit var feedback: FindingFeedbackHost
    private lateinit var navigation: FindingNavigationHost
    private lateinit var uwb: FindingUwbHost
    private lateinit var precise: FindingObservedUwbIndication
    private lateinit var uwbPermission: FindingUwbPermissionHost
    private var permissionActivity: ActivityPluginBinding? = null
    private var policyReceiver: BroadcastReceiver? = null
    private var policyObserved = false
    private lateinit var beacon: FindingBeaconNotice
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val readback = LocalNotificationReadback(
        { SystemClock.elapsedRealtime() },
        { delay, task -> handler.postDelayed(task, delay); Unit },
        { task -> handler.removeCallbacks(task) },
    )
    private class Ring(val binding: Map<String, Any>, val title: String,
        val body: String, val stop: String, val revoke: String) {
        val current = AtomicBoolean(true)
        val player = FindingRingPlayer()
        val mutex = Mutex()
        var prepared = false
        var attempted = false
        var closed = false
        var cleanup: FindingCleanup? = null
        var deadline = 0L
        var started: Job? = null
        var ramping: Job? = null
        var ramped = false
        var preparing: MethodChannel.Result? = null
        var timer: Runnable? = null
        var withdrawal: FindingRevocationWitness? = null
    }
    private class Search(val binding: Map<String, Any>, val title: String,
        val body: String, val stop: String, val revoke: String,
        val window: FindingSearchWindow) {
        val token get() = binding["token"] as String
        val localLost get() = binding["purpose"] == "lost"
        val current = AtomicBoolean(true)
        var closed = false
        var preparing: MethodChannel.Result? = null
        var cleanup: FindingCleanup? = null
        var timer: Runnable? = null
        var withdrawal: FindingRevocationWitness? = null
    }
    companion object {
        private var bound: FindingPlugin? = null
        private const val CHANNEL = "nonetchat_finding"
        private const val ID = 890
        private const val SEARCH_ID = 891
        // FindingPolicy.maximumWork / maximumPerContact, existing control limits.
        private const val MAXIMUM_SEARCHES = 1000
        private const val MAXIMUM_PER_CONTACT = 100
        // FindingPolicy.renewalInterval / NoiseSessionPolicy.initiatorTimeout.
        // Native permission/notice checks only; no radio or SQLite polling.
        private const val POLICY_CHECK_MS = 10_000L
        private const val ACTION = "fr.pmietlicki.nonetchat.FINDING_ACTION"
        private val nonce = Regex("^[A-Za-z0-9_-]{24}$")
        private val fingerprint = Regex("^[0-9a-f]{64}$")
        internal fun serviceLost() { bound?.stopTargetForPolicy() }
        internal fun dispatch(intent: Intent) {
            if (intent.action != ACTION) return
            val plugin = bound ?: return
            val token = intent.getStringExtra("token") ?: return
            val search = plugin.searches[token]
            if (search != null) {
                val verb = intent.getStringExtra("verb") ?: return
                if (intent.getStringExtra("host") == search.binding["host"] &&
                    intent.data == plugin.searchActionUri(search, verb) &&
                    (verb == "stop" || (!search.localLost && verb == "revoke"))) {
                    plugin.requestSearchStop(search, if (verb == "revoke") "searchRevoke" else "searchStop")
                }
                return
            }
            val owned = plugin.ring ?: return
            if (intent.getStringExtra("host") != owned.binding["host"] ||
                intent.getStringExtra("token") != owned.binding["token"] ||
                intent.data != plugin.actionUri(owned, intent.getStringExtra("verb") ?: "")) return
            val verb = intent.getStringExtra("verb")
            if (verb == "stop" || verb == "revoke") plugin.requestStop(owned, verb)
        }
    }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        beacon = FindingBeaconNotice(context, handler, ::ready,
            retain = { check(DiscoveryRuntime.owners.findingStarted(this)) },
            release = ::releaseRetentionIfUnused,
            changed = { fields -> channel?.invokeMethod("beaconEnded", fields) })
        feedback = FindingFeedbackHost(context, scope,
            retain = { check(DiscoveryRuntime.owners.findingStarted(this)) },
            release = { releaseRetentionIfUnused() },
            emit = { method, args -> channel?.invokeMethod(method, args) })
        navigation = FindingNavigationHost(context, scope,
            retain = { check(DiscoveryRuntime.owners.findingStarted(this)) },
            release = { releaseRetentionIfUnused() },
            emit = { method, args -> channel?.invokeMethod(method, args) })
        precise = FindingObservedUwbIndication(::uwbNoticeParent) {
            LocalNotificationReadback({ SystemClock.elapsedRealtime() },
                { delay, task -> handler.postDelayed(task, delay); Unit },
                { task -> handler.removeCallbacks(task) })
        }
        uwb = FindingUwbHost(context, scope,
            hostCurrent = { binding ->
                val fields = binding.fields
                bound === this && host?.get("host") == fields["host"] &&
                    host?.get("account") == fields["account"]
            }, indication = precise,
            retain = { check(DiscoveryRuntime.owners.findingStarted(this)) },
            release = { releaseRetentionIfUnused() },
            emit = { method, args -> channel?.invokeMethod(method, args) })
        uwbPermission = FindingUwbPermissionHost(scope,
            java.util.concurrent.Executor { check(handler.post(it)) },
            bound = { fields -> bound === this && host?.get("host") == fields["host"] &&
                host?.get("account") == fields["account"] },
            activity = { permissionActivity }, drainCallbacks = {
                val barrier = CompletableDeferred<Unit>()
                check(handler.post { barrier.complete(Unit) })
                barrier.await()
            }, released = { releaseRetentionIfUnused() })
        policyObserved = Build.VERSION.SDK_INT < 28
        if (Build.VERSION.SDK_INT >= 28) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    try { if (!ready()) stopTargetForPolicy() }
                    catch (_: Exception) { stopTargetForPolicy() }
                }
            }
            try {
                ContextCompat.registerReceiver(context, receiver,
                    IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED).apply {
                        addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                    }, ContextCompat.RECEIVER_NOT_EXPORTED)
                policyReceiver = receiver; policyObserved = true
            } catch (_: Exception) {
                // Keep ordinary chat available, this native purpose closed.
                policyObserved = false
            }
        }
        channel = MethodChannel(binding.binaryMessenger, "fr.pmietlicki.nonetchat/finding").also {
            it.setMethodCallHandler { call, result ->
                try { handle(call, result) }
                catch (_: Exception) { result.error("UNAVAILABLE", "Finding unavailable", null) }
            }
        }
    }
    private fun manager() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun noticeCurrent(owned: Ring): Boolean = manager().activeNotifications.any { notice ->
        notice.id == ID && notice.notification.extras.getString("findingHost") == owned.binding["host"] &&
            notice.notification.extras.getString("findingToken") == owned.binding["token"] &&
            notice.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == owned.body
    }
    private fun ready(): Boolean = channel != null && revocations?.usable == true &&
        policyObserved && DiscoverySettings(context).eligible &&
        DiscoveryService.findingAvailable() && NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 26 || manager().getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE)
    private fun ready(binding: Map<String, Any>) = ready() &&
        (binding["purpose"] == "lost" || revocations?.notWithdrawn(revocation(binding)) == true)
    private fun hostBinding(call: MethodCall): Map<String, Any> {
        val account = call.argument<String>("account") ?: ""
        val token = call.argument<String>("host") ?: ""
        require(fingerprint.matches(account) && nonce.matches(token))
        return mapOf("account" to account, "host" to token)
    }
    private fun ringBinding(call: MethodCall): Map<String, Any> {
        val binding = hostBinding(call).toMutableMap()
        for (key in listOf("token", "id", "grant", "key")) {
            val value = call.argument<String>(key) ?: ""
            require((if (key == "key") fingerprint else nonce).matches(value))
            binding[key] = value
        }
        val revision = call.argument<Number>("revision")?.toLong() ?: -1
        require(revision in 0..0xffffffffL)
        binding["revision"] = revision
        return binding
    }
    private fun localBinding(call: MethodCall, purpose: String): Map<String, Any> {
        return hostBinding(call) + FindingLocalScope.fields(call.arguments as Map<*, *>, purpose)
    }
    private fun pointBinding(call: MethodCall) = localBinding(call, "localPoint")
    private fun indicationBinding(call: MethodCall) =
        if (call.method.endsWith("Lost")) localBinding(call, "lost") else ringBinding(call)
    private fun echo(binding: Map<String, Any>, state: String) = binding + mapOf("version" to 1, state to true)
    private fun revocation(binding: Map<String, Any>) = FindingRevocation(
        binding["account"] as String, binding["key"] as String,
        binding["grant"] as String, (binding["revision"] as Number).toLong())
    private fun revocationFields(value: FindingRevocation): Map<String, Any> = mapOf(
        "account" to value.account, "key" to value.key, "grant" to value.grant, "revision" to value.revision)
    private fun revocationState(): Map<String, Any> = mapOf(
        "canRevokeDurably" to true,
        "revocationStoreReady" to (revocations?.usable == true),
        // Page the existing bounded journal before any refused live intents;
        // SQL ACKs free its slots without discarding the remaining originals.
        "pendingRevocations" to (revocations?.pending?.take(MAXIMUM_SEARCHES)?.map(::revocationFields)
            ?: emptyList<Map<String, Any>>()))
    private fun revocationsChanged() {
        if (revocationNoticeQueued) return
        revocationNoticeQueued = true
        check(handler.post {
            revocationNoticeQueued = false
            val binding = host
            if (binding != null && bound === this) {
                try { channel?.invokeMethod("revocations", echo(binding, "observed") + revocationState()) }
                catch (_: Exception) { /* Durable rows remain for the next claim. */ }
            }
            if (channel == null) releaseRetentionIfUnused()
        })
    }
    private fun state(binding: Map<String, Any>, status: String) = echo(binding, status) +
        mapOf("ready" to ready(), "canFence" to true, "canSearch" to true, "canLost" to true,
            "canFeedback" to true, "canNavigate" to navigation.supported,
            "canCapturePoint" to navigation.supported, "clockMs" to SystemClock.elapsedRealtime()) +
        uwbState() + revocationState()
    private fun matching(call: MethodCall): Ring {
        check(bound === this && host == hostBinding(call))
        return ring?.takeIf { !it.closed && it.binding == ringBinding(call) } ?: error("Foreign finding ring")
    }
    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "claim" -> {
                require(call.argument<Int>("version") == 1)
                val requested = hostBinding(call)
                check((bound == null || bound === this) && (host == null || host == requested))
                if (host == null) {
                    // The preceding host released only after its complete IO drain.
                    check(revocations == null || journalDrained)
                    revocations = null; journalDrain = null; journalDrained = false
                }
                bound = this; host = requested
                val journal = revocations ?: FindingRevocationController(requested["account"] as String,
                    scope, FindingAndroidRevocationStore(context, requested["account"] as String),
                    ::revocationsChanged).also { revocations = it }
                scope.launch {
                    try { journal.ready().await() } catch (_: Exception) { /* Finding stays closed. */ }
                    if (bound === this@FindingPlugin && host == requested) result.success(state(requested, "claimed"))
                    else result.error("UNAVAILABLE", "Finding claim retired", null)
                }
            }
            "state" -> {
                check(bound === this && host == hostBinding(call))
                val available = ready()
                if (!available) stopTargetForPolicy()
                feedback.checkPolicy()
                navigation.checkPolicy()
                uwb.checkPolicy()
                result.success(state(host!!, "observed"))
            }
            "beaconClock" -> {
                val binding = hostBinding(call)
                check(bound === this && host == binding)
                val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
                check(boot >= 0)
                result.success(echo(binding, "observed") + mapOf(
                    "boot" to boot, "elapsedMs" to SystemClock.elapsedRealtime(),
                ))
            }
            "prepareBeacon", "closeBeacon" -> {
                val binding = hostBinding(call)
                check(bound === this && host == binding)
                val token = call.argument<String>("token") ?: ""
                require(nonce.matches(token))
                val owned = binding + mapOf("token" to token)
                if (call.method == "prepareBeacon") {
                    val title = call.argument<String>("title") ?: ""
                    val body = call.argument<String>("body") ?: ""
                    require(title.length in 1..500 && body.length in 1..500)
                    beacon.prepare(owned, title, body, result)
                } else beacon.close(owned, result)
            }
            "retryRevocations", "ackRevocation" -> {
                val binding = hostBinding(call)
                check(bound === this && host == binding && !journalDrained)
                val journal = revocations ?: error("Finding journal unavailable")
                val task = if (call.method == "ackRevocation") {
                    val value = FindingRevocation(binding["account"] as String,
                        call.argument<String>("key") ?: "", call.argument<String>("grant") ?: "",
                        call.argument<Number>("revision")?.toLong() ?: -1)
                    ring?.withdrawal?.takeIf { it.value == value }?.acknowledgeSql()
                    searches.values.forEach { it.withdrawal?.takeIf { proof -> proof.value == value }?.acknowledgeSql() }
                    if (value in journal.pending) journal.acknowledge(value)
                    else CompletableDeferred(Unit) // Idempotent exact SQL proof after a lost ACK reply.
                } else {
                    if (journalDrain?.isCancelled == true) journalDrain = null
                    journal.retry()
                }
                scope.launch {
                    try { task.await(); result.success(state(binding, "observed")) }
                    catch (_: Exception) { result.error("UNAVAILABLE", "Finding journal unconfirmed", null) }
                }
            }
            "prepareRing" -> prepare(call, result)
            "soundRing" -> sound(call, result)
            "fenceRing" -> {
                val binding = ringBinding(call)
                check(host == hostBinding(call) && bound === this)
                ring?.takeIf { it.binding == binding }?.let { owned ->
                    owned.current.set(false)
                    try { readback.cancel(owned) } catch (_: Exception) { /* Keep native drain available. */ }
                }
                result.success(echo(binding, "retired"))
            }
            "closeRing" -> {
                val binding = ringBinding(call)
                check(host == hostBinding(call) && bound === this)
                val owned = ring
                if (owned == null) result.success(echo(binding, "closed"))
                else {
                    check(owned.binding == binding)
                    close(owned, result, call.argument<Int>("attempt") ?: error("Missing close attempt"))
                }
            }
            "prepareSearch", "prepareLost" -> prepareSearch(call, result)
            "renewSearch", "renewLost" -> {
                val owned = matchingSearch(call)
                check(owned.current.get() && ready() && noticeCurrent(owned) && owned.window.active)
                check(owned.window.renew(call.argument<Number>("sequence")?.toLong() ?: -1,
                    call.argument<Number>("remainingMs")?.toLong() ?: -1,
                    call.argument<Number>("deadlineMs")?.toLong() ?: error("Missing native deadline")))
                scheduleSearch(owned)
                result.success(echo(owned.binding, "renewed") + mapOf("sequence" to owned.window.sequence))
            }
            "fenceSearch", "fenceLost" -> {
                val binding = indicationBinding(call)
                check(host == hostBinding(call) && bound === this)
                searches[binding["token"]]?.takeIf { it.binding == binding }?.let {
                    it.current.set(false); it.window.retire()
                    uwb.drainTarget(it.binding)
                    try { readback.cancel(it) } catch (_: Exception) { /* Retain original drain. */ }
                }
                result.success(echo(binding, "retired"))
            }
            "closeSearch", "closeLost" -> {
                val binding = indicationBinding(call)
                check(host == hostBinding(call) && bound === this)
                val owned = searches[binding["token"]]
                if (owned == null) result.success(echo(binding, "closed"))
                else {
                    check(owned.binding == binding)
                    closeSearch(owned, result, call.argument<Int>("attempt") ?: error("Missing close attempt"))
                }
            }
            "prepareFeedback", "updateFeedback", "fenceFeedback", "closeFeedback" -> {
                check(bound === this && host == hostBinding(call))
                val binding = ringBinding(call).toMutableMap()
                val sound = call.argument<Boolean>("sound") ?: error("Missing sound choice")
                val haptic = call.argument<Boolean>("haptic") ?: error("Missing haptic choice")
                require(sound || haptic)
                binding["sound"] = sound; binding["haptic"] = haptic
                feedback.handle(call, binding, result)
            }
            "release" -> {
                val requested = hostBinding(call)
                check((host == null || host == requested) && ring == null && searches.isEmpty() &&
                    !feedback.owned && !navigation.owned && !uwb.owned && !precise.held &&
                    !uwbPermission.owned && !beacon.held)
                uwb.setEnabled(false)
                scope.launch {
                    try {
                        drainJournal().await()
                        if (host != null) { check(bound === this@FindingPlugin && host == requested); host = null; bound = null }
                        result.success(echo(requested, "closed"))
                    } catch (_: Exception) { result.error("UNAVAILABLE", "Finding journal release unconfirmed", null) }
                }
            }
            "prepareNavigation", "renewNavigation", "fenceNavigation", "closeNavigation" -> {
                check(bound === this && host == hostBinding(call))
                val binding = if (call.argument<String>("purpose") == "pointNavigation")
                    localBinding(call, "pointNavigation") else ringBinding(call)
                navigation.handle(call, binding, result)
            }
            "capturePoint", "renewPoint", "fencePoint", "closePoint" -> {
                check(bound === this && host == hostBinding(call))
                navigation.handle(call, pointBinding(call), result)
            }
            "requestUwbPermission", "fenceUwbPermission", "closeUwbPermission" -> {
                check(bound === this && host == hostBinding(call))
                uwbPermission.handle(call, result)
            }
            "configureUwb" -> {
                check(bound === this && host == hostBinding(call))
                uwb.setEnabled(call.argument<Boolean>("enabled") ?: error("Missing UWB choice"))
                result.success(echo(host!!, "configured") + uwbState())
            }
            "prepareUwb", "startUwb", "renewUwb", "fenceUwb", "closeUwb" -> {
                check(bound === this && host == hostBinding(call))
                uwb.handle(call, FindingUwbScope.parse(call.arguments as Map<*, *>), result)
            }
            else -> result.notImplemented()
        }
    }
    private fun prepare(call: MethodCall, result: MethodChannel.Result) {
        val binding = ringBinding(call)
        check(bound === this && host == hostBinding(call) && ring == null && ready(binding))
        fun label(key: String) = (call.argument<String>(key) ?: "").also {
            require(it.isNotBlank() && it.length <= 256)
        }
        val owned = Ring(binding, label("title"), label("body"), label("stop"), label("revoke"))
        ring = owned // Before any partial publication or retention.
        check(DiscoveryRuntime.owners.findingStarted(this))
        owned.preparing = result
        try {
            if (Build.VERSION.SDK_INT >= 26) manager().createNotificationChannel(
                NotificationChannel(CHANNEL, owned.title, NotificationManager.IMPORTANCE_DEFAULT).also {
                    it.setSound(null, null); it.enableLights(true); it.lightColor = Color.WHITE
                    it.enableVibration(false)
                })
            check(ready())
            manager().notify(ID, notification(owned))
            readback.await(owned, current = { ring === owned && owned.current.get() && ready() },
                observed = { noticeCurrent(owned) }, completed = { shown ->
                owned.preparing = null
                if (shown) { owned.prepared = true; result.success(echo(binding, "prepared")) }
                else { owned.current.set(false); result.error("UNAVAILABLE", "Finding indication unavailable", null) }
            })
        } catch (_: Exception) {
            owned.preparing = null; owned.current.set(false)
            result.error("UNAVAILABLE", "Finding indication unavailable", null)
        }
    }
    private fun sound(call: MethodCall, result: MethodChannel.Result) {
        val owned = matching(call)
        check(owned.prepared && !owned.attempted && owned.current.get() && ready())
        require(call.argument<Number>("maximumMs")?.toLong() == FindingRingPlayer.MAXIMUM_MS &&
            call.argument<Number>("rampMs")?.toLong() == FindingRingPlayer.RAMP_MS)
        owned.attempted = true
        // Add playback only to the actual already-running foreground service.
        // Never start a new service from a background peer control.
        DiscoveryService.findingPlayback(owned, true)
        owned.deadline = SystemClock.elapsedRealtime() + FindingRingPlayer.MAXIMUM_MS
        val starting = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(Dispatchers.IO) { owned.mutex.withLock {
                    owned.player.start {
                        val remaining = owned.deadline - SystemClock.elapsedRealtime()
                        owned.current.get() && remaining > 0 && remaining <= FindingRingPlayer.MAXIMUM_MS
                    }
                } }
                check(ring === owned && owned.current.get() && ready())
                schedule(owned)
                result.success(echo(owned.binding, "started"))
            } catch (_: Exception) {
                owned.current.set(false)
                result.error("UNAVAILABLE", "Finding sound unavailable", null)
            }
        }
        owned.started = starting
        starting.start()
    }
    private fun schedule(owned: Ring) {
        val started = owned.deadline - FindingRingPlayer.MAXIMUM_MS
        val task = Runnable {
            if (ring !== owned || !owned.current.get()) return@Runnable
            val elapsed = SystemClock.elapsedRealtime() - started
            val permitted = try { ready() && (!owned.ramped || noticeCurrent(owned)) }
                catch (_: Exception) { false }
            if (!permitted || elapsed < 0 || elapsed >= FindingRingPlayer.MAXIMUM_MS) {
                requestStop(owned, "ended"); return@Runnable
            }
            if (!owned.ramped && owned.ramping?.isActive != true) owned.ramping = scope.launch {
                try { val finished = withContext(Dispatchers.IO) { owned.mutex.withLock {
                    if (owned.current.get()) owned.player.ramp { owned.current.get() }
                    else false
                } }
                    if (finished) owned.ramped = true
                } catch (_: Exception) { requestStop(owned, "ended") }
            }
            owned.timer?.let { handler.postDelayed(it,
                if (!owned.ramped) FindingRingPlayer.RAMP_UPDATE_MS
                else minOf(POLICY_CHECK_MS, owned.deadline - SystemClock.elapsedRealtime())) }
        }
        owned.timer = task
        handler.post(task)
    }
    private fun notification(owned: Ring): Notification {
        val extras = android.os.Bundle().apply {
            putString("findingHost", owned.binding["host"] as String)
            putString("findingToken", owned.binding["token"] as String)
        }
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_discovery)
            .setContentTitle(owned.title).setContentText(owned.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(owned.body))
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            // Android14 permits dismissal of most ongoing notifications. The
            // same original local Stop retires output when that happens.
            .setDeleteIntent(action(owned, "stop"))
            .setLocalOnly(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setLights(Color.WHITE, 1000, 1000).addExtras(extras)
            .addAction(0, owned.stop, action(owned, "stop"))
            .addAction(0, owned.revoke, action(owned, "revoke")).build()
    }
    private fun actionUri(owned: Ring, verb: String) = Uri.Builder().scheme("nonetchat-finding")
        .authority(owned.binding["host"] as String).appendPath(owned.binding["token"] as String)
        .appendPath(verb).build()
    private fun action(owned: Ring, verb: String): PendingIntent = PendingIntent.getBroadcast(context, 0,
        Intent(context, FindingActionReceiver::class.java).setAction(ACTION).setData(actionUri(owned, verb))
            .putExtra("host", owned.binding["host"] as String).putExtra("token", owned.binding["token"] as String)
            .putExtra("verb", verb), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun requestStop(owned: Ring, method: String) {
        if (ring !== owned || owned.closed) return
        owned.current.set(false) // Before IO, Dart dispatch or another callback.
        if (method == "revoke") recordWithdrawal(owned.binding)
        try { readback.cancel(owned) } catch (_: Exception) { /* Failed IPC is not a native drain. */ }
        close(owned, null) // Stop locally even if Dart does not answer.
        try { channel?.invokeMethod(method, owned.binding) }
        catch (_: Exception) { /* Original native close already owns its drain. */ }
    }
    private fun close(owned: Ring, result: MethodChannel.Result?, attempt: Int? = null) {
        owned.current.set(false)
        try { readback.cancel(owned) } catch (_: Exception) { /* Preserve native cleanup after an engine loss. */ }
        owned.timer?.let { handler.removeCallbacks(it) }; owned.timer = null
        val cleanup = owned.cleanup ?: FindingCleanup(scope) {
            owned.started?.join()
            owned.ramping?.join()
            withContext(Dispatchers.IO) { owned.mutex.withLock { owned.player.close() } }
            check(owned.player.closed)
            DiscoveryService.findingPlayback(owned, false)
            drainFindingRevocationNotice(witness = { owned.withdrawal }, remove = {
                val removed = CompletableDeferred<Boolean>()
                val withdrawal = LocalNotificationReadback(
                    { SystemClock.elapsedRealtime() },
                    { delay, task -> handler.postDelayed(task, delay); Unit },
                    { task -> handler.removeCallbacks(task) },
                )
                manager().cancel(ID)
                withdrawal.await(owned, current = { ring === owned && !owned.closed },
                    observed = { manager().activeNotifications.none { it.id == ID } },
                    completed = { removed.complete(it) })
                check(removed.await())
            }, restore = { manager().notify(ID, notification(owned)) })
            owned.closed = true
            if (ring === owned) ring = null
            releaseRetentionIfUnused()
        }.also { owned.cleanup = it }
        val job = cleanup.request(attempt)
        scope.launch {
            try { job.await(); result?.success(echo(owned.binding, "closed")) }
            catch (_: Exception) {
                // Explicit later close may retry; policy observation itself
                // cannot hide an uncertain native owner or its notification.
                result?.error("UNAVAILABLE", "Finding release unconfirmed", null)
            }
        }
    }
    private fun releaseRetentionIfUnused() {
        if (ring != null || searches.isNotEmpty() || feedback.owned || navigation.owned ||
            uwb.owned || precise.held || beacon.held) return
        if (channel == null && !journalDrained) {
            val task = drainJournal()
            scope.launch {
                try { task.await(); releaseRetentionIfUnused() }
                catch (_: Exception) { /* Retain original host and journal IO for explicit recovery. */ }
            }
            return
        }
        DiscoveryRuntime.owners.findingStopped(this)
        DiscoveryRuntime.sleepIfUnused()
        if (channel == null && bound === this && !uwbPermission.owned) { host = null; bound = null }
    }
    private fun drainJournal(): Deferred<Unit> {
        journalDrain?.let { return it }
        return scope.async(start = CoroutineStart.LAZY) {
            revocations?.close()
            journalDrained = true
        }.also { task -> journalDrain = task; task.start() }
    }
    private fun recordWithdrawal(binding: Map<String, Any>) {
        val value = revocation(binding)
        val journal = revocations ?: error("Finding journal unavailable")
        // All native work admitted by this exact original grant closes now.
        ring?.takeIf { revocation(it.binding) == value }?.let {
            it.current.set(false)
            if (it.withdrawal == null) it.withdrawal = FindingRevocationWitness(value, journal)
        }
        searches.values.filter { !it.localLost && revocation(it.binding) == value }.forEach {
            it.current.set(false); it.window.retire()
            if (it.withdrawal == null) it.withdrawal = FindingRevocationWitness(value, journal)
            closeSearch(it, null)
        }
        ring?.takeIf { it.withdrawal?.value == value }?.let { close(it, null) }
    }

    private fun matchingSearch(call: MethodCall): Search {
        check(bound === this && host == hostBinding(call))
        val binding = indicationBinding(call)
        return searches[binding["token"]]?.takeIf { !it.closed && it.binding == binding }
            ?: error("Foreign finding search")
    }
    private fun noticeCurrent(owned: Search): Boolean = manager().activeNotifications.any {
        it.id == SEARCH_ID && it.tag == owned.token &&
            it.notification.extras.getString("findingHost") == owned.binding["host"] &&
            it.notification.extras.getString("findingToken") == owned.token &&
            (it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == owned.body ||
                precise.presentation(owned, owned.binding)?.body?.let { expected ->
                    it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == expected
                } == true)
    }
    private fun uwbState(): Map<String, Any> = mapOf("uwbHardware" to uwb.supported,
        "uwbEnabled" to uwb.optionEnabled, "uwbRevision" to uwb.optionRevision,
        "canUwb" to uwb.canPrepare,
        "canRequestUwbPermission" to ::uwbPermission.isInitialized)

    private fun searchNotice(owned: Search, body: String = owned.body,
        preciseToken: String? = null): Notification {
        val extras = android.os.Bundle().apply {
            putString("findingHost", owned.binding["host"] as String)
            putString("findingToken", owned.token)
            if (preciseToken != null) putString("findingUwbToken", preciseToken)
        }
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notice = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_discovery)
            .setContentTitle(owned.title).setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setDeleteIntent(searchAction(owned, "stop"))
            .setLocalOnly(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).addExtras(extras)
            .addAction(0, owned.stop, searchAction(owned, "stop"))
        if (!owned.localLost) notice.addAction(0, owned.revoke, searchAction(owned, "revoke"))
        return notice.build()
    }

    private fun uwbNoticeParent(binding: FindingUwbScope): FindingUwbNoticeParent? {
        val fields = binding.fields
        if (binding.controller || bound !== this || host?.get("host") != fields["host"] ||
            host?.get("account") != fields["account"]) return null
        val original = searches[fields["parentToken"]] ?: return null
        if (original.localLost || !binding.matchesTargetIndication(original.binding)) return null
        return object : FindingUwbNoticeParent {
            override val identity: Any get() = original
            override val binding get() = original.binding
            override fun active() = searches[original.token] === original &&
                !original.closed && original.current.get() && original.window.active
            override fun current() = active() && ready() && noticeCurrent(original)
            private fun notice(body: String, token: String?): Boolean = manager().activeNotifications.any {
                it.id == SEARCH_ID && it.tag == original.token &&
                    it.notification.extras.getString("findingHost") == original.binding["host"] &&
                    it.notification.extras.getString("findingToken") == original.token &&
                    it.notification.extras.getString("findingUwbToken") == token &&
                    it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == body
            }
            override fun preciseObserved(token: String, body: String) = notice(body, token)
            override fun coarseObserved() = notice(original.body, null)
            override fun publishPrecise(token: String, body: String) {
                check(active())
                manager().notify(original.token, SEARCH_ID, searchNotice(original, body, token))
            }
            override fun publishCoarse() {
                check(active())
                manager().notify(original.token, SEARCH_ID, searchNotice(original))
            }
        }
    }
    private fun prepareSearch(call: MethodCall, result: MethodChannel.Result) {
        val binding = indicationBinding(call)
        val localLost = binding["purpose"] == "lost"
        check(bound === this && host == hostBinding(call) && ready(binding) &&
            !searches.containsKey(binding["token"]) && searches.size < MAXIMUM_SEARCHES &&
            (if (localLost) searches.values.none { it.localLost }
             else searches.values.count { it.binding["key"] == binding["key"] } < MAXIMUM_PER_CONTACT))
        fun label(key: String) = (call.argument<String>(key) ?: "").also {
            require(it.isNotBlank() && it.length <= 256)
        }
        val window = FindingSearchWindow(call.argument<Number>("sequence")?.toLong() ?: -1,
            call.argument<Number>("remainingMs")?.toLong() ?: -1,
            call.argument<Number>("deadlineMs")?.toLong() ?: error("Missing native deadline")) { SystemClock.elapsedRealtime() }
        val owned = Search(binding, label("title"), label("body"), label("stop"),
            if (localLost) "" else label("revoke"), window)
        searches[owned.token] = owned // Before retention or partial publication.
        check(DiscoveryRuntime.owners.findingStarted(this))
        owned.preparing = result
        scheduleSearch(owned) // Native expiry also covers a stalled preparation.
        try {
            if (Build.VERSION.SDK_INT >= 26) manager().createNotificationChannel(
                NotificationChannel(CHANNEL, owned.title, NotificationManager.IMPORTANCE_DEFAULT).also {
                    it.setSound(null, null); it.enableVibration(false)
                })
            check(ready() && owned.window.current)
            manager().notify(owned.token, SEARCH_ID, searchNotice(owned))
            readback.await(owned, current = {
                searches[owned.token] === owned && owned.current.get() && owned.window.current && ready()
            }, observed = { noticeCurrent(owned) }, completed = { shown ->
                owned.preparing = null
                if (shown && owned.window.activate()) {
                    result.success(echo(binding, "prepared") + mapOf("sequence" to owned.window.sequence))
                } else {
                    owned.current.set(false)
                    result.error("UNAVAILABLE", "Finding indication unavailable", null)
                }
            })
        } catch (_: Exception) {
            owned.preparing = null; owned.current.set(false)
            result.error("UNAVAILABLE", "Finding indication unavailable", null)
            requestSearchStop(owned, "searchEnded")
        }
    }
    private fun scheduleSearch(owned: Search) {
        owned.timer?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            if (searches[owned.token] !== owned || owned.closed) return@Runnable
            val permitted = try { owned.current.get() && owned.window.current && ready() &&
                (!owned.window.active || noticeCurrent(owned)) } catch (_: Exception) { false }
            if (!permitted) { requestSearchStop(owned, "searchEnded"); return@Runnable }
            owned.timer?.let { handler.postDelayed(it, minOf(POLICY_CHECK_MS, owned.window.remaining)) }
        }
        owned.timer = task
        handler.postDelayed(task, minOf(POLICY_CHECK_MS, owned.window.remaining))
    }
    private fun searchActionUri(owned: Search, verb: String) = Uri.Builder().scheme("nonetchat-finding")
        .authority(owned.binding["host"] as String).appendPath(if (owned.localLost) "lost" else "search")
        .appendPath(owned.token).appendPath(verb).build()
    private fun searchAction(owned: Search, verb: String): PendingIntent = PendingIntent.getBroadcast(context, 0,
        Intent(context, FindingActionReceiver::class.java).setAction(ACTION).setData(searchActionUri(owned, verb))
            .putExtra("host", owned.binding["host"] as String).putExtra("token", owned.token).putExtra("verb", verb),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun requestSearchStop(owned: Search, method: String) {
        if (searches[owned.token] !== owned || owned.closed) return
        owned.current.set(false); owned.window.retire()
        if (method == "searchRevoke" && !owned.localLost) recordWithdrawal(owned.binding)
        try { readback.cancel(owned) } catch (_: Exception) { /* Original cleanup remains owned. */ }
        closeSearch(owned, null)
        val event = if (owned.localLost) { if (method == "searchStop") "lostStop" else "lostEnded" } else method
        try { channel?.invokeMethod(event, owned.binding) } catch (_: Exception) { /* Native close already admitted. */ }
    }
    private fun closeSearch(owned: Search, result: MethodChannel.Result?, attempt: Int? = null) {
        owned.current.set(false); owned.window.retire()
        try { readback.cancel(owned) } catch (_: Exception) { /* Preserve original cleanup. */ }
        owned.timer?.let { handler.removeCallbacks(it) }; owned.timer = null
        val cleanup = owned.cleanup ?: FindingCleanup(scope) {
            // Keep the target indication visible until its exact UWB owner has
            // drained SDK/notice work. Share that owner's retry attempt.
            uwb.drainTarget(owned.binding)?.await()
            drainFindingRevocationNotice(witness = { owned.withdrawal }, remove = {
                manager().cancel(owned.token, SEARCH_ID)
                val removed = CompletableDeferred<Boolean>()
                val withdrawal = LocalNotificationReadback({ SystemClock.elapsedRealtime() },
                    { delay, task -> handler.postDelayed(task, delay); Unit },
                    { task -> handler.removeCallbacks(task) })
                withdrawal.await(owned, current = { searches[owned.token] === owned && !owned.closed },
                    observed = { manager().activeNotifications.none { it.id == SEARCH_ID && it.tag == owned.token } },
                    completed = { removed.complete(it) })
                check(removed.await())
            }, restore = { manager().notify(owned.token, SEARCH_ID, searchNotice(owned)) })
            owned.closed = true
            if (searches[owned.token] === owned) searches.remove(owned.token)
            releaseRetentionIfUnused()
        }.also { owned.cleanup = it }
        val job = cleanup.request(attempt)
        scope.launch {
            try { job.await(); result?.success(echo(owned.binding, "closed")) }
            catch (_: Exception) { result?.error("UNAVAILABLE", "Finding release unconfirmed", null) }
        }
    }
    private fun stopTargetForPolicy() {
        if (::beacon.isInitialized) beacon.checkPolicy()
        if (::uwb.isInitialized) uwb.retireTargets()
        ring?.takeIf { it.current.get() }?.let { requestStop(it, "ended") }
        searches.values.toList().filter { it.current.get() }.forEach { requestSearchStop(it, "searchEnded") }
    }
    internal fun stopForPolicy() {
        if (::uwbPermission.isInitialized) uwbPermission.retireAll()
        if (::uwb.isInitialized) uwb.retireAll()
        if (::feedback.isInitialized) feedback.stopForPolicy()
        if (::navigation.isInitialized) navigation.stopForPolicy()
        stopTargetForPolicy()
    }
    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        permissionActivity = null
        stopForPolicy()
        beacon.close(null)
        feedback.detach()
        navigation.detach()
        uwb.detach()
        policyReceiver?.let { context.unregisterReceiver(it) }; policyReceiver = null
        policyObserved = false
        channel?.setMethodCallHandler(null); channel = null
        // Keep bound/host if any close is uncertain. A new engine cannot adopt
        // it. No automatic resurrection or persisted native session.
        releaseRetentionIfUnused()
    }
    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        permissionActivity = binding
        feedback.attach(binding.activity); navigation.attach(binding.activity); uwb.attach(binding.activity)
    }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        permissionActivity = binding
        feedback.attach(binding.activity); navigation.attach(binding.activity); uwb.attach(binding.activity)
    }
    override fun onDetachedFromActivityForConfigChanges() {
        permissionActivity = null; uwbPermission.retireAll()
        feedback.detach(); navigation.detach(); uwb.detach()
    }
    override fun onDetachedFromActivity() {
        permissionActivity = null; uwbPermission.retireAll()
        feedback.detach(); navigation.detach(); uwb.detach()
    }
}

class FindingActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!localResetPending(context)) FindingPlugin.dispatch(intent)
    }
}

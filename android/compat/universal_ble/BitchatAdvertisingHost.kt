package com.navideck.universal_ble

import android.annotation.TargetApi
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/** Borrow the same peripheral advertiser/epoch; never stop the v4 instance. */
class BitchatAdvertisingOrigin(
    val advertiser: BluetoothLeAdvertiser,
    val context: Context,
    val current: () -> Boolean,
)

/** Captured physical target, borrowed only while its original claim is live. */
class BitchatNotification(
    val characteristic: BluetoothGattCharacteristic,
    val device: BluetoothDevice,
    val current: () -> Boolean,
)

/** Private extension of the pinned BLE plugin, with its original messenger.
 * Existing Pigeon and v4 advertising remain unchanged. A process-wide foreign
 * reservation survives engine detach until its original SDK callback drains.
 */
class BitchatAdvertisingHost @JvmOverloads constructor(
    messenger: BinaryMessenger,
    private val handler: Handler,
    private val origin: (String) -> BitchatAdvertisingOrigin?,
    private val serviceOrigin: (String) -> BitchatGattOrigin?,
    private val centralClose: ((String, (Result<Unit>) -> Unit) -> Unit)? = null,
    private val peripheralRelease: (String) -> Unit = {},
) : MethodChannel.MethodCallHandler {
    companion object {
        const val CHANNEL = "com.nonetchat.ble.bitchat.advertising"
        private val TOKEN = Regex("^[A-Za-z0-9_-]{24}$") // InventoryIds.idBytes=18
        private val SERVICES = setOf(
            "f47b5e2d-4a9e-4c5a-9b3f-8e1d2c3a4b5c",
            "f47b5e2d-4a9e-4c5a-9b3f-8e1d2c3a4b5a",
        )
        private val gate = Any()
        private var reservation: Slot? = null
        private var serviceReservation: ServiceSlot? = null
    }

    private interface Operation {
        fun open(done: (Result<Unit>) -> Unit)
        fun close(retry: Boolean = false, done: (Result<Unit>) -> Unit)
        fun confirmRadioStopped()
        fun refresh()
    }
    private class Slot(val token: String, val service: ServiceSlot) {
        lateinit var operation: Operation

        fun refresh() {
            if (this::operation.isInitialized) operation.refresh()
        }
    }
    private class ServiceSlot(
        val token: String,
        val uuid: String,
        val host: BitchatAdvertisingHost,
    ) {
        lateinit var owner: BitchatGattService
        lateinit var source: BitchatGattOrigin
        var retired = false
        var radioStopped = false
        var acquired = false
        val waitingForConstruction = mutableListOf<(Result<Unit>) -> Unit>()
        val clients = mutableMapOf<String, ClientSlot>()
        val initialized: Boolean get() = this::owner.isInitialized
    }

    private class ClientSlot(val token: String, val parent: ServiceSlot, val device: BluetoothDevice) {
        val waiting = mutableListOf<(Result<Unit>) -> Unit>()
        var started = false
        var insideSdk = false
        var postedReplies = 0
        var disconnected = false
        var failure: Throwable? = null
    }

    private val channel = MethodChannel(messenger, CHANNEL)
    private var disposed = false
    private var owned: Slot? = null
    private var ownedService: ServiceSlot? = null

    init { channel.setMethodCallHandler(this) }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (disposed) { unavailable(result); return }
        try {
            when (call.method) {
                "available" -> {
                    require(call.arguments == null)
                    // API availability permits an attempt, not a hardware claim.
                    result.success(Build.VERSION.SDK_INT >= 26)
                }
                "start" -> {
                    val args = arguments(call, setOf("token", "service", "serviceToken"))
                    val token = token(args["token"])
                    val serviceToken = token(args["serviceToken"])
                    val service = args["service"] as? String ?: throw IllegalArgumentException()
                    require(service in SERVICES)
                    if (Build.VERSION.SDK_INT < 26) { unavailable(result); return }
                    val slot: Slot
                    synchronized(gate) {
                        val parent = checkNotNull(serviceReservation)
                        check(parent.host === this && parent.token == serviceToken &&
                            parent.uuid == service && serviceCurrent(parent))
                        check(reservation == null)
                        slot = Slot(token, parent)
                        reservation = slot // Own before constructors/guards/replies.
                        owned = slot
                        try {
                            slot.operation = Api26Operation(
                                handler, service,
                                {
                                    if (disposed || !serviceCurrent(parent)) null
                                    else origin(service)?.let { original ->
                                        BitchatAdvertisingOrigin(original.advertiser, original.context) {
                                            original.current() && serviceCurrent(parent)
                                        }
                                    }
                                },
                                { !disposed },
                                {
                                    synchronized(gate) {
                                        if (reservation === slot) reservation = null
                                        if (owned === slot) owned = null
                                    }
                                },
                            )
                        } catch (error: Throwable) {
                            // No SDK invocation has begun in a constructor.
                            if (reservation === slot) reservation = null
                            if (owned === slot) owned = null
                            throw error
                        }
                    }
                    slot.operation.open { outcome ->
                        if (outcome.isSuccess) result.success(null) else unavailable(result)
                    }
                }
                "stop", "retryStop" -> {
                    val args = arguments(call, setOf("token"))
                    val token = token(args["token"])
                    val slot = synchronized(gate) { reservation }
                    if (slot == null) result.success(null)
                    else {
                        require(slot.token == token)
                        slot.operation.close(call.method == "retryStop") { outcome ->
                            if (outcome.isSuccess) result.success(null) else unavailable(result)
                        }
                    }
                }
                "closeCentral" -> {
                    val args = arguments(call, setOf("device"))
                    val device = args["device"] as? String ?: throw IllegalArgumentException()
                    val close = centralClose ?: throw IllegalStateException()
                    close(device) { outcome ->
                        handler.post {
                            if (outcome.isSuccess) result.success(null) else unavailable(result)
                        }
                    }
                }
                "releasePeripheral" -> {
                    val args = arguments(call, setOf("device"))
                    peripheralRelease(args["device"] as? String ?: throw IllegalArgumentException())
                    result.success(null)
                }
                "claimPeripheral" -> claimPeripheral(call, result)
                "closePeripheral", "retryClosePeripheral" -> {
                    val args = arguments(call, setOf("token", "client"))
                    val original = token(args["token"])
                    val claimed = token(args["client"])
                    val parent = ownedService
                    if (parent == null) {
                        // As "closeService" below: a service only leaves once all its
                        // clients did, for instance when the radio or server was
                        // replaced. Refusing here would keep a dead link reserved.
                        result.success(null)
                        return
                    }
                    check(parent.token == original)
                    val client = checkNotNull(parent.clients[claimed])
                    closeClient(client, call.method == "retryClosePeripheral") { outcome ->
                        if (outcome.isSuccess) result.success(null) else unavailable(result)
                    }
                }
                "openService" -> openService(call, result)
                "closeService", "retryCloseService" -> {
                    val args = arguments(call, setOf("token"))
                    val token = token(args["token"])
                    val slot = synchronized(gate) { serviceReservation }
                    if (slot == null) result.success(null)
                    else {
                        require(slot.host === this && slot.token == token)
                        closeService(slot, call.method == "retryCloseService") { outcome ->
                            if (outcome.isSuccess) result.success(null) else unavailable(result)
                        }
                    }
                }
                else -> result.notImplemented()
            }
        } catch (_: Throwable) { unavailable(result) }
    }

    private fun openService(call: MethodCall, result: MethodChannel.Result) {
        val args = arguments(call, setOf("token", "service"))
        val token = token(args["token"])
        val uuid = args["service"] as? String ?: throw IllegalArgumentException()
        require(uuid in SERVICES)
        if (Build.VERSION.SDK_INT < 26) { unavailable(result); return }
        val slot = ServiceSlot(token, uuid, this)
        synchronized(gate) {
            check(serviceReservation == null && reservation == null)
            serviceReservation = slot
            ownedService = slot // Reserve before origin or SDK constructors.
        }
        try {
            val source = checkNotNull(serviceOrigin(uuid))
            val owner = BitchatGattService(source, uuid) { releaseService(slot) }
            synchronized(gate) {
                slot.source = source
                slot.owner = owner
            }
        } catch (error: Throwable) {
            // No addService has been submitted by either constructor.
            releaseService(slot)
            throw error
        }
        if (disposed || slot.retired) {
            slot.retired = true
            if (slot.radioStopped) confirmServiceRadioStopped(slot)
            else slot.owner.close {}
            unavailable(result)
            return
        }
        slot.owner.open { outcome ->
            if (outcome.isSuccess && !slot.retired && !disposed) {
                result.success(null)
                // A reply may reenter stop/dispose. Do not admit an advert from
                // inside that original reply before it has actually returned.
                slot.acquired = !slot.retired && !slot.owner.retired && !disposed
            } else unavailable(result)
        }
    }

    private fun newClientToken(): String {
        // InventoryIds.idBytes=18, the same local operation-capability format
        // as the existing service/advertisement tokens; no wire field is added.
        val bytes = ByteArray(18)
        java.security.SecureRandom().nextBytes(bytes)
        return android.util.Base64.encodeToString(bytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
    }

    private fun claimPeripheral(call: MethodCall, result: MethodChannel.Result) {
        val args = arguments(call, setOf("token", "device"))
        val parent = checkNotNull(ownedService)
        check(parent.token == token(args["token"]) && serviceCurrent(parent))
        val address = args["device"] as? String ?: throw IllegalArgumentException()
        check(!parent.source.principalClient(address)) // Never claim an existing v4 subscriber.
        val original = checkNotNull(parent.source.client(address))
        check(serviceCurrent(parent) && !parent.source.principalClient(address))
        val client = synchronized(gate) {
            check(serviceReservation === parent && !parent.retired && !disposed)
            parent.clients.values.firstOrNull { it.device === original && !it.disconnected }
                ?: ClientSlot(newClientToken(), parent, original).also {
                    parent.clients[it.token] = it // Own before callbacks or the reply.
                }
        }
        // The same SDK map is changed only by original native connection state
        // and radio retirement. A replaced entry is never a valid acquisition.
        check(parent.source.client(address) === original && serviceCurrent(parent))
        result.success(client.token)
    }

    private fun closeClient(client: ClientSlot, retry: Boolean, done: (Result<Unit>) -> Unit) {
        val parent = client.parent
        synchronized(gate) {
            check(parent.clients[client.token] === client)
            if (client.failure != null && !retry) {
                postClientReplies(client, listOf(done), Result.failure(checkNotNull(client.failure)))
                return
            }
            if (client.disconnected && !client.insideSdk) {
                if (retry) client.failure = null
                postClientReplies(client, listOf(done), Result.success(Unit))
                return
            }
            client.waiting.add(done)
            if (client.started) return
            client.started = true
            client.insideSdk = true
            if (retry) client.failure = null
        }
        try {
            if (parent.source.serverClosed) {
                synchronized(gate) { client.disconnected = true }
            } else {
                val original = parent.source.client(client.device.address)
                if (original == null && parent.source.current()) {
                    // Native STATE_DISCONNECTED already removed this client;
                    // a Dart synthetic state cannot change this SDK map.
                    synchronized(gate) { client.disconnected = true }
                } else {
                    check(original === client.device) // Never cancel a replacement.
                    if (Build.VERSION.SDK_INT >= 31 && parent.source.context.checkSelfPermission(
                            Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                        throw SecurityException("Original client unavailable")
                    }
                    parent.source.server.cutIncomingLink(client.device)
                    // Android 13 to main refuse to hold a link whose address rotates,
                    // and every version keeps one that another client of this phone
                    // uses. No disconnection ever follows then, and one departed
                    // neighbour would block all the others. Bitchat Android forgets
                    // the client at once; keep waiting for the real event, but no
                    // longer than UpdateCharacteristic waits for its own client.
                    handler.postDelayed({ abandonClient(client) }, 10_000L)
                }
            }
        } catch (error: Throwable) {
            synchronized(gate) { if (client.failure == null) client.failure = error }
        } finally {
            synchronized(gate) { client.insideSdk = false }
            completeClient(client)
        }
    }

    /** The accepted cancellation had no visible effect: give up this client only. */
    private fun abandonClient(client: ClientSlot) {
        synchronized(gate) {
            if (client.disconnected || client.parent.clients[client.token] !== client) return
            client.disconnected = true
        }
        completeClient(client)
    }

    private fun completeClient(client: ClientSlot) {
        val replies: List<(Result<Unit>) -> Unit>
        val outcome: Result<Unit>
        synchronized(gate) {
            if (client.insideSdk || !client.disconnected && client.failure == null) return
            outcome = client.failure?.let { Result.failure(it) } ?: Result.success(Unit)
            replies = client.waiting.toList()
            client.waiting.clear()
            if (outcome.isFailure) client.started = false // Explicit Retry only.
        }
        if (replies.isNotEmpty()) postClientReplies(client, replies, outcome)
        else if (client.parent.owner.closed) releaseService(client.parent)
    }

    private fun postClientReplies(client: ClientSlot, replies: List<(Result<Unit>) -> Unit>, outcome: Result<Unit>) {
        synchronized(gate) { client.postedReplies++ }
        handler.post {
            try {
                check(synchronized(gate) { client.parent.clients[client.token] === client })
                replies.forEach { reply -> kotlin.runCatching { reply(outcome) } }
            } finally {
                synchronized(gate) {
                    client.postedReplies--
                    if (outcome.isSuccess && client.disconnected && !client.insideSdk &&
                        client.postedReplies == 0 && client.waiting.isEmpty() &&
                        client.parent.clients[client.token] === client) {
                        client.parent.clients.remove(client.token)
                    }
                }
                if (client.parent.owner.closed) releaseService(client.parent)
            }
        }
    }

    /** Capture on the original native callback, before the SDK's map removal
     * and before Handler dispatch. A later handler never looks up by address.
     */
    fun queueClientDisconnected(epoch: Long, device: BluetoothDevice): () -> Unit {
        val originals = synchronized(gate) {
            val parent = serviceReservation
            if (parent == null || !parent.initialized || parent.source.callbackEpoch != epoch) emptyList()
            else parent.clients.values.filter { it.device.address.equals(device.address, ignoreCase = true) }
        }
        // The native event closes the current device on this original server.
        // Capture every existing claim now; later same-address claims are not
        // in this snapshot and can never be retired by its Handler delivery.
        val captured = originals
        synchronized(gate) { captured.forEach { it.disconnected = true } }
        // Invoke after the original SDK callback has queued subscription/notify
        // cleanup. The Handler then observes cleanup before replying to Dart.
        return { captured.forEach { completeClient(it) } }
    }

    fun serverClosed(original: BluetoothGattServer, outcome: Result<Unit>) {
        val parent = synchronized(gate) { serviceReservation }
        if (parent == null || !parent.initialized || parent.source.server !== original) return
        if (outcome.isFailure) return // Keep the original reservation for Retry.
        parent.source.serverClosed = true
        for (client in parent.clients.values.toList()) {
            synchronized(gate) { client.disconnected = true }
            completeClient(client)
        }
    }

    private fun releaseService(slot: ServiceSlot) {
        // Original client SDK calls may reenter server closure. Keep the service
        // reservation until those calls have returned too.
        if (synchronized(gate) { slot.clients.values.any { !it.disconnected || it.insideSdk || it.postedReplies != 0 || it.waiting.isNotEmpty() } }) return
        val waiting = slot.waitingForConstruction.toList()
        slot.waitingForConstruction.clear()
        val reportStopped = synchronized(gate) {
            if (serviceReservation === slot) serviceReservation = null
            if (ownedService === slot) {
                ownedService = null
                slot.radioStopped
            } else false
        }
        // Only closers that arrived before SDK submission wait here. A throwing
        // reply cannot retain an empty resource or suppress another closer.
        waiting.forEach { done -> kotlin.runCatching { done(Result.success(Unit)) } }
        if (reportStopped && !disposed) {
            channel.invokeMethod("radioStopped", slot.token)
        }
    }

    private fun serviceCurrent(slot: ServiceSlot): Boolean {
        if (disposed || slot.retired || !slot.acquired || !slot.initialized ||
            slot.owner.retired || slot.owner.closed) return false
        val accepted = try {
            slot.source.current() &&
                slot.source.server.getService(slot.owner.service.uuid) === slot.owner.service
        } catch (_: Throwable) { false }
        return accepted && !disposed && !slot.retired && !slot.owner.retired &&
            synchronized(gate) { serviceReservation === slot }
    }

    /** The extra service is deliberately absent from the SDK's principal
     * characteristic registry. Never widen that registry or broadcast through
     * this path: capture one original claimed client on this original server.
     */
    fun notification(server: BluetoothGattServer, id: String, address: String?): BitchatNotification? {
        if (!id.equals(BitchatGattService.CHARACTERISTIC_UUID, ignoreCase = true) || address == null) return null
        val parent = ownedService ?: return null
        if (!serviceCurrent(parent) || parent.source.server !== server || parent.source.serverClosed) return null
        val client = synchronized(gate) {
            parent.clients.values.firstOrNull { it.device.address.equals(address, ignoreCase = true) &&
                !it.disconnected && !it.started && it.failure == null }
        } ?: return null
        val characteristic = parent.owner.service.getCharacteristic(
            java.util.UUID.fromString(BitchatGattService.CHARACTERISTIC_UUID)) ?: return null
        val current = {
            serviceCurrent(parent) && parent.source.server === server && !parent.source.serverClosed &&
                parent.source.client(client.device.address) === client.device &&
                !parent.source.principalClient(client.device.address) &&
                parent.owner.service.getCharacteristic(characteristic.uuid) === characteristic &&
                synchronized(gate) {
                    ownedService === parent && serviceReservation === parent && !disposed &&
                        !parent.retired && parent.acquired && !parent.owner.retired &&
                        parent.clients[client.token] === client && !client.disconnected &&
                        !client.started && client.failure == null
                }
        }
        return if (current()) BitchatNotification(characteristic, client.device, current) else null
    }

    /** Claim the exact original on Binder before the ordinary v4 epoch guard.
     * Only its observation/cleanup is posted to the existing main handler.
     * Retirement cannot discard the callback needed to drain this owner.
     */
    fun queueServiceAdded(reported: BluetoothGattService, status: Int): Boolean {
        val original = synchronized(gate) {
            val slot = serviceReservation
            if (slot == null || !slot.initialized || slot.owner.service !== reported) null else slot
        } ?: return false
        kotlin.runCatching {
            handler.post { original.owner.added(reported, status) }
        }
        // Failed posting is not physical closure. Keep the original reservation;
        // never forward a claimed foreign callback into the principal domain.
        return true
    }

    private fun closeService(slot: ServiceSlot, retry: Boolean, done: (Result<Unit>) -> Unit) {
        slot.retired = true
        slot.acquired = false
        // Service retirement never removes the service beneath a live advert.
        if (synchronized(gate) { reservation != null }) {
            done(Result.failure(IllegalStateException("Advertising still owned")))
            return
        }
        if (!slot.initialized) {
            slot.waitingForConstruction.add(done)
            return // The original constructor still owns it and its replies.
        }
        val clients = synchronized(gate) { slot.clients.values.toList() }
        if (clients.isEmpty()) {
            if (retry) slot.owner.retryClose(done) else slot.owner.close(done)
            return
        }
        var remaining = clients.size
        var firstError: Throwable? = null
        for (client in clients) closeClient(client, retry) { outcome ->
            if (outcome.isFailure && firstError == null) firstError = outcome.exceptionOrNull()
            remaining--
            if (remaining == 0) {
                val error = firstError
                if (error != null) done(Result.failure(error))
                else if (retry) slot.owner.retryClose(done) else slot.owner.close(done)
            }
        }
    }

    private fun arguments(call: MethodCall, keys: Set<String>): Map<*, *> {
        val args = call.arguments as? Map<*, *> ?: throw IllegalArgumentException()
        require(args.keys == keys)
        return args
    }
    private fun token(value: Any?): String {
        require(value is String && TOKEN.matches(value))
        return value
    }
    private fun unavailable(result: MethodChannel.Result) {
        // No MAC, system exception text, identifier or original token in errors.
        result.error("UNAVAILABLE", "Bitchat advertising unavailable", null)
    }

    fun retireRadio() {
        val originalService = ownedService
        originalService?.retired = true
        originalService?.acquired = false
        val advertisement = owned
        if (advertisement != null) advertisement.operation.close { outcome ->
            if (outcome.isSuccess && originalService != null) {
                closeService(originalService, false) {}
            }
        }
        else if (originalService != null) closeService(originalService, false) {}
    }

    /** Capture before native teardown can reenter and replace the owner. */
    fun captureRadioStopped(): () -> Unit {
        val (service, advertisement) = synchronized(gate) {
            val service = ownedService ?: return {}
            Pair(service, owned?.takeIf { it.service === service })
        }
        return confirm@{
            val confirmed = synchronized(gate) {
                if (ownedService !== service || service.radioStopped ||
                    (owned != null && owned !== advertisement)) false
                else {
                    service.retired = true
                    service.acquired = false
                    service.radioStopped = true
                    true
                }
            }
            if (!confirmed) return@confirm
            advertisement?.operation?.confirmRadioStopped()
            if (service.initialized) confirmServiceRadioStopped(service)
        }
    }

    private fun confirmServiceRadioStopped(service: ServiceSlot) {
        service.source.serverClosed = true
        val clients = synchronized(gate) {
            service.clients.values.toList().also { originals ->
                originals.forEach { it.disconnected = true }
            }
        }
        clients.forEach { completeClient(it) }
        service.owner.confirmRadioStopped()
    }

    fun dispose() {
        disposed = true
        retireRadio() // Retire before removing the handler; keep original replies.
        channel.setMethodCallHandler(null)
    }

    fun captureAdvertisingRefresh(): () -> Unit {
        val original = synchronized(gate) { owned }
        return { if (!disposed) original?.refresh() }
    }

    /** Keep API26-only types out of the host's API24 field signatures. */
    @TargetApi(26)
    private class Api26Operation(
        handler: Handler,
        service: String,
        origin: () -> BitchatAdvertisingOrigin?,
        current: () -> Boolean,
        released: () -> Unit,
    ) : Operation {
        private var captured: BitchatAdvertisingOrigin? = null
        private val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                owner.started(set, if (status == ADVERTISE_SUCCESS) null
                    else UnsupportedOperationException("Bitchat advertising unavailable"))
            }
            override fun onAdvertisingSetStopped(set: AdvertisingSet) { owner.stopped(set) }
            override fun onAdvertisingEnabled(set: AdvertisingSet, enabled: Boolean, status: Int) {
                owner.advertisingEnabled(set, enabled, status == ADVERTISE_SUCCESS)
            }
        }
        private val owner: OwnedAdvertisingSet<AdvertisingSet> = OwnedAdvertisingSet(
            current = { current() && (captured?.current?.invoke() != false) },
            submitStart = start@ { operation ->
                val source = try { origin() } catch (_: Throwable) { null }
                captured = source // Own the original advertiser before guards.
                fun ready(): Boolean = !operation.retired &&
                    try { source?.current?.invoke() == true } catch (_: Throwable) { false }
                if (source == null || !ready()) {
                    // Known pre-submission refusal, unlike a thrown SDK call.
                    operation.started(null, IllegalStateException("Bitchat advertising unavailable"))
                } else {
                    val prepared = try {
                        val parameters = AdvertisingSetParameters.Builder()
                            .setLegacyMode(true)
                            .setConnectable(true)
                            .setScannable(true)
                            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
                            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                            .build()
                        val data = AdvertiseData.Builder()
                            .setIncludeDeviceName(false)
                            .setIncludeTxPowerLevel(false)
                            .addServiceUuid(ParcelUuid.fromString(service))
                            .build()
                        Pair(parameters, data)
                    } catch (error: Throwable) {
                        operation.started(null, error) // No native call started.
                        return@start
                    }
                    if (!ready()) {
                        operation.started(null, IllegalStateException("Bitchat advertising unavailable"))
                        return@start
                    }
                    if (Build.VERSION.SDK_INT >= 31 &&
                        source.context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) !=
                        PackageManager.PERMISSION_GRANTED) {
                        operation.started(null, SecurityException("Bitchat advertising unavailable"))
                        return@start
                    }
                    // No duration/events limit; lifetime is the original owner.
                    // Legacy interval/power match the principal SDK settings.
                    source.advertiser.startAdvertisingSet(
                        prepared.first, prepared.second, null, null, null, 0, 0, callback, handler,
                    )
                }
            },
            submitStop = { _, _ ->
                val source = checkNotNull(captured)
                if (Build.VERSION.SDK_INT >= 31 &&
                    source.context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) !=
                    PackageManager.PERMISSION_GRANTED) {
                    throw SecurityException("Bitchat advertising unavailable")
                }
                source.advertiser.stopAdvertisingSet(callback)
            },
            submitEnable = { set, enabled ->
                val source = checkNotNull(captured)
                if (Build.VERSION.SDK_INT >= 31 &&
                    source.context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) !=
                    PackageManager.PERMISSION_GRANTED) {
                    throw SecurityException("Bitchat advertising unavailable")
                }
                set.enableAdvertising(enabled, 0, 0)
            },
            onClosed = released,
        )
        override fun open(done: (Result<Unit>) -> Unit) {
            owner.open { outcome -> done(outcome.map { Unit }) }
        }
        override fun close(retry: Boolean, done: (Result<Unit>) -> Unit) {
            if (retry) owner.retryClose(done) else owner.close(done)
        }
        override fun confirmRadioStopped() = owner.confirmRadioStopped()
        override fun refresh() = owner.refresh()
    }
}

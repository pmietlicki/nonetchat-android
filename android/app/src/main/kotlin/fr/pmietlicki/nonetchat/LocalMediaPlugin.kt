package fr.pmietlicki.nonetchat

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import fr.pmietlicki.nonetchat.monitor.RecordingPurposeAuthority
import fr.pmietlicki.nonetchat.monitor.RecordingOwnedFile
import fr.pmietlicki.nonetchat.monitor.SelectedRecordingProgram
import fr.pmietlicki.nonetchat.monitor.VoiceMemoNativeProgram
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/** Engine-local audio foreground service and indicator. Memo capture uses
 * its own local gesture, bound file and native worker. */
class LocalMediaPlugin : FlutterPlugin, ActivityAware {
    private lateinit var context: Context
    private var channel: MethodChannel? = null
    private var memoChannel: MethodChannel? = null
    private var memo: VoiceMemoPresentation? = null
    private var closedMemo: Pair<VoiceMemoKey, Map<String, Any>>? = null
    private var messenger: BinaryMessenger? = null
    private var receivedPurpose: ReceivedRecordingPurpose? = null
    private var activity: Activity? = null
    private var normalMode = false
    private var claim: LocalMediaOwnership.Claim? = null
    private var presentation: MethodChannel.Result? = null
    private var service: LocalMediaService? = null
    private var title = ""
    private var body = ""
    private var stop = ""
    private var stopping = ""
    private var recordingBody = ""
    private var generation = 0
    private class RecordingPresentation(val owner: LocalMediaOwnership.Claim,
        val token: String, val on: Boolean, val kind: LocalMediaOwnership.RecordingKind)
    private var recordingPresentation: RecordingPresentation? = null
    private val handler = Handler(Looper.getMainLooper())
    private val readback = LocalNotificationReadback(
        { SystemClock.elapsedRealtime() },
        { delay, task -> handler.postDelayed(task, delay); Unit },
        { task -> handler.removeCallbacks(task) },
    )
    private val ownership = LocalMediaOwnership(
        { SystemClock.elapsedRealtime() },
        { role -> role == LocalMediaOwnership.Role.VOICE_MEMO ||
            normalMode && DiscoverySettings(context).eligible },
        { visible() },
    )
    companion object {
        internal var bound: LocalMediaPlugin? = null
        private const val PURPOSE = "fr.pmietlicki.nonetchat.MEDIA_PURPOSE"
        private const val RECORDING = "fr.pmietlicki.nonetchat.RECORDING_PURPOSE"
        private const val RECORDING_KIND = "fr.pmietlicki.nonetchat.RECORDING_KIND"
        internal fun forMessenger(value: BinaryMessenger): LocalMediaPlugin? =
            bound?.takeIf { it.messenger === value && it.channel != null }
    }

    private fun visible(): Boolean {
        val host = activity ?: return false
        return !host.isFinishing && !host.isDestroyed &&
            (host as? LifecycleOwner)?.lifecycle?.currentState
                ?.isAtLeast(Lifecycle.State.RESUMED) == true
    }
    private fun manager() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun notificationsAllowed(
        role: LocalMediaOwnership.Role = LocalMediaOwnership.Role.MONITOR,
    ): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 26 ||
                manager().getNotificationChannel(role.notificationChannelId)?.importance != NotificationManager.IMPORTANCE_NONE)
    private fun microphoneAllowed(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun cameraAllowed(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun capturePermissions(owned: LocalMediaOwnership.Claim): Boolean =
        !owned.role.usesMicrophone ||
            (microphoneAllowed() && (!owned.camera || cameraAllowed()))

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        messenger = binding.binaryMessenger
        generation++
        // An uncertain old engine's capture may keep its indicator. Keep the
        // rest of the new application usable; it cannot adopt that media owner.
        if (bound == null) bound = this
        channel = MethodChannel(binding.binaryMessenger, "fr.pmietlicki.nonetchat/local_media").also {
            it.setMethodCallHandler { call, result ->
                try { handle(call, result) }
                catch (_: Exception) { result.error("UNAVAILABLE", "Local media indicator unavailable", null) }
            }
        }
        memoChannel = MethodChannel(binding.binaryMessenger, "fr.pmietlicki.nonetchat/voice_memos").also {
            it.setMethodCallHandler { call, result ->
                try { handleMemo(call, result) }
                catch (_: Exception) { memoError(result) }
            }
        }
    }

    private fun label(call: MethodCall, key: String): String = (call.argument<String>(key) ?: "").also {
        require(it.isNotBlank() && it.length <= 256)
    }

    private fun reserveMedia(token: String, account: String, role: LocalMediaOwnership.Role,
        camera: Boolean = false): LocalMediaOwnership.Claim {
        val fresh = ownership.reserve(token, account, role, camera)
            ?: error("Media purpose unavailable")
        if (!DiscoveryRuntime.owners.mediaStarted(fresh)) {
            ownership.released(fresh)
            error("Media runtime already reserved")
        }
        claim = fresh
        return fresh
    }

    private fun presentMedia(fresh: LocalMediaOwnership.Claim, result: MethodChannel.Result) {
        presentation = result
        try {
            ContextCompat.startForegroundService(context,
                Intent(context, LocalMediaService::class.java).setAction(LocalMediaService.START)
                    .putExtra("token", fresh.token))
        } catch (_: Exception) {
            failedPresentation(fresh)
        }
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "recordingCapabilities" -> result.success(2)
            "present" -> {
                check(bound === this && claim == null && visible() && notificationsAllowed())
                val role = when (call.argument<String>("role")) {
                    "monitor" -> LocalMediaOwnership.Role.MONITOR
                    "listener" -> LocalMediaOwnership.Role.LISTENER
                    else -> throw IllegalArgumentException("Invalid media role")
                }
                check(role != LocalMediaOwnership.Role.MONITOR || microphoneAllowed())
                val camera = call.argument<Boolean>("camera") == true
                check(!camera || (role == LocalMediaOwnership.Role.MONITOR && cameraAllowed()))
                val nextTitle = label(call, "title"); val nextBody = label(call, "body")
                val nextStop = label(call, "stop"); val nextStopping = label(call, "stopping")
                normalMode = call.argument<Boolean>("normalMode") == true
                val fresh = reserveMedia(call.argument<String>("token") ?: "",
                    call.argument<String>("account") ?: "", role, camera)
                title = nextTitle; body = nextBody; stop = nextStop; stopping = nextStopping
                presentMedia(fresh, result)
            }
            "capture" -> {
                val owned = matching(call)
                check(capturePermissions(owned) && notificationsAllowed() && ownership.reserveCapture(owned))
                result.success(true)
            }
            "active" -> {
                val owned = matching(call)
                check(notificationsAllowed() && capturePermissions(owned) && ownership.activated(owned))
                result.success(true)
            }
            "state" -> {
                val owned = matching(call)
                val current = ownership.current(owned) && notificationsAllowed() &&
                    capturePermissions(owned)
                if (!current) requestStop(owned.token)
                result.success(current)
            }
            "recording" -> recording(call, result)
            "release" -> {
                if (claim == null) { result.success(null); return }
                val owned = matching(call)
                // Only the local resource owner calls this after its SDK/PCM
                // close future succeeds. A peer control can never invoke it.
                presentation?.error("CANCELLED", "Media presentation retired", null)
                presentation = null
                releaseIndicator(owned)
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    private fun recording(call: MethodCall, result: MethodChannel.Result) {
        val owned = matching(call)
        val token = call.argument<String>("recordingToken") ?: ""
        val on = call.argument<Boolean>("on") ?: error("Invalid recording state")
        val kind = when (call.argument<String>("recordingKind")) {
            null, "audio" -> LocalMediaOwnership.RecordingKind.AUDIO
            "audioVideo" -> LocalMediaOwnership.RecordingKind.AUDIO_VIDEO
            else -> error("Invalid recording kind")
        }
        val label = if (on) call.argument<String>("body") ?: "" else ""
        val native = receivedPurpose
        if (native != null && native.authority.held() && native.owned === owned && native.token == token) {
            check(on && native.kind == kind && native.authority.revalidate())
            result.success(true) // Same live disclosure, never a new native loan.
            return
        }
        if (on) {
            check(!readback.pending)
            require(label.isNotBlank() && label.length <= 256)
            check(notificationsAllowed() && ownership.reserveRecording(owned, token, kind))
            recordingBody = label
        } else {
            if (!ownership.ownsRecording(owned, token)) {
                result.success(true) // An old nonce cannot hide its successor.
                return
            }
            val pending = recordingPresentation
            if (pending?.owner === owned && pending.token == token && pending.on) {
                readback.cancel(pending)
            }
            check(!readback.pending)
        }
        // Keep ownership if publication/observation fails after a partial post.
        val request = RecordingPresentation(owned, token, on, kind)
        val issued = generation
        recordingPresentation = request
        try {
            manager().notify(LocalMediaService.ID,
                notification(owned, stopping = owned.retired, hideRecording = !on))
            readback.await(request, current = {
                generation == issued && channel != null && claim === owned &&
                    ownership.ownsRecording(owned, token) && owned.recordingKind == kind && (!on ||
                    (ownership.current(owned) && notificationsAllowed() &&
                    (owned.role == LocalMediaOwnership.Role.MONITOR || visible())))
            }, observed = {
                val posted = manager().activeNotifications.firstOrNull { it.id == LocalMediaService.ID }
                val notice = posted?.notification?.extras?.let {
                    LocalMediaNotice(it.getString(PURPOSE), it.getString(RECORDING),
                        it.getCharSequence(Notification.EXTRA_TEXT), it.getString(RECORDING_KIND))
                }
                recordingNoticeMatches(notice, owned.token, token, on, label, kindLabel(kind))
            }, completed = { confirmed ->
                if (recordingPresentation === request) recordingPresentation = null
                if (generation == issued && channel != null) {
                    if (!confirmed) result.error("CANCELLED", "Recording indicator not confirmed", null)
                    else try {
                        if (on) check(ownership.confirmRecording(owned, token, kind))
                        if (!on) {
                            check(ownership.recordingReleased(owned, token))
                            recordingBody = ""
                        }
                        result.success(true)
                    } catch (_: Exception) {
                        result.error("UNAVAILABLE", "Recording indicator unavailable", null)
                    }
                }
            })
        } catch (error: Exception) {
            if (recordingPresentation === request) recordingPresentation = null
            throw error
        }
    }

    private fun kindLabel(kind: LocalMediaOwnership.RecordingKind): String =
        if (kind == LocalMediaOwnership.RecordingKind.AUDIO_VIDEO) "audioVideo" else "audio"

    private fun retireReceivedPurpose() {
        try { receivedPurpose?.authority?.retire() }
        catch (_: Throwable) { /* Admission is false; the original remains held. */ }
    }

    /** The recording bridge passes its own actual messenger, never a singleton. */
    internal fun prepareReceivedRecording(engine: BinaryMessenger, mediaToken: String,
        account: String, recordingToken: String, kindName: String,
        fileAccount: String): ReceivedRecordingPurpose {
        check(Looper.myLooper() === Looper.getMainLooper() && messenger === engine &&
            channel != null && bound === this && visible())
        val owned = claim ?: error("Missing original media owner")
        check(owned.token == mediaToken && owned.account == account)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(account.toByteArray(Charsets.UTF_8))
        val hash = String.format(java.util.Locale.ROOT, "%064x", java.math.BigInteger(1, digest))
        check(hash == fileAccount)
        val kind = when (kindName) {
            "audio" -> LocalMediaOwnership.RecordingKind.AUDIO
            "audioVideo" -> LocalMediaOwnership.RecordingKind.AUDIO_VIDEO
            else -> error("Invalid original recording kind")
        }
        check(ownership.mayBorrowReceivedRecording(owned, recordingToken, kind))
        check(receivedPurpose?.authority?.held() != true)
        receivedPurpose = null
        return ReceivedRecordingPurpose(owned, recordingToken, kind, engine).also {
            receivedPurpose = it
        }
    }

    internal inner class ReceivedRecordingPurpose(
        val owned: LocalMediaOwnership.Claim, val token: String,
        val kind: LocalMediaOwnership.RecordingKind, val engine: BinaryMessenger,
    ) {
        val issued = generation
        @Volatile private var program: SelectedRecordingProgram? = null
        private val nativeOwner = object : RecordingPurposeAuthority.Owner {
            override fun revoked() { program?.retire(true) }
            override fun released(): Boolean = program?.state()?.released == true
        }
        val authority = RecordingPurposeAuthority(object : RecordingPurposeAuthority.Platform {
            override fun isCurrentThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()
            override fun post(action: Runnable): Boolean = handler.post(action)
            override fun currentOriginalClaim(): Boolean = nativeRecordingCurrent(this@ReceivedRecordingPurpose)
        }, { released ->
            if (authorityIdentity(released) && receivedPurpose === this@ReceivedRecordingPurpose) {
                receivedPurpose = null
                program = null
            }
        })
        private fun authorityIdentity(value: RecordingPurposeAuthority): Boolean = authority === value
        fun bind(original: SelectedRecordingProgram) {
            check(Looper.myLooper() === Looper.getMainLooper() && program == null)
            program = original
            authority.bind(nativeOwner)
        }
        fun released() { authority.released(nativeOwner) }
        fun releaseUnused() { check(program == null); authority.releaseUnused() }
        fun started(): Boolean = program?.state()?.started == true
    }

    /** All Android policy/notification reads stay on the real platform thread. */
    private fun nativeRecordingCurrent(purpose: ReceivedRecordingPurpose): Boolean {
        if (Looper.myLooper() !== Looper.getMainLooper() || purpose.issued != generation ||
            messenger !== purpose.engine || channel == null || bound !== this ||
            claim !== purpose.owned || (receivedPurpose != null && receivedPurpose !== purpose) ||
            !normalMode || !DiscoverySettings(context).eligible ||
            !ownership.currentReceivedRecording(purpose.owned, purpose.token, purpose.kind) ||
            !notificationsAllowed() || (!purpose.started() && !visible())) return false
        val notice = manager().activeNotifications.firstOrNull { it.id == LocalMediaService.ID }
            ?.notification?.extras?.let {
                LocalMediaNotice(it.getString(PURPOSE), it.getString(RECORDING),
                    it.getCharSequence(Notification.EXTRA_TEXT), it.getString(RECORDING_KIND))
            }
        if (!recordingNoticeMatches(notice, purpose.owned.token, purpose.token, true,
                recordingBody, kindLabel(purpose.kind))) return false
        return purpose.issued == generation && messenger === purpose.engine &&
            claim === purpose.owned && channel != null && bound === this &&
            ownership.currentReceivedRecording(purpose.owned, purpose.token, purpose.kind) &&
            (purpose.started() || visible())
    }

    private fun matching(call: MethodCall): LocalMediaOwnership.Claim =
        (claim ?: throw IllegalStateException("No media owner")).also {
            check(it.role != LocalMediaOwnership.Role.VOICE_MEMO)
            check(call.argument<String>("token") == it.token && call.argument<String>("account") == it.account)
        }

    private fun memoError(result: MethodChannel.Result) =
        result.error("UNAVAILABLE", "Local memo unavailable", null)

    private fun handleMemo(call: MethodCall, result: MethodChannel.Result) {
        if (call.method != "present" && call.method != "start" && call.method != "pause" &&
            call.method != "resume" && call.method != "stop") {
            result.notImplemented()
            return
        }
        val fields = call.arguments as? Map<*, *> ?: error("Missing memo arguments")
        val key = VoiceMemoKey.parse(fields)
        if (call.method == "present") {
            presentMemo(call, key, result)
            return
        }
        val original = memo
        if (call.method == "stop") {
            if (original?.key == key) stopMemo(original, result)
            else {
                val closed = closedMemo?.takeIf { it.first == key }?.second
                if (closed != null || original == null) {
                    result.success(closed ?: memoReceipt(key, null))
                } else memoError(result)
            }
            return
        }
        check(original?.key == key && claim === original.claim && ownership.current(original.claim))
        when (call.method) {
            "start" -> startMemo(original, fields, result)
            "pause" -> changeMemo(original, resuming = false, result)
            "resume" -> changeMemo(original, resuming = true, result)
        }
    }

    private fun presentMemo(call: MethodCall, key: VoiceMemoKey, result: MethodChannel.Result) {
        val role = LocalMediaOwnership.Role.VOICE_MEMO
        check(bound === this && claim == null && memo == null && closedMemo?.first != key &&
            visible() && microphoneAllowed() && notificationsAllowed(role))
        val nextTitle = label(call, "title")
        val preparing = label(call, "preparing")
        val recording = label(call, "recording")
        val paused = label(call, "paused")
        val pause = label(call, "pause")
        val finish = label(call, "finish")
        val finishing = label(call, "finishing")
        val gesture = VoiceMemoGesture(checkNotNull(activity))
        val owned = try {
            reserveMedia(key.token, key.account, role)
        } catch (error: Exception) {
            gesture.retire()
            throw error
        }
        title = nextTitle; body = preparing; stop = finish; stopping = finishing
        memo = VoiceMemoPresentation(key, owned, recording, paused, pause).also { it.gesture = gesture }
        presentMedia(owned, result)
    }

    private fun startMemo(original: VoiceMemoPresentation, fields: Map<*, *>, result: MethodChannel.Result) {
        val owned = original.claim
        val gesture = checkNotNull(original.gesture)
        check(original.program == null && gesture.current && visible() && service != null &&
            microphoneAllowed() && notificationsAllowed(owned.role))
        val path = OwnedRecordingReadIntent.text(fields, "path", Int.MAX_VALUE)
        val binding = OwnedRecordingReadIntent.text(fields, "fileBinding", 64)
        val budget = OwnedRecordingReadIntent.integer(fields, "fileBudget")
        val descriptor = OwnedRecordingReadIntent.integer(fields, "fileLock")
        require(path.startsWith("/") && fields["fileAccount"] == original.key.account &&
            Regex("[0-9a-f]{64}").matches(binding) && budget in 1..2000000000L &&
            descriptor in 0..Int.MAX_VALUE.toLong())
        check(ownership.reserveCapture(owned))
        val program = VoiceMemoNativeProgram(path, budget,
            context.getSystemService(AudioManager::class.java) ?: error("Missing audio service"),
            { event -> handler.post { onMemoEvent(original, event) } },
            { peak -> handler.post { sendMemoLevel(original, peak) } },
        )
        original.program = program
        program.start({
            // JNI duplicates the original descriptor before the channel handler yields.
            RecordingOwnedFile.borrowVoiceMemo(context, original.key.account, original.key.file,
                binding, budget, descriptor.toInt())
        }, { gesture.current && microphoneAllowed() }).whenComplete { started, failure ->
            handler.post {
                val admitted = failure == null && started == true && claim === owned &&
                    original.gesture === gesture && gesture.current && visible() &&
                    microphoneAllowed() && notificationsAllowed(owned.role) && ownership.activated(owned)
                endMemoGesture(original, gesture)
                if (admitted && publishMemoState(original, active = !original.paused)) {
                    result.success(true)
                } else {
                    memoError(result)
                    if (memo === original) stopMemo(original, keep = false)
                }
            }
        }
    }

    private fun endMemoGesture(original: VoiceMemoPresentation, gesture: VoiceMemoGesture) {
        gesture.retire()
        if (original.gesture === gesture) original.gesture = null
    }

    private fun changeMemo(original: VoiceMemoPresentation, resuming: Boolean, result: MethodChannel.Result?) {
        val program = checkNotNull(original.program)
        check(original.claim.active && original.gesture == null)
        val gesture = if (resuming) {
            check(visible() && service != null && microphoneAllowed() &&
                notificationsAllowed(original.claim.role))
            VoiceMemoGesture(checkNotNull(activity)).also { original.gesture = it }
        } else null
        val change = if (gesture == null) program.pause()
            else program.resume { gesture.current && microphoneAllowed() }
        change.whenComplete { changed, failure ->
            handler.post {
                val withdrawn = gesture != null && !gesture.current
                if (gesture != null) endMemoGesture(original, gesture)
                if (memo !== original || original.claim.retired) {
                    result?.success(false)
                } else if (failure != null) {
                    result?.let(::memoError)
                    failMemo(original)
                } else if (changed != true) {
                    result?.success(false)
                } else if (withdrawn) {
                    changeMemo(original, resuming = false, null)
                    result?.success(false)
                } else if (publishMemoState(original, active = resuming)) {
                    if (result == null && !resuming) sendMemoEvent(original, "paused")
                    result?.success(true)
                } else {
                    result?.let(::memoError)
                    failMemo(original)
                }
            }
        }
    }

    private fun publishMemoState(original: VoiceMemoPresentation, active: Boolean): Boolean {
        original.paused = !active
        original.recording(SystemClock.elapsedRealtime(), active)
        return try {
            if (!notificationsAllowed(original.claim.role)) false
            else {
                manager().notify(LocalMediaService.ID, notification(original.claim, stopping = false))
                true
            }
        } catch (_: Exception) { false }
    }

    private fun sendMemoEvent(original: VoiceMemoPresentation, event: String) {
        memoChannel?.invokeMethod("state", original.key.fields() + ("event" to event))
    }

    private fun sendMemoLevel(original: VoiceMemoPresentation, peak: Int) {
        if (memo === original && claim === original.claim && original.since != null &&
            !original.claim.retired && visible() && activity?.hasWindowFocus() == true) {
            memoChannel?.invokeMethod("level", original.key.fields() + ("peak" to peak))
        }
    }

    private fun failMemo(original: VoiceMemoPresentation) {
        sendMemoEvent(original, "failed")
        stopMemo(original, keep = false)
    }

    private fun onMemoEvent(original: VoiceMemoPresentation, event: VoiceMemoNativeProgram.Event) {
        if (memo !== original || original.claim.retired) return
        when (event) {
            VoiceMemoNativeProgram.Event.INTERRUPTED ->
                if (publishMemoState(original, active = false)) sendMemoEvent(original, "interrupted")
                else failMemo(original)
            VoiceMemoNativeProgram.Event.LIMIT_REACHED -> {
                sendMemoEvent(original, "limit")
                stopMemo(original)
            }
            VoiceMemoNativeProgram.Event.FAILED -> failMemo(original)
        }
    }

    private fun memoReceipt(key: VoiceMemoKey, file: RecordingOwnedFile.Closed?): Map<String, Any> =
        key.fields() + mapOf("released" to true, "valid" to (file?.valid == true), "bytes" to (file?.bytes ?: 0L))

    private fun finishMemo(original: VoiceMemoPresentation, receipt: Map<String, Any>, result: MethodChannel.Result?) {
        if (memo === original) {
            original.closed = receipt
            try { releaseIndicator(original.claim) }
            catch (_: Exception) {
                result?.let(::memoError)
                return
            }
            closedMemo = original.key to receipt
        }
        result?.success(receipt)
    }

    private fun stopMemo(original: VoiceMemoPresentation, result: MethodChannel.Result? = null, keep: Boolean = true) {
        original.gesture?.let { endMemoGesture(original, it) }
        ownership.requestStop(original.key.token)
        original.recording(SystemClock.elapsedRealtime(), active = false)
        val pending = presentation
        presentation = null
        pending?.let(::memoError)
        val prior = original.closed
        val program = original.program
        if (prior != null || program == null) {
            finishMemo(original, prior ?: memoReceipt(original.key, null), result)
            return
        }
        try { manager().notify(LocalMediaService.ID, notification(original.claim, stopping = true)) }
        catch (_: Exception) { /* Notification denial cannot retain a microphone. */ }
        program.stop(keep).whenComplete { closed, failure ->
            handler.post {
                if (failure == null) finishMemo(original, memoReceipt(original.key, closed), result)
                else result?.let(::memoError)
            }
        }
    }

    internal fun pauseMemoFromNotification(token: String?) {
        val original = memo ?: return
        if (original.key.token != token || original.claim.retired || original.since == null ||
            original.gesture != null) return
        changeMemo(original, resuming = false, null)
    }

    internal fun pending(token: String?): LocalMediaOwnership.Claim? = claim?.takeIf {
        it.token == token && ownership.current(it) && notificationsAllowed(it.role) &&
            capturePermissions(it) && (it.role != LocalMediaOwnership.Role.VOICE_MEMO || memo?.gesture?.current == true)
    }
    internal fun memoPresentationUnavailable(token: String?) {
        memo?.takeIf { it.key.token == token && !it.claim.presented }?.let {
            failedPresentation(it.claim)
        }
    }
    internal fun presented(owned: LocalMediaOwnership.Claim, host: LocalMediaService): Boolean {
        if (claim !== owned || !ownership.presentationConfirmed(owned)) {
            failedPresentation(owned); return false
        }
        service = host
        val pending = presentation
        presentation = null
        pending?.success(true)
        return true
    }
    internal fun retains(owned: LocalMediaOwnership.Claim) = claim === owned && !owned.released
    private fun releaseIndicator(owned: LocalMediaOwnership.Claim) {
        check(owned.recordingToken == null)
        ownership.requestStop(owned.token)
        service?.releaseFor(owned)
        manager().cancel(LocalMediaService.ID)
        // Keep the claim/engine owner when native cleanup throws above.
        ownership.released(owned)
        if (memo?.claim === owned) {
            memo?.gesture?.retire()
            memo = null
        }
        claim = null
        service = null
        DiscoveryRuntime.owners.mediaStopped(owned)
        DiscoveryRuntime.sleepIfUnused()
        if (messenger == null && bound === this) bound = null
    }
    internal fun failedPresentation(owned: LocalMediaOwnership.Claim) {
        if (claim !== owned) return
        val pending = presentation
        presentation = null
        if (!owned.presented) {
            // SDK admission has never been granted. If notification cleanup
            // fails, leave the claim available to Dart's explicit release retry.
            try { releaseIndicator(owned) } catch (_: Exception) { }
        } else requestStop(owned.token)
        pending?.error("CANCELLED", "Media presentation not confirmed", null)
    }
    internal fun requestStop(token: String?) {
        memo?.takeIf { it.key.token == token }?.let {
            if (!it.claim.retired) sendMemoEvent(it, "stopped")
            stopMemo(it)
            return
        }
        val owned = ownership.requestStop(token ?: "") ?: return
        if (receivedPurpose?.owned === owned) retireReceivedPurpose()
        recordingPresentation?.takeIf { it.owner === owned && it.on }?.let { readback.cancel(it) }
        if (!owned.presented) {
            // No SDK can start before present succeeds. Complete that pending
            // call now, otherwise its caller would wait for its own stop.
            failedPresentation(owned)
            return
        }
        try { manager().notify(LocalMediaService.ID, notification(owned, stopping = true)) }
        catch (_: Exception) { /* Notification denial must not suppress the stop. */ }
        channel?.invokeMethod("stop", mapOf("token" to owned.token, "account" to owned.account))
    }
    internal fun serviceLost(owned: LocalMediaOwnership.Claim) {
        if (claim === owned) requestStop(owned.token)
    }
    fun stopForPolicy(includeVoiceMemo: Boolean = true) {
        retireReceivedPurpose()
        claim?.takeIf { includeVoiceMemo || it.role != LocalMediaOwnership.Role.VOICE_MEMO }
            ?.let { requestStop(it.token) }
    }

    internal fun notification(owned: LocalMediaOwnership.Claim, stopping: Boolean,
        hideRecording: Boolean = false): Notification {
        val channelId = owned.role.notificationChannelId
        if (Build.VERSION.SDK_INT >= 26) manager().createNotificationChannel(
            NotificationChannel(channelId, title, NotificationManager.IMPORTANCE_LOW))
        val stopIntent = Intent(context, LocalMediaService::class.java).setAction(LocalMediaService.STOP)
            .setData(Uri.parse("nonetchat-media:${owned.token}")).putExtra("token", owned.token)
        val stopAction = PendingIntent.getService(context, LocalMediaService.ID, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(context, LocalMediaService.ID,
            Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val hide = hideRecording || recordingPresentation?.let { it.owner === owned && !it.on } == true
        val extras = Bundle().apply {
            putString(PURPOSE, owned.token)
            if (!hide) owned.recordingToken?.let {
                putString(RECORDING, it)
                owned.recordingKind?.let { kind -> putString(RECORDING_KIND, kindLabel(kind)) }
            }
        }
        val original = memo?.takeIf { it.claim === owned }
        val text = when {
            stopping -> this.stopping
            original?.since != null -> original.recordingLabel
            original?.paused == true -> original.pausedLabel
            !hide && owned.recordingToken != null -> recordingBody
            else -> body
        }
        val notification = NotificationCompat.Builder(context, channelId)
            .addExtras(extras)
            .setSmallIcon(R.drawable.ic_discovery).setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open).setDeleteIntent(stopAction)
            .setOngoing(true).setOnlyAlertOnce(true).setLocalOnly(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        if (!stopping && original?.since != null) {
            val elapsed = original.audioMillis + SystemClock.elapsedRealtime() - checkNotNull(original.since)
            notification.setWhen(System.currentTimeMillis() - elapsed).setShowWhen(true).setUsesChronometer(true)
            val pauseIntent = Intent(context, LocalMediaService::class.java).setAction(LocalMediaService.PAUSE_MEMO)
                .setData(Uri.parse("nonetchat-memo-pause:${owned.token}")).putExtra("token", owned.token)
            val pauseAction = PendingIntent.getService(context, LocalMediaService.ID, pauseIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            notification.addAction(0, original.pauseLabel, pauseAction)
        }
        return notification.addAction(0, stop, stopAction).build()
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        readback.cancel()
        stopForPolicy()
        generation++
        channel?.setMethodCallHandler(null)
        channel = null
        memoChannel?.setMethodCallHandler(null)
        memoChannel = null
        messenger = null
        activity = null
        // Do not hide an unconfirmed capture on a teardown error. Normal graph
        // disposal releases the resource and indicator before engine disposal.
        if (claim == null && bound === this) bound = null
    }
    override fun onAttachedToActivity(binding: ActivityPluginBinding) { activity = binding.activity }
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) { activity = binding.activity }
    override fun onDetachedFromActivityForConfigChanges() { memo?.gesture?.retire(); activity = null }
    override fun onDetachedFromActivity() { memo?.gesture?.retire(); activity = null }
}

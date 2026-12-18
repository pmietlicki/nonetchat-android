package fr.pmietlicki.nonetchat

/** Process-local ownership only. No persisted microphone grant, timer wake,
 * Intent receiver or Android API can construct/activate a capture from here.
 * The plugin must separately enforce microphone/notification permissions and
 * only confirm a presentation after startForeground actually succeeds. */
internal class LocalMediaOwnership(
    private val now: () -> Long,
    private val allowed: (Role) -> Boolean,
    private val visible: () -> Boolean,
) {
    enum class Role(val usesMicrophone: Boolean) {
        MONITOR(true), LISTENER(false), VOICE_MEMO(true);

        val notificationChannelId: String
            get() = if (this == VOICE_MEMO) "nonetchat_voice_memos_v1" else "nonetchat_local_media_v1"
    }
    enum class RecordingKind { AUDIO, AUDIO_VIDEO }
    class Claim internal constructor(
        val token: String,
        val account: String,
        val role: Role,
        internal val issuedAt: Long,
        val camera: Boolean,
    ) {
        var presented = false
            internal set
        var active = false
            internal set
        var acquiring = false
            internal set
        var retired = false
            internal set
        var released = false
            internal set
        var recordingToken: String? = null
            private set

        var recordingKind: RecordingKind? = null
            private set
        var recordingConfirmed = false
            private set
        internal fun markRecording(token: String?, kind: RecordingKind?) {
            recordingToken = token; recordingKind = kind; recordingConfirmed = false
        }
        internal fun confirmRecording() { recordingConfirmed = true }
    }
    // NoiseSessionPolicy.responderTimeout, checked with local elapsed time.
    companion object { const val START_BUDGET_MS = 20_000L }
    private var owner: Claim? = null

    fun reserve(token: String, account: String, role: Role, camera: Boolean = false): Claim? {
        if (owner != null || !allowed(role) || !visible() ||
            (camera && role != Role.MONITOR) ||
            !Regex("^[A-Za-z0-9_-]{24}$").matches(token) ||
            account.isBlank() || account.length > 256) return null
        return Claim(token, account, role, now(), camera).also { owner = it }
    }

    fun current(claim: Claim): Boolean {
        if (owner !== claim || claim.released || claim.retired) return false
        if (!allowed(claim.role) || (!claim.active &&
            (!visible() || now() - claim.issuedAt >= START_BUDGET_MS))) {
            claim.retired = true
            return false
        }
        return true
    }

    fun presentationConfirmed(claim: Claim): Boolean {
        if (!current(claim)) return false
        claim.presented = true
        return true
    }

    /** This is not a remote command: the local Dart/native capture handshake
     * calls it, still visible, after a fresh gesture and confirmed indicator.
     * LISTENER can never pass this check or acquire a microphone capability. */
    fun mayCapture(claim: Claim): Boolean =
        current(claim) && claim.presented && claim.role.usesMicrophone &&
            !claim.active && !claim.acquiring

    fun reserveCapture(claim: Claim): Boolean {
        if (!mayCapture(claim)) return false
        claim.acquiring = true
        return true
    }

    fun activated(claim: Claim): Boolean {
        if (!current(claim) || !claim.presented || claim.active ||
            (claim.role.usesMicrophone && !claim.acquiring)) return false
        claim.active = true
        claim.acquiring = false
        return true
    }

    /** Indicator only: no recording, capture or remote Start authority.
     * A parent starts from its visible page; an already active monitor can
     * disclose the parent's recording while its screen is asleep. */
    fun reserveRecording(claim: Claim, token: String, kind: RecordingKind = RecordingKind.AUDIO): Boolean {
        if (!current(claim) || !claim.active || !claim.presented || claim.role == Role.VOICE_MEMO ||
            (claim.role == Role.LISTENER && !visible()) ||
            !Regex("^[A-Za-z0-9_-]{24}$").matches(token) ||
            (claim.recordingToken != null && (claim.recordingToken != token || claim.recordingKind != kind))) return false
        claim.markRecording(token, kind)
        return true
    }

    fun ownsRecording(claim: Claim, token: String): Boolean =
        owner === claim && !claim.released && claim.recordingToken == token

    /** Main-thread notification readback confirms this exact token and kind.
     * Reservation alone never grants a selected received-track loan. */
    fun confirmRecording(claim: Claim, token: String, kind: RecordingKind): Boolean {
        if (!current(claim) || !claim.active || !claim.presented ||
            !ownsRecording(claim, token) || claim.recordingKind != kind ||
            (claim.role == Role.LISTENER && !visible())) return false
        claim.confirmRecording()
        return true
    }

    fun currentReceivedRecording(claim: Claim, token: String, kind: RecordingKind): Boolean =
        current(claim) && claim.role == Role.LISTENER && claim.active && claim.presented &&
            ownsRecording(claim, token) && claim.recordingKind == kind && claim.recordingConfirmed

    fun mayBorrowReceivedRecording(claim: Claim, token: String, kind: RecordingKind): Boolean =
        currentReceivedRecording(claim, token, kind) && visible()

    /** Real output/notification release is confirmed by the caller first.
     * Revocation may have retired the surrounding claim; cleanup still works. */
    fun recordingReleased(claim: Claim, token: String): Boolean {
        if (!ownsRecording(claim, token)) return false
        claim.markRecording(null, null)
        return true
    }

    /** Retire immediately but retain the indicator/engine claim until the
     * actual media owner confirms native release. Reconnection cannot revive. */
    fun requestStop(token: String): Claim? {
        val claim = owner ?: return null
        if (claim.token != token) return null
        claim.retired = true
        return claim
    }

    fun stopForPolicy(): Claim? = owner?.also { it.retired = true }

    fun released(claim: Claim): Boolean {
        if (owner !== claim) return false
        claim.retired = true
        claim.released = true
        claim.active = false
        claim.acquiring = false
        claim.presented = false
        owner = null
        return true
    }
}

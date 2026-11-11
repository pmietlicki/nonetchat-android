package fr.pmietlicki.nonetchat

/** Fixed local capability grammar, separate from Android and testable on the JVM. */
internal object NotificationActionPolicy {
    const val MAXIMUM_RECORDS = 1000 // Existing private outbox global bound.
    const val LIFETIME_MS = 86_400_000L // Existing private outbox lifetime.
    const val MAXIMUM_INPUT_BYTES = 12000 // Existing private text admission bound.
    val tokenPattern = Regex("^[A-Za-z0-9_-]{24}$")
    private val ordinary = setOf("reply", "read")
    private val sos = ordinary + setOf("coming", "where")
    private val journey = setOf("confirm", "extend")

    fun permits(scope: String, emergency: Boolean, kind: String): Boolean = when (scope) {
        "contact", "group" -> kind in if (emergency) sos else ordinary
        "journey" -> !emergency && kind in journey
        else -> false // Public alerts have no reply capability.
    }
    fun inputValid(kind: String, input: String, extensionChoices: Set<String>): Boolean =
        input.toByteArray(Charsets.UTF_8).size <= MAXIMUM_INPUT_BYTES && when (kind) {
            "reply" -> input.isNotBlank()
            "extend" -> input in extensionChoices
            "read", "coming", "where", "confirm" -> input.isEmpty()
            else -> false
        }
    fun current(issued: Long, now: Long): Boolean =
        issued >= 0 && now >= issued && now - issued < LIFETIME_MS

    /** Backdate once from the continuous clock. Across a reboot retain the
     * conservative offer time, never turn an old tap into fresh activity. */
    fun gestureTime(issued: Long, protocolNow: Long, elapsed: Long,
                    acceptedElapsed: Long?, acceptedBoot: Int?, boot: Int): Long? {
        if (protocolNow < issued) return null
        val age = if (acceptedBoot != null && acceptedBoot >= 0 && acceptedBoot == boot &&
            acceptedElapsed != null && elapsed >= acceptedElapsed) elapsed - acceptedElapsed else null
        return if (age == null) issued else maxOf(issued, protocolNow - age)
    }

    enum class Wake { RETAINED_UI, SERVICE, OPEN_APP }
    fun wake(eligible: Boolean, uiOwned: Boolean, canWake: Boolean): Wake = when {
        !eligible -> Wake.OPEN_APP
        uiOwned -> Wake.RETAINED_UI
        canWake -> Wake.SERVICE
        else -> Wake.OPEN_APP
    }
}

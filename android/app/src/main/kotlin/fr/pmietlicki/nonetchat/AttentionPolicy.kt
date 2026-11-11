package fr.pmietlicki.nonetchat

/** Foreground cues never bypass a system or per-channel choice to remain quiet. */
internal object AttentionPolicy {
    fun allowed(focused: Boolean, eligible: Boolean, unlocked: Boolean, permission: Boolean,
                notifications: Boolean, audibleMode: Boolean, noDnd: Boolean,
                channelAudible: Boolean, channelVibrates: Boolean) =
        focused && eligible && unlocked && permission && notifications && audibleMode && noDnd &&
            channelAudible && channelVibrates

    fun pattern(kind: String, channel: String): LongArray? = when {
        kind == "sos" && channel == "sos_received_channel_id" -> longArrayOf(0, 350, 250, 350)
        kind == "alert" && channel == "area_alert_channel_id" -> longArrayOf(0, 100, 150, 100)
        kind == "message" && channel in setOf("chat_received_channel_id", "group_received_channel_id") -> longArrayOf(0, 30)
        else -> null
    }
}

package fr.pmietlicki.nonetchat

/** Exact engine/account/contact/search binding, never a permission. Native
 * callers must additionally check the live original indication or foreground
 * source, local option, OS permission, eligibility and monotonic lease. */
internal class FindingUwbScope private constructor(private val original: Map<String, Any>) {
    val controller get() = original["role"] == "seeker"
    val token get() = original["token"] as String
    val optionRevision get() = original["optionRevision"] as Long
    val fields get() = original.toMap()
    fun matches(other: FindingUwbScope) = original == other.original
    fun matchesTargetIndication(indication: Map<String, Any>): Boolean =
        !controller && indication["purpose"] == null &&
            indication["token"] == original["parentToken"] &&
            listOf("host", "account", "key", "id", "grant", "revision")
                .all { indication[it] == original[it] }

    companion object {
        private val nonce = Regex("^[A-Za-z0-9_-]{24}$")
        private val fingerprint = Regex("^[0-9a-f]{64}$")
        fun parse(arguments: Map<*, *>): FindingUwbScope {
            require(!arguments.containsKey("purpose"))
            val fields = mutableMapOf<String, Any>()
            for (name in listOf("host", "account", "token", "key", "id", "grant")) {
                val text = arguments[name] as? String ?: error("Missing UWB binding")
                require((if (name == "account" || name == "key") fingerprint else nonce).matches(text))
                fields[name] = text
            }
            val raw = arguments["revision"]
            require(raw is Int || raw is Long)
            val revision = (raw as Number).toLong()
            require(revision in 0..0xffffffffL)
            fields["revision"] = revision
            val rawOption = arguments["optionRevision"]
            require(rawOption is Int || rawOption is Long)
            val optionRevision = (rawOption as Number).toLong()
            require(optionRevision >= 0)
            fields["optionRevision"] = optionRevision
            val role = arguments["role"]
            require(role == "seeker" || role == "target")
            fields["role"] = role as String
            if (role == "target") {
                val parent = arguments["parentToken"] as? String ?: error("Missing UWB parent")
                require(nonce.matches(parent))
                fields["parentToken"] = parent
            } else require(!arguments.containsKey("parentToken"))
            return FindingUwbScope(fields.toMap())
        }
    }
}

package fr.pmietlicki.nonetchat

/** Local purposes never borrow a remote contact's permission or search scope.
 * The caller separately validates the original engine/account host binding. */
internal object FindingLocalScope {
    private val nonce = Regex("^[A-Za-z0-9_-]{24}$")
    fun fields(raw: Map<*, *>, purpose: String): Map<String, Any> {
        require(purpose == "localPoint" || purpose == "pointNavigation" || purpose == "lost")
        require(raw["purpose"] == purpose)
        require(listOf("key", "grant", "revision").none { raw.containsKey(it) })
        val token = raw["token"] as? String ?: error("Missing local token")
        val id = raw["id"] as? String ?: error("Missing local ID")
        require(nonce.matches(token) && nonce.matches(id))
        return mapOf("purpose" to purpose, "id" to id, "token" to token)
    }
}

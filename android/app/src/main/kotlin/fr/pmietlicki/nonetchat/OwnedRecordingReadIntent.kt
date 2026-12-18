package fr.pmietlicki.nonetchat

/** Local closed-file intent shared by inspection and manual preview. */
internal data class OwnedRecordingReadKey(val nonce: String, val file: String, val kind: String) {
    val video: Boolean get() = kind == "audioVideo"
    fun fields(): Map<String, Any> = mapOf("version" to 3, "requestToken" to nonce,
        "fileId" to file, "recordingKind" to kind)
    companion object {
        fun parse(values: Map<*, *>): OwnedRecordingReadKey {
            require(OwnedRecordingReadIntent.integer(values, "version") == 3L)
            val kind = OwnedRecordingReadIntent.text(values, "recordingKind", 10)
            require(kind == "audio" || kind == "audioVideo")
            return OwnedRecordingReadKey(token(values, "requestToken"), token(values, "fileId"), kind)
        }
        private fun token(values: Map<*, *>, name: String): String =
            OwnedRecordingReadIntent.text(values, name, 24).also {
                require(Regex("^[A-Za-z0-9_-]{24}$").matches(it))
            }
    }
}

internal data class OwnedRecordingReadIntent(
    val path: String, val account: String, val binding: String, val budget: Long,
    val descriptor: Int, val bytes: Long, val sha256: String, val voiceMemo: Boolean,
) {
    fun hash(): ByteArray = ByteArray(32) { sha256.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    companion object {
        fun integer(values: Map<*, *>, name: String): Long {
            val value = values[name]
            require(value is Int || value is Long)
            return (value as Number).toLong()
        }
        fun text(values: Map<*, *>, name: String, maximum: Int): String {
            val value = values[name]
            require(value is String && value.isNotEmpty() && value.length <= maximum && !value.contains('\u0000'))
            return value
        }
        private fun digest(values: Map<*, *>, name: String): String = text(values, name, 64).also {
            require(Regex("^[0-9a-f]{64}$").matches(it))
        }
        fun parse(values: Map<*, *>): OwnedRecordingReadIntent {
            val path = text(values, "path", Int.MAX_VALUE)
            require(path.startsWith("/")) // The C owner enforces the actual Context-derived root.
            val budget = integer(values, "fileBudget")
            val bytes = integer(values, "bytes")
            val descriptor = integer(values, "fileLock")
            require(budget in 1..2000000000L && bytes in 1..budget && descriptor in 0..Int.MAX_VALUE.toLong())
            val voiceMemo = values.containsKey("filePurpose")
            require(!voiceMemo || values["filePurpose"] == "voiceMemo")
            return OwnedRecordingReadIntent(path, digest(values, "fileAccount"), digest(values, "fileBinding"),
                budget, descriptor.toInt(), bytes, digest(values, "sha256"), voiceMemo)
        }
    }
}

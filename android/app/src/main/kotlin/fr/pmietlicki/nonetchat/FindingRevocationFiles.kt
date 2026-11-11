package fr.pmietlicki.nonetchat

/** One already-owned, account-specific private directory. No received path.
 * All operations run on the store's serialized IO context. Native adapters
 * reject links/nonregular/nonempty entries and retain unknown IO ownership.
 */
internal interface FindingRevocationFilePort {
    fun names(): List<String>
    fun emptyRegular(name: String): Boolean
    fun createEmptyExclusive(name: String)
    fun remove(name: String)
    /** Positively sync/close every extant empty record and its directory. */
    fun sync()
}

/** Android creates its own no_backup parent as 0771 (ContextImpl).
 * The journal's children remain 0700; never chmod the shared OS parent.
 */
internal object FindingRevocationDirectoryMode {
    fun accepts(mode: Int, uid: Int, gid: Int, ownerUid: Int, ownerGid: Int,
        androidParent: Boolean): Boolean = uid == ownerUid &&
        mode and 0x1c0 == 0x1c0 && // Owner rwx, needed for the actual IO.
        (if (androidParent) gid == ownerGid && mode and 0x6 == 0 // No other read/write.
         else mode and 0x3f == 0) // No group/other access to original-grant names.
}

/** Complete original-grant metadata fits in the immutable private basename.
 * A torn payload cannot hide a negative intent; there is no file payload.
 * This codec is local storage only, never a discovery or protocol identifier.
 */
internal object FindingRevocationFilename {
    private val FORMAT = Regex("^r1\\.[0-9a-f]{64}\\.[A-Za-z0-9_-]{24}\\.[0-9a-f]{8}$")
    fun encode(value: FindingRevocation): String =
        "r1.${value.key}.${value.grant}.${value.revision.toString(16).padStart(8, '0')}"
    fun decode(account: String, name: String): FindingRevocation {
        require(FORMAT.matches(name))
        val fields = name.split('.')
        return FindingRevocation(account, fields[1], fields[2], fields[3].toLong(16))
    }
}

/** A write may partially reach disk. The journal keeps its memory barriers
 * and reconciles the directory before a retry; this class never guesses that
 * a failed create/delete did nothing. Delete only an explicit SQL-backed ACK.
 */
internal class FindingRevocationFiles(
    private val account: String,
    private val port: FindingRevocationFilePort,
    private val maximum: Int = 1000,
    private val maximumPerContact: Int = 100,
) {
    init {
        require(Regex("^[0-9a-f]{64}$").matches(account) &&
            maximum > 0 && maximumPerContact in 1..maximum)
    }
    private fun validate(records: Collection<FindingRevocation>) {
        require(records.size <= maximum && records.all { it.account == account })
        require(records.groupingBy { it.key }.eachCount().values.all { it <= maximumPerContact })
    }
    fun read(): List<FindingRevocation> {
        val names = port.names()
        require(names.size <= maximum && names.size == names.toSet().size)
        val records = names.map { name ->
            val record = FindingRevocationFilename.decode(account, name)
            check(port.emptyRegular(name))
            record
        }
        validate(records)
        port.sync() // An uncertain earlier create is not durable merely because it is readable.
        return records
    }
    fun write(write: FindingRevocationJournal.Write) {
        val requested = write.records.toSet()
        validate(requested)
        val existing = read().toSet()
        val removals = existing - requested
        check(removals.all { it in write.acknowledged })
        // These exact old grants already have a durable SQL withdrawal. Free
        // them before additions, so even intermediate directory counts stay bounded.
        for (record in removals) port.remove(FindingRevocationFilename.encode(record))
        port.sync()
        for (record in requested - existing) {
            port.createEmptyExclusive(FindingRevocationFilename.encode(record))
        }
        port.sync()
    }
}

package fr.pmietlicki.nonetchat

/** One protocol owner per process, independent of activity and worker lifetimes. */
internal class RuntimeOwnership {
    var ui = false
        private set
    var service = false
        private set
    var workers = 0
        private set
    private var mediaOwner: Any? = null
    private var findingOwner: Any? = null
    val media get() = mediaOwner != null
    val finding get() = findingOwner != null
    val shouldSleep get() = !ui && !service && workers == 0 && !media && !finding
    fun uiAttached() { ui = true }
    fun uiDetached() { ui = false }
    fun serviceStarted() { service = true }
    fun serviceStopped() { service = false }
    fun workerStarted() { workers++ }
    fun workerStopped() { check(workers > 0); workers-- }
    /** Capture/listening shares this engine, never a second isolate. A stale
     * service completion cannot release its replacement's retention. */
    fun mediaStarted(owner: Any): Boolean {
        if (mediaOwner != null && mediaOwner !== owner) return false
        mediaOwner = owner
        return true
    }
    fun mediaStopped(owner: Any): Boolean {
        if (mediaOwner !== owner) return false
        mediaOwner = null
        return true
    }
    fun findingStarted(owner: Any): Boolean {
        if (findingOwner != null && findingOwner !== owner) return false
        findingOwner = owner
        return true
    }
    fun findingStopped(owner: Any): Boolean {
        if (findingOwner !== owner) return false
        findingOwner = null
        return true
    }
}

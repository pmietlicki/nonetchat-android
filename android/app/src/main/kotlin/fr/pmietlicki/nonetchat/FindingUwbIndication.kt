package fr.pmietlicki.nonetchat

/** The original target search notice, never contact permission. prepare runs
 * inside the already reserved participant and must own its readback before IO.
 * retire fences that same readback; close restores/removes it only after the
 * participant's physical SDK drain. A source never calls this target purpose. */
internal interface FindingUwbIndication {
    fun current(binding: FindingUwbScope): Boolean
    suspend fun prepare(binding: FindingUwbScope, body: String, current: () -> Boolean)
    fun preciselyIndicated(binding: FindingUwbScope): Boolean
    fun retire(binding: FindingUwbScope)
    suspend fun close(binding: FindingUwbScope)
}

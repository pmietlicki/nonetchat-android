package fr.pmietlicki.nonetchat

import kotlin.math.ceil
import kotlin.math.roundToInt

/** Own seeker fix only, never a received person's position. */
internal data class FindingSeekerFix(val latitude: Double, val longitude: Double,
    val accuracy: Double?, val altitude: Double?, val elapsedNanos: Long) {
    val valid get() = latitude.isFinite() && longitude.isFinite() &&
        latitude in -90.0..90.0 && longitude in -180.0..180.0 && elapsedNanos >= 0
    fun wire(ageSeconds: Long): Map<String, Any> {
        check(valid && ageSeconds in 0..0xffffffffL)
        return buildMap {
            put("latitudeE7", (latitude * 10_000_000).roundToInt())
            put("longitudeE7", (longitude * 10_000_000).roundToInt())
            put("fixAgeSeconds", ageSeconds)
            accuracy?.takeIf { it.isFinite() && it >= 0 }?.let {
                put("accuracyMeters", ceil(it).coerceAtMost(0xffffffffL.toDouble()).toLong())
            }
        }
    }
}

internal interface FindingNavigationSensorPort {
    fun startLocation(changed: (FindingSeekerFix) -> Unit)
    fun startHeading(changed: (Double?) -> Unit)
    fun stopLocation()
    fun stopHeading()
}

/** SensorManager AXIS_X/Y/MINUS_X/MINUS_Y, remapped for Surface rotations0–3.
 * Keep the screen's top as heading in portrait and landscape, never lock it. */
internal object FindingScreenAxes {
    fun forRotation(rotation: Int?): Pair<Int, Int>? = when (rotation) {
        0 -> 1 to 2
        1 -> 2 to 129
        2 -> 129 to 130
        3 -> 130 to 1
        else -> null
    }
}

/** Original listeners are reserved before SDK entry and retained on uncertain
 * removal. No autonomous retry, timer, cached last location or history. */
internal class FindingNavigationCapture(private val sensors: FindingNavigationSensorPort,
    private val current: () -> Boolean, private val nowNanos: () -> Long,
    private val declination: (FindingSeekerFix) -> Double?,
    private val changed: () -> Unit) {
    private var retired = false
    private var locationOwned = false
    private var headingOwned = false
    private var fix: FindingSeekerFix? = null
    private var magnetic: Double? = null
    var closed = false
        private set
    private fun live(): Boolean {
        if (!retired && !current()) retire()
        return !retired && !closed
    }
    fun start(includeHeading: Boolean = true) {
        check(live() && !locationOwned && !headingOwned)
        locationOwned = true
        sensors.startLocation { next ->
            if (live() && next.valid && next.elapsedNanos <= nowNanos()) {
                fix = next; changed()
            }
        }
        check(live())
        if (!includeHeading) return
        headingOwned = true
        sensors.startHeading { heading ->
            if (live()) {
                magnetic = heading?.takeIf { it.isFinite() }?.let { normalize(it) }
                changed()
            }
        }
        check(live())
    }

    fun snapshot(): Map<String, Any> {
        if (!live()) return emptyMap()
        val position = fix ?: return emptyMap()
        val now = nowNanos()
        if (now < position.elapsedNanos) { retire(); return emptyMap() }
        val ageNanos = now - position.elapsedNanos
        val ageSeconds = ageNanos / 1_000_000_000 + if (ageNanos % 1_000_000_000 == 0L) 0 else 1
        if (ageSeconds > 0xffffffffL) return emptyMap()
        return buildMap {
            put("fix", position.wire(ageSeconds))
            val north = magnetic?.let { heading ->
                declination(position)?.takeIf { it.isFinite() }?.let { normalize(heading + it) }
            }
            if (north != null) put("trueHeading", north)
        }
    }

    fun retire() { retired = true; fix = null; magnetic = null }
    fun close() {
        retire()
        if (closed) return
        var failure: Exception? = null
        if (locationOwned) {
            try { sensors.stopLocation(); locationOwned = false }
            catch (error: Exception) { failure = error }
        }
        if (headingOwned) {
            try { sensors.stopHeading(); headingOwned = false }
            catch (error: Exception) { if (failure == null) failure = error }
        }
        failure?.let { throw it }
        closed = true
    }

    companion object {
        private fun normalize(degrees: Double) = ((degrees % 360) + 360) % 360
    }
}

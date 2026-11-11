package fr.pmietlicki.nonetchat

import java.io.Closeable
import java.io.File

internal data class MonitorAudioTrack(
    val mime: String?, val durationUs: Long?, val sampleRate: Int?, val channels: Int?,
)

/** Closeable explicitly, including Android versions before API 29. */
internal interface MonitorAudioReader : Closeable {
    val trackCount: Int
    fun track(index: Int): MonitorAudioTrack
    fun select(index: Int)
    fun sampleTimeUs(): Long?
    fun advance(): Boolean
    fun seekPreviousSync(positionUs: Long)
}

internal data class MonitorAudioInspection(
    val bytes: Long, val durationUs: Long, val sampleRate: Int, val channels: Int,
    val firstSampleUs: Long, val secondSampleUs: Long, val endSampleUs: Long,
)

/** Demuxed metadata and observed sample progression, not a decoding guarantee.
 * Sources: Android MediaExtractor sampleTime/advance/seekTo, MediaFormat.KEY_DURATION.
 * No input/output buffer, microphone, playback, network, sender clock or timer.
 */
internal object MonitorRecordingInspection {
    fun ownedFile(files: File, id: String, path: String): File {
        require(Regex("^[A-Za-z0-9_-]{24}$").matches(id))
        val root = files.canonicalFile
        val file = File(path).absoluteFile
        require(file.normalize() == file)
        val relative = file.relativeToOrNull(root) ?: error("Foreign recording root")
        val parts = relative.invariantSeparatorsPath.split('/')
        require(parts.size == 4 && parts[0] == "NoNetChatRecordings" &&
            Regex("^[0-9a-f]{64}$").matches(parts[1]) && parts[2] == id &&
            parts[3] == "audio.m4a")
        require(file.canonicalFile == file && file.isFile && file.length() > 0)
        return file
    }

    fun inspect(bytes: Long, reader: MonitorAudioReader): MonitorAudioInspection = reader.use {
        require(bytes > 0 && it.trackCount == 1)
        val track = it.track(0)
        require(track.mime == "audio/mp4a-latm")
        val duration = track.durationUs ?: error("Missing duration")
        val rate = track.sampleRate ?: error("Missing sample rate")
        val channels = track.channels ?: error("Missing channel count")
        require(duration > 0 && rate > 0 && channels > 0)
        it.select(0)
        val first = it.sampleTimeUs() ?: error("Missing first sample")
        require(it.advance())
        val second = it.sampleTimeUs() ?: error("Missing second sample")
        require(second > first)
        // AAC priming may have negative PTS. Seek within the declared content
        // timeline without interpreting any timestamp as a wall-clock date.
        val end = maxOf(second, Math.addExact(first, duration))
        it.seekPreviousSync(end)
        val last = it.sampleTimeUs() ?: error("Missing end sample")
        require(last >= second)
        MonitorAudioInspection(bytes, duration, rate, channels, first, second, last)
    }
}

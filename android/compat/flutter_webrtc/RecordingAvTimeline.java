package com.cloudwebrtc.webrtc.record;

/** One local continuous reception epoch; no sender timestamp or worker clock. */
public final class RecordingAvTimeline {
    // MonitorMediaWriter::max_duration_ns, linux/native/monitor_media_writer.h.
    public static final long MAX_DURATION_NS = 18L * 60 * 60 * 1000000000L;
    private static final long MAX_DURATION_US = MAX_DURATION_NS / 1000;
    private final long epochNs;
    private long firstAudioUs = -1, audioFrames, lastAudioNs = -1, lastVideoUs = -1;
    private int rate, channels;
    private boolean failed, durationLimited;
    private final boolean normalDurationLimit;
    private final IllegalStateException durationLimit = new IllegalStateException("Received recording duration limit");
    private long videoFrames;

    /** Original admitted input counts; capacity checks do not prove decoding. */
    public static final class InputSummary {
        public final long audioFrames, videoFrames;
        public final int sampleRate, channels;
        private InputSummary(long audioFrames, long videoFrames, int sampleRate, int channels) {
            this.audioFrames = audioFrames; this.videoFrames = videoFrames;
            this.sampleRate = sampleRate; this.channels = channels;
        }
    }

    public RecordingAvTimeline(long epochNs) { this(epochNs, false); }

    public RecordingAvTimeline(long epochNs, boolean normalDurationLimit) {
        this.normalDurationLimit = normalDurationLimit;
        if (epochNs < 0) throw new IllegalArgumentException("Invalid recording epoch");
        this.epochNs = epochNs;
    }

    private IllegalStateException invalid() {
        failed = true;
        return new IllegalStateException("Invalid received recording timeline");
    }

    private IllegalStateException limit() {
        if (!normalDurationLimit) return invalid();
        durationLimited = true;
        return durationLimit;
    }

    public synchronized boolean isDurationLimitFailure(Throwable error) {
        return durationLimited && error == durationLimit;
    }

    public synchronized long elapsedNs(long nowNs) {
        if (failed || nowNs < epochNs) throw invalid();
        if (durationLimited || nowNs - epochNs > MAX_DURATION_NS) throw limit();
        return nowNs - epochNs;
    }

    public synchronized InputSummary inputSummary() {
        if (failed) throw invalid();
        return new InputSummary(audioFrames, videoFrames, rate, channels);
    }

    public synchronized long videoTimeUs(long nowNs) {
        long stamp = elapsedNs(nowNs) / 1000;
        if (stamp <= lastVideoUs) throw invalid();
        lastVideoUs = stamp;
        videoFrames = Math.addExact(videoFrames, 1);
        return stamp;
    }

    public synchronized long audioTimeUs(long nowNs, int format, int sampleRate,
                                         int channelCount, int bytes) {
        long observedUs = elapsedNs(nowNs) / 1000;
        // android.media.AudioFormat.ENCODING_PCM_16BIT = 2.
        if (format != 2 || sampleRate <= 0 || (channelCount != 1 && channelCount != 2) ||
                bytes <= 0 || bytes > RecordingCaptureBudget.MAX_BYTES ||
                bytes % (channelCount * 2) != 0 || nowNs < lastAudioNs ||
                (rate != 0 && (rate != sampleRate || channels != channelCount))) throw invalid();
        long first = firstAudioUs < 0 ? observedUs : firstAudioUs;
        long additional = bytes / (channelCount * 2);
        if (audioFrames > Long.MAX_VALUE - additional) throw invalid();
        long end = first + samplesUs(audioFrames + additional, sampleRate);
        if (end > MAX_DURATION_US) throw limit();
        long stamp = first + samplesUs(audioFrames, sampleRate);
        firstAudioUs = first;
        rate = sampleRate;
        channels = channelCount;
        audioFrames += additional;
        lastAudioNs = nowNs;
        return stamp;
    }

    public synchronized long audioEndTimeUs() {
        if (failed || firstAudioUs < 0) throw invalid();
        return firstAudioUs + samplesUs(audioFrames, rate);
    }

    private long samplesUs(long frames, int sampleRate) {
        long wholeSeconds = frames / sampleRate;
        if (wholeSeconds > MAX_DURATION_US / 1000000) throw limit();
        // The remainder is less than a positive int, so this product fits long.
        return wholeSeconds * 1000000 + (frames % sampleRate) * 1000000 / sampleRate;
    }
}

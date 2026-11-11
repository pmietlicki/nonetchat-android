package com.cloudwebrtc.webrtc.record;

/** Resident callback work stays charged through its exact positive retirement. */
public final class RecordingCaptureBudget {
    // Existing GStreamer defaults copied by native/local_pcm_queue.h and
    // native/local_video_queue.h. They are payload bounds, not total GPU memory.
    public static final int MAX_BLOCKS = 200;
    public static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final long MAX_VIDEO_SPAN_NS = 1000000000L;
    private final boolean audio;
    private final boolean encoded;
    private final Lease[] slots = new Lease[MAX_BLOCKS];
    private boolean accepting = true;
    private int count, bytes, rate, channels;
    private long frames, lastVideoNs = -1;

    private RecordingCaptureBudget(boolean audio) { this(audio, false); }
    private RecordingCaptureBudget(boolean audio, boolean encoded) { this.audio = audio; this.encoded = encoded; }
    public static RecordingCaptureBudget audio() { return new RecordingCaptureBudget(true); }
    public static RecordingCaptureBudget video() { return new RecordingCaptureBudget(false); }
    public static RecordingCaptureBudget encoded() { return new RecordingCaptureBudget(false, true); }
    /** One shared count/byte lease survives handoff from encoder queues to muxer.
     * Existing queue/timeline owners separately enforce their presentation span.
     */
    public synchronized Lease encoded(int byteCount) {
        if (!encoded || !accepting || byteCount <= 0 || byteCount > MAX_BYTES) throw refuse();
        return reserve(byteCount, 0, 0);
    }

    public final class Lease implements AutoCloseable {
        private final int slot, byteCount;
        private final long frameCount, stampNs;
        private boolean closed;
        private Lease(int slot, int byteCount, long frameCount, long stampNs) {
            this.slot = slot;
            this.byteCount = byteCount;
            this.frameCount = frameCount;
            this.stampNs = stampNs;
        }
        @Override public void close() {
            synchronized (RecordingCaptureBudget.this) {
                if (closed) return;
                if (slots[slot] != this) throw new IllegalStateException("Foreign capture lease");
                slots[slot] = null;
                bytes -= byteCount;
                frames -= frameCount;
                count--;
                closed = true;
            }
        }
    }

    private IllegalStateException refuse() {
        accepting = false;
        return new IllegalStateException("Received capture queue unavailable or full");
    }

    public synchronized Lease audio(int byteCount, int sampleRate, int channelCount) {
        if (!audio || !accepting || sampleRate <= 0 ||
                (channelCount != 1 && channelCount != 2) || byteCount <= 0 ||
                byteCount > MAX_BYTES || byteCount % (channelCount * 2) != 0 ||
                (rate != 0 && (rate != sampleRate || channels != channelCount))) throw refuse();
        long added = byteCount / (channelCount * 2);
        if (added > sampleRate - frames) throw refuse();
        Lease result = reserve(byteCount, added, 0);
        rate = sampleRate;
        channels = channelCount;
        return result;
    }

    public synchronized Lease video(int width, int height, long stampNs) {
        if (audio || encoded || !accepting || stampNs < 0 || stampNs < lastVideoNs) throw refuse();
        int byteCount = i420Bytes(width, height);
        long oldest = stampNs;
        for (Lease lease : slots) if (lease != null) oldest = Math.min(oldest, lease.stampNs);
        if (stampNs - oldest >= MAX_VIDEO_SPAN_NS) throw refuse();
        Lease result = reserve(byteCount, 0, stampNs);
        lastVideoNs = stampNs;
        return result;
    }

    private Lease reserve(int addedBytes, long addedFrames, long stampNs) {
        if (count >= MAX_BLOCKS || addedBytes > MAX_BYTES - bytes) throw refuse();
        int index = 0;
        while (slots[index] != null) index++;
        // Fixed slots and allocation before accounting: a failed allocation
        // cannot strand a lease that no caller can retire.
        Lease result = new Lease(index, addedBytes, addedFrames, stampNs);
        slots[index] = result;
        count++;
        bytes += addedBytes;
        frames += addedFrames;
        return result;
    }

    private int i420Bytes(int width, int height) {
        if (width <= 0 || height <= 0 || width > MAX_BYTES || height > MAX_BYTES / width) throw refuse();
        int y = width * height;
        int cw = width / 2 + width % 2, ch = height / 2 + height % 2;
        if (ch > (MAX_BYTES - y) / 2 / cw) throw refuse();
        return y + 2 * cw * ch;
    }

    public synchronized void retire() { accepting = false; }
    public synchronized boolean drained() { return count == 0; }
    public synchronized int pendingBytes() { return bytes; }
    public synchronized int pendingBlocks() { return count; }
}

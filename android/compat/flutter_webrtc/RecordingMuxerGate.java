package com.cloudwebrtc.webrtc.record;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/** Serial format/start, bounded owned packets and independent per-track writes. */
final class RecordingMuxerGate<F> {
    enum Track { VIDEO, AUDIO }
    interface Sink<F> {
        int addTrack(F format) throws Exception;
        void start() throws Exception;
        void write(int track, ByteBuffer bytes, long timeUs, int flags) throws Exception;
        default void writeOwned(int track, ByteBuffer bytes, long timeUs, int flags,
                                RecordingCaptureBudget.Lease charge) throws Exception {
            write(track, bytes, timeUs, flags);
            if (charge != null) charge.close();
        }
    }
    // Same 200 blocks / 10 MiB / 1 s as native/local_{pcm,video}_queue.h.
    private static final long MAX_SPAN_US = 1000000L;
    private static final long MAX_TIME_US = RecordingAvTimeline.MAX_DURATION_NS / 1000;
    private final Sink<F> sink;
    private final boolean withAudio, withVideo;
    private final RecordingCaptureBudget encodedBudget;
    private final ArrayDeque<Packet> videoPackets = new ArrayDeque<>();
    private final ArrayDeque<Packet> audioPackets = new ArrayDeque<>();
    private int videoIndex = -1, audioIndex = -1, count, bytes, bootstrapPackets;
    private boolean videoWriting, audioWriting;
    private long videoWritten, audioWritten;
    private boolean accepting = true, started, failed, released;
    private static final class Packet {
        final Track track;
        final byte[] data;
        final long timeUs;
        final int flags;
        final boolean bootstrap;
        final RecordingCaptureBudget.Lease charge;
        Packet(Track track, byte[] data, long timeUs, int flags, boolean bootstrap, RecordingCaptureBudget.Lease charge) {
            this.track = track; this.data = data; this.timeUs = timeUs; this.flags = flags; this.bootstrap = bootstrap; this.charge = charge;
        }
    }
    RecordingMuxerGate(Sink<F> sink, boolean withAudio) { this(sink, withAudio, true, null); }
    RecordingMuxerGate(Sink<F> sink, boolean withAudio, boolean withVideo, RecordingCaptureBudget encodedBudget) {
        if (!withAudio && !withVideo) throw new IllegalArgumentException("No local media track");
        this.sink = java.util.Objects.requireNonNull(sink); this.withAudio = withAudio;
        this.withVideo = withVideo; this.encodedBudget = encodedBudget;
    }
    private IllegalStateException refuse() {
        failed = true; accepting = false;
        return new IllegalStateException("Muxer input or finalization unavailable");
    }
    private void admitted(Track track) {
        if (!accepting || released || failed || track == null || (!withAudio && track == Track.AUDIO) || (!withVideo && track == Track.VIDEO)) throw refuse();
    }
    synchronized boolean format(Track track, F format) throws Exception {
        admitted(track);
        if (format == null || (track == Track.VIDEO ? videoIndex : audioIndex) != -1) throw refuse();
        try {
            int index = sink.addTrack(format);
            if (index < 0 || index == (track == Track.VIDEO ? audioIndex : videoIndex)) throw refuse();
            if (track == Track.VIDEO) videoIndex = index; else audioIndex = index;
            if ((!withVideo || videoIndex >= 0) && (!withAudio || audioIndex >= 0)) {
                sink.start(); started = true; bootstrapPackets = count;
                return true; // Caller wakes both original track workers.
            }
            return false;
        } catch (Throwable error) {
            failed = true; accepting = false;
            if (error instanceof Error) throw (Error) error;
            throw (Exception) error;
        }
    }
    void sample(Track track, ByteBuffer source, int offset, int size,
                              long timeUs, int flags) throws Exception {
        synchronized (this) {
            admitted(track);
            if ((track == Track.VIDEO ? videoIndex : audioIndex) < 0 || source == null ||
                    offset < 0 || size <= 0 || size > RecordingCaptureBudget.MAX_BYTES ||
                    offset > source.capacity() - size || timeUs < 0 || timeUs > MAX_TIME_US ||
                    count == RecordingCaptureBudget.MAX_BLOCKS || size > RecordingCaptureBudget.MAX_BYTES - bytes) throw refuse();
            long minimum = timeUs, maximum = timeUs;
            for (Packet packet : videoPackets) {
                minimum = Math.min(minimum, packet.timeUs); maximum = Math.max(maximum, packet.timeUs);
            }
            for (Packet packet : audioPackets) {
                minimum = Math.min(minimum, packet.timeUs); maximum = Math.max(maximum, packet.timeUs);
            }
            // Initial codec synchronization is bounded by packet/byte ownership,
            // not by how long the other encoder takes to publish its format.
            // Keep that prefix admitted until its actual native writes drain.
            if (started && bootstrapPackets == 0 && maximum - minimum >= MAX_SPAN_US) throw refuse();
            RecordingCaptureBudget.Lease charge = null;
            boolean transferred = false;
            try {
                if (encodedBudget != null) charge = encodedBudget.encoded(size);
                // BufferInfo owns the produced range, including a reused buffer's
                // old position/limit. Never change the borrowed codec view itself.
                byte[] owned = new byte[size];
                ByteBuffer view = source.duplicate(); view.clear(); view.position(offset); view.limit(offset + size); view.get(owned);
                Packet packet = new Packet(track, owned, timeUs, flags, !started, charge);
                queue(track).addLast(packet);
                count++; bytes += size; transferred = true;
            } catch (Throwable error) {
                failed = true; accepting = false;
                if (error instanceof Error) throw (Error) error;
                throw (Exception) error;
            } finally { if (!transferred && charge != null) charge.close(); }
        }
        drain(track);
    }
    private ArrayDeque<Packet> queue(Track track) {
        return track == Track.VIDEO ? videoPackets : audioPackets;
    }
    void drain(Track track) throws Exception {
        synchronized (this) {
            admitted(track);
            if (!started || (track == Track.VIDEO ? videoWriting : audioWriting)) return;
            if (track == Track.VIDEO) videoWriting = true; else audioWriting = true;
        }
        boolean ownsWrite = true;
        try {
            while (true) {
                Packet packet;
                int index;
                synchronized (this) {
                    if (failed || queue(track).isEmpty()) {
                        if (track == Track.VIDEO) videoWriting = false; else audioWriting = false;
                        ownsWrite = false;
                        return;
                    }
                    packet = queue(track).getFirst();
                    index = track == Track.VIDEO ? videoIndex : audioIndex;
                }
                // AOSP MediaMuxer::writeSampleData deliberately releases its
                // shared lock before MediaAdapter::pushBuffer waits. One track
                // must never prevent the other track from feeding the writer.
                sink.writeOwned(index, ByteBuffer.wrap(packet.data), packet.timeUs, packet.flags, packet.charge);
                synchronized (this) {
                    queue(track).removeFirst();
                    if (packet.bootstrap) bootstrapPackets--;
                    if (track == Track.VIDEO) videoWritten++; else audioWritten++;
                    count--; bytes -= packet.data.length;
                }
            }
        } catch (Throwable error) {
            synchronized (this) { failed = true; accepting = false; }
            // The uncertain exact packet stays owned and cannot be replayed.
            if (error instanceof Error) throw (Error) error;
            throw (Exception) error;
        } finally {
            synchronized (this) {
                if (ownsWrite) {
                    if (track == Track.VIDEO) videoWriting = false; else audioWriting = false;
                }
            }
        }
    }
    synchronized void seal() {
        accepting = false;
        if (failed || !started || videoWriting || audioWriting || count != 0 || (withVideo && videoWritten == 0) || (withAudio && audioWritten == 0)) throw refuse();
    }
    // Only after the actual renderer positively releases the native muxer.
    synchronized void nativeReleased() {
        if (videoWriting || audioWriting) throw refuse();
        accepting = false; released = true;
        for (Packet packet : videoPackets) if (packet.charge != null) packet.charge.close();
        for (Packet packet : audioPackets) if (packet.charge != null) packet.charge.close();
        videoPackets.clear(); audioPackets.clear(); count = bytes = bootstrapPackets = 0;
    }
    synchronized boolean started() { return started; }
    synchronized boolean failed() { return failed; }
    synchronized int pendingPackets() { return count; }
    synchronized int pendingBytes() { return bytes; }
}

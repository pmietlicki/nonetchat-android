// NoNetChat: uninstalled received-AAC bridge; it grants no capture authority.
package com.cloudwebrtc.webrtc.record;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/** One synchronous worker owns the codec and every callback, including close.
 * Input and output views are borrowed only for the duration of the call. The
 * future recorder must retain its existing PCM/encoded charges when copying.
 * No application caller, SDK source or native build installer is wired yet. */
final class ReceivedAacEncoder implements AutoCloseable {
    interface Sink {
        void format(int rate, int channels, int frameSamples, int initialPadding,
                    ByteBuffer configuration) throws Exception;
        void packet(ByteBuffer bytes, long pts, long duration,
                    int skipStart, int skipEnd) throws Exception;
    }

    private final Thread worker = Thread.currentThread();
    private final Sink sink;
    private long original;
    private int channels;
    private boolean attempted, active, ended, retired;
    private IOException failure;

    // Construction indexes the Java owner before open can acquire native state.
    ReceivedAacEncoder(Sink sink) { this.sink = Objects.requireNonNull(sink); }

    private void thread() throws IOException {
        if (Thread.currentThread() != worker)
            throw new IOException("Original AAC worker required");
    }

    private IOException fail(Throwable cause) {
        if (failure == null)
            failure = new IOException("Original received AAC operation failed", cause);
        return failure;
    }

    private void enter() throws IOException {
        thread();
        if (active) throw fail(new IllegalStateException("Reentrant AAC operation"));
        if (failure != null) throw failure;
        if (retired) throw fail(new IllegalStateException("Original AAC owner retired"));
        active = true;
    }

    void open(int rate, int channelCount) throws IOException {
        enter();
        try {
            if (attempted) throw fail(new IllegalStateException("AAC open already attempted"));
            attempted = true;
            // Lazy and local: simply loading the Java type acquires no codec.
            System.loadLibrary("nonet_received_aac_jni");
            original = create(rate, channelCount);
            if (original == 0) throw fail(new IllegalStateException("AAC allocation refused"));
            channels = channelCount;
            // original is retained even if format publication throws/refuses.
            if (!publishFormat(original)) throw fail(null);
            if (failure != null) throw failure;
        } catch (Throwable error) {
            IOException first = fail(error);
            if (error instanceof Error) throw (Error) error;
            throw first;
        } finally { active = false; }
    }

    void push(ByteBuffer pcm, int frames, long presentationUs) throws IOException {
        enter();
        try {
            long bytes = (long) frames * channels * 2;
            if (original == 0 || ended || pcm == null || !pcm.isDirect() || frames <= 0
                    || presentationUs < 0 || bytes != pcm.remaining())
                throw fail(new IllegalArgumentException("Invalid original AAC input"));
            if (!push(original, pcm.slice(), frames, presentationUs)) throw fail(null);
            if (failure != null) throw failure;
        } catch (Throwable error) {
            IOException first = fail(error);
            if (error instanceof Error) throw (Error) error;
            throw first;
        } finally { active = false; }
    }

    void finish() throws IOException {
        enter();
        try {
            if (original == 0) throw fail(new IllegalStateException("AAC not open"));
            if (!ended && !finish(original)) throw fail(null);
            if (failure != null) throw failure;
            ended = true;
        } catch (Throwable error) {
            IOException first = fail(error);
            if (error instanceof Error) throw (Error) error;
            throw first;
        } finally { active = false; }
    }

    long inputFrames() throws IOException {
        thread();
        if (active) throw fail(new IllegalStateException("Reentrant AAC observation"));
        if (original == 0) throw new IOException("Original AAC codec unavailable");
        long count = inputFrames(original);
        if (count < 0) throw fail(new IllegalStateException("AAC input count overflow"));
        return count;
    }

    boolean released() throws IOException { thread(); return retired && original == 0; }

    @Override public void close() throws IOException {
        thread();
        if (active) throw fail(new IllegalStateException("Reentrant AAC close"));
        // Closing is permitted after any earlier error. A refused close retains
        // the exact pointer, and never allows reopening this Java owner.
        retired = true;
        if (original != 0) {
            if (!destroy(original)) throw fail(new IllegalStateException("AAC close refused"));
            original = 0;
        }
    }

    private boolean deliverFormat(int rate, int channelCount, int frameSamples,
                                  int initialPadding, ByteBuffer configuration) throws Exception {
        try {
            sink.format(rate, channelCount, frameSamples, initialPadding,
                        configuration.asReadOnlyBuffer());
        } catch (Throwable error) {
            fail(error);
            throw error;
        }
        return failure == null;
    }

    private boolean deliverPacket(ByteBuffer bytes, long pts, long duration,
                                  int skipStart, int skipEnd) throws Exception {
        try {
            sink.packet(bytes.asReadOnlyBuffer(), pts, duration, skipStart, skipEnd);
        } catch (Throwable error) {
            fail(error);
            throw error;
        }
        return failure == null;
    }

    private static native long create(int rate, int channels);
    private native boolean publishFormat(long original);
    private native boolean push(long original, ByteBuffer pcm, int frames, long presentationUs);
    private native boolean finish(long original);
    private static native long inputFrames(long original);
    private static native boolean destroy(long original);
}

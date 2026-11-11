package com.cloudwebrtc.webrtc.record;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exact callback objects, never text-ID reacquisition or capture. */
public final class OriginalReceivedSource<R, T, S> {
    public interface Retirement {
        void retire();
    }

    public interface Cleanup {
        void run() throws Exception;
    }

    public interface Completion {
        void ended(Throwable error);
    }

    public enum Disposal {
        NONE,
        WAITING,
        QUEUED,
        RUNNING,
        RELEASED,
        UNCERTAIN
    }

    public static final class Entry<R, T, S> {
        public final R receiver;
        public final T track;
        public final S stream;
        public final String receiverId, trackId, streamId;
        public final boolean video;

        public Entry(
                R receiver,
                T track,
                S stream,
                String receiverId,
                String trackId,
                String streamId,
                boolean video) {
            if (receiver == null
                    || track == null
                    || stream == null
                    || !id(receiverId)
                    || !id(trackId)
                    || !id(streamId))
                throw new IllegalArgumentException("Original received source missing");
            this.receiver = receiver;
            this.track = track;
            this.stream = stream;
            this.receiverId = receiverId;
            this.trackId = trackId;
            this.streamId = streamId;
            this.video = video;
        }

        private boolean matches(String receiver, String track, String stream) {
            return receiverId.equals(receiver) && trackId.equals(track) && streamId.equals(stream);
        }
    }

    public final class Lease {
        public final Entry<R, T, S> audio, video;
        private final Retirement retirement;
        private boolean released;

        private Lease(Entry<R, T, S> audio, Entry<R, T, S> video, Retirement retirement) {
            this.audio = audio;
            this.video = video;
            this.retirement = retirement;
        }

        public boolean current() {
            synchronized (OriginalReceivedSource.this) {
                return !retired && !released;
            }
        }

        /** Only the recorder owner calls this after all original participants drain. */
        public void release() {
            synchronized (OriginalReceivedSource.this) {
                if (released) return;
                released = true;
                leases.remove(this);
            }
            dispatchCleanup();
        }
    }

    public final class Callback implements AutoCloseable {
        private boolean closed;

        private Callback() {}

        @Override
        public void close() {
            synchronized (OriginalReceivedSource.this) {
                if (closed) return;
                closed = true;
                callbacks--;
            }
            dispatchCleanup();
        }
    }

    private final Object engine, observer, peer;
    private final Map<Lease, Boolean> leases = new IdentityHashMap<>();
    private Entry<R, T, S> audio, video;
    private boolean retired;
    private int callbacks;
    private Throwable retirementFailure, cleanupFailure;
    private Cleanup cleanup;
    private Completion completion;
    private Executor executor;
    private Disposal disposal = Disposal.NONE;

    public OriginalReceivedSource(Object engine, Object observer, Object peer) {
        if (engine == null || observer == null || peer == null)
            throw new IllegalArgumentException("Missing original SDK owner");
        this.engine = engine;
        this.observer = observer;
        this.peer = peer;
    }

    private static boolean id(String value) {
        if (value == null || value.isEmpty() || value.length() > 256) return false;
        for (int n = 0; n < value.length(); n++) {
            char c = value.charAt(n);
            if (c <= 32 || c == 127) return false;
        }
        return true;
    }

    /**
     * Called once for each kind, before the SDK posts its actual OnTrack event. A second
     * publication retires this purpose even if every textual ID repeats.
     */
    public boolean publish(Object engine, Object observer, Object peer, Entry<R, T, S> entry) {
        boolean accepted;
        synchronized (this) {
            if (this.engine != engine || this.observer != observer || this.peer != peer)
                return false;
            accepted = !retired && entry != null;
            if (accepted) {
                Entry<R, T, S> previous = entry.video ? video : audio;
                Entry<R, T, S> other = entry.video ? audio : video;
                accepted =
                        previous == null
                                && (other == null
                                        || (other.stream == entry.stream
                                                && other.streamId.equals(entry.streamId)));
                if (accepted) {
                    if (entry.video) video = entry;
                    else audio = entry;
                }
            }
        }
        if (!accepted) retire();
        return accepted;
    }

    /**
     * The pinned media observer brackets its whole SDK callback with this. A callback already
     * admitted must unwind before original native disposal.
     */
    public synchronized Callback callback() {
        if (disposal == Disposal.RUNNING
                || disposal == Disposal.RELEASED
                || disposal == Disposal.UNCERTAIN) return null;
        Callback admitted = new Callback();
        callbacks++;
        return admitted;
    }

    public synchronized Lease borrow(
            Object engine,
            Object observer,
            Object peer,
            String audioReceiver,
            String audioTrack,
            String stream,
            String videoReceiver,
            String videoTrack,
            Retirement retirement) {
        boolean withVideo = videoReceiver != null || videoTrack != null;
        if (retired
                || this.engine != engine
                || this.observer != observer
                || this.peer != peer
                || retirement == null
                || audio == null
                || !audio.matches(audioReceiver, audioTrack, stream)
                || (withVideo
                        && (video == null
                                || !video.matches(videoReceiver, videoTrack, stream)
                                || audio.stream != video.stream)))
            throw new IllegalStateException("Original receiver unavailable");
        Lease lease = new Lease(audio, withVideo ? video : null, retirement);
        leases.put(lease, Boolean.TRUE);
        return lease;
    }

    /** Closes admission before any external callback; callbacks schedule drain. */
    public void retire() {
        List<Lease> snapshot;
        synchronized (this) {
            if (retired) return;
            retired = true;
            snapshot = new ArrayList<>(leases.keySet());
        }
        for (Lease lease : snapshot) {
            try {
                lease.retirement.retire();
            } catch (Throwable error) {
                synchronized (this) {
                    if (retirementFailure == null) retirementFailure = error;
                }
            }
        }
        dispatchCleanup();
    }

    /**
     * The SDK removes its Flutter channel handlers before registering this work. Native destruction
     * is submitted once, including when already drained.
     */
    public void disposeAfterDrain(Executor worker, Cleanup originalCleanup) {
        disposeAfterDrain(worker, originalCleanup, error -> {});
    }

    public void disposeAfterDrain(Executor worker, Cleanup originalCleanup, Completion completed) {
        if (worker == null || originalCleanup == null || completed == null)
            throw new IllegalArgumentException("Missing cleanup owner");
        synchronized (this) {
            if (disposal != Disposal.NONE) {
                if (executor != worker || cleanup != originalCleanup)
                    throw new IllegalStateException("Foreign cleanup");
                return;
            }
            executor = worker;
            cleanup = originalCleanup;
            completion = completed;
            disposal = Disposal.WAITING;
        }
        retire();
        dispatchCleanup();
    }

    private void dispatchCleanup() {
        Thread submitting = Thread.currentThread();
        AtomicBoolean returned = new AtomicBoolean();
        Executor selected;
        synchronized (this) {
            if (disposal != Disposal.WAITING || !retired || !leases.isEmpty() || callbacks != 0)
                return;
            disposal = Disposal.QUEUED;
            selected = executor;
        }
        try {
            selected.execute(
                    () -> {
                        if (Thread.currentThread() == submitting && !returned.get()) {
                            synchronized (this) {
                                cleanupFailure =
                                        new IllegalStateException("Inline SDK destruction refused");
                                disposal = Disposal.UNCERTAIN;
                            }
                            notifyCompletion();
                            return;
                        }
                        synchronized (this) {
                            if (disposal != Disposal.QUEUED) return;
                            if (callbacks != 0) {
                                disposal = Disposal.WAITING;
                                return;
                            }
                            disposal = Disposal.RUNNING;
                        }
                        try {
                            cleanup.run();
                            synchronized (this) {
                                disposal = Disposal.RELEASED;
                            }
                        } catch (Throwable error) {
                            synchronized (this) {
                                cleanupFailure = error;
                                disposal = Disposal.UNCERTAIN;
                            }
                        }
                        notifyCompletion();
                    });
        } catch (Throwable error) {
            synchronized (this) {
                cleanupFailure = error;
                disposal = Disposal.UNCERTAIN;
            }
            notifyCompletion();
        } finally {
            returned.set(true);
        }
    }

    private void notifyCompletion() {
        Completion completed;
        Throwable error;
        synchronized (this) {
            completed = completion;
            completion = null;
            error = cleanupFailure;
        }
        if (completed != null)
            try {
                completed.ended(error);
            } catch (Throwable delivery) {
                synchronized (this) {
                    if (retirementFailure == null) retirementFailure = delivery;
                }
            }
    }

    public synchronized Disposal disposal() {
        return disposal;
    }

    public synchronized int borrowers() {
        return leases.size();
    }

    public synchronized Throwable retirementFailure() {
        return retirementFailure;
    }

    public synchronized Throwable cleanupFailure() {
        return cleanupFailure;
    }
}

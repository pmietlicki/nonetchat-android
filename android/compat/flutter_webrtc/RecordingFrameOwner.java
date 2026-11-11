package com.cloudwebrtc.webrtc.record;

import java.util.ArrayList;
import java.util.List;

/** index the exact frame before acquisition, keep failed releases owned. */
public final class RecordingFrameOwner {
    private final List<Entry> frames = new ArrayList<>();

    public final class Entry {
        private final Runnable release, retired;
        private boolean retained, uncertain, attempted, closed;
        private RuntimeException acquisitionFailure =
                new IllegalStateException("Frame acquisition unconfirmed");
        private Entry(Runnable release, Runnable retired) {
            this.release = release;
            this.retired = retired;
        }

        public synchronized void acquire(Runnable retain) {
            if (attempted || closed) throw new IllegalStateException("Frame already acquired or retired");
            java.util.Objects.requireNonNull(retain);
            attempted = true;
            uncertain = true;
            try {
                retain.run();
                retained = true;
                uncertain = false;
            } catch (RuntimeException failure) {
                acquisitionFailure = failure;
                throw failure;
            }
        }

        public void release() {
            synchronized (this) {
                if (uncertain) throw acquisitionFailure;
                if (retained) {
                    release.run();
                    retained = false;
                }
                if (!closed) {
                    retired.run();
                    closed = true;
                }
            }
            synchronized (frames) { frames.remove(this); }
        }
    }

    public Entry acquire(Runnable retain, Runnable release) {
        Entry entry = prepare(release, () -> {});
        entry.acquire(retain);
        return entry;
    }

    /** Index the local retirement before any native retain can start. */
    public Entry prepare(Runnable release, Runnable retired) {
        java.util.Objects.requireNonNull(release);
        java.util.Objects.requireNonNull(retired);
        Entry entry = new Entry(release, retired);
        synchronized (frames) { frames.add(entry); }
        return entry;
    }

    /** After callback admission and the original render queue have drained. */
    public void releaseAll() {
        final List<Entry> snapshot;
        synchronized (frames) { snapshot = new ArrayList<>(frames); }
        RuntimeException failure = null;
        for (Entry entry : snapshot) {
            try { entry.release(); }
            catch (RuntimeException error) { if (failure == null) failure = error; }
        }
        if (failure != null) throw failure;
    }

    public boolean released() { synchronized (frames) { return frames.isEmpty(); } }
}

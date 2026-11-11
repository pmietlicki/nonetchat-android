package com.cloudwebrtc.webrtc.record;

/** No native acquisition, protocol or time-based proof. */
public final class RecordingAdmission {
    private boolean retired;
    private int active;

    public final class Entry implements AutoCloseable {
        private boolean closed;
        private Entry() {}
        @Override public void close() {
            synchronized (RecordingAdmission.this) {
                if (closed) return;
                closed = true;
                active--;
                if (active == 0) RecordingAdmission.this.notifyAll();
            }
        }
    }

    public Entry enter() {
        // Allocation precedes ownership accounting. Constructor failure cannot
        // strand an admission that no callback is able to return.
        Entry entry = new Entry();
        synchronized (this) {
            if (retired) return null;
            if (active == Integer.MAX_VALUE) throw new IllegalStateException("Admission counter overflow");
            active++;
            return entry;
        }
    }
    public synchronized void retire() { retired = true; }
    // Worker only. Callers finish entering/posting before their entry closes;
    // native queue barriers must follow this drain, never merely retire().
    public synchronized void drain() throws InterruptedException {
        if (!retired) throw new IllegalStateException("Admission still open");
        while (active != 0) wait();
    }
}

package com.cloudwebrtc.webrtc.record;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Engine-local resource capabilities; never a network/session identifier. */
public final class RecordingRegistry<T> {
    public static final class Entry<T> {
        private final int id;
        private final String purpose;
        public final T value;
        private Entry(int id, String purpose, T value) {
            this.id = id;
            this.purpose = purpose;
            this.value = value;
        }
    }

    private final Map<Integer, Entry<T>> entries = new HashMap<>();

    public synchronized Entry<T> insert(int id, String purpose, T value) {
        if (id < 0 || value == null ||
                (purpose != null && !purpose.matches("[A-Za-z0-9_-]{24}"))) {
            throw new IllegalArgumentException("Invalid recording capability");
        }
        if (entries.containsKey(id)) {
            throw new IllegalStateException("Recording identifier already owned");
        }
        Entry<T> entry = new Entry<>(id, purpose, value);
        entries.put(id, entry);
        return entry;
    }

    public synchronized Entry<T> find(int id, String purpose) {
        Entry<T> entry = entries.get(id);
        return entry != null && Objects.equals(entry.purpose, purpose) ? entry : null;
    }

    public synchronized boolean remove(Entry<T> entry) {
        if (entries.get(entry.id) != entry) return false;
        entries.remove(entry.id);
        return true;
    }
}

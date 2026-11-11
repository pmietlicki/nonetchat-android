package com.cloudwebrtc.webrtc.record;

import java.util.concurrent.CountDownLatch;

/** keeps the original accepted native cleanup across interruption. */
public final class RecordingCleanupQueue {
    public interface Queue { boolean post(Runnable task); }
    public interface Cleanup { void run() throws Exception; }

    private static final class Task implements Runnable {
        final Cleanup cleanup;
        final CountDownLatch completed = new CountDownLatch(1);
        Exception failure;
        Task(Cleanup cleanup) { this.cleanup = cleanup; }
        @Override public void run() {
            try { cleanup.run(); }
            catch (Throwable error) {
                failure = error instanceof Exception ? (Exception) error
                        : new IllegalStateException("Native cleanup task failed", error);
            } finally { completed.countDown(); }
        }
    }

    private final Queue queue;
    private Task pending;
    public RecordingCleanupQueue(Queue queue) { this.queue = queue; }

    /** Closure worker only; callers never infer native state from this flag. */
    public synchronized boolean hasPending() { return pending != null; }

    /** Worker only. A rejected post is retryable; an interrupted wait stays owned. */
    public synchronized void run(Cleanup cleanup) throws Exception {
        enqueue(cleanup);
        await();
    }

    /** Admit both track barriers before waiting on either dependent writer. */
    public synchronized void enqueue(Cleanup cleanup) {
        if (pending == null) {
            Task task = new Task(cleanup);
            // Android Handler.post neither runs then rejects nor throws after
            // accepting. A false result must never be treated as native close.
            if (!queue.post(task)) throw new IllegalStateException("Native cleanup queue unavailable");
            pending = task;
        }
    }

    public synchronized void await() throws Exception {
        Task task = pending;
        if (task == null) return;
        task.completed.await();
        pending = null;
        if (task.failure != null) throw task.failure;
    }
}

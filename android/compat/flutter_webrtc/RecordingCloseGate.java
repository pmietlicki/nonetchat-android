package com.cloudwebrtc.webrtc.record;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Single native owner. No timeout can turn uncertain release into success. */
public final class RecordingCloseGate {
    public interface Attempt {
        void close() throws Exception;
        boolean released();
    }

    public interface Completion {
        void complete(Exception error, boolean released);
    }

    private final Attempt attempt;
    private final Executor executor;
    private final boolean ownsExecutor;
    private final List<Completion> waiting = new ArrayList<>();
    private boolean closing;
    private boolean released;

    public RecordingCloseGate(Attempt attempt) {
        this(attempt, Executors.newSingleThreadExecutor(), true);
    }

    /** Injected scheduling exercises blocked/failed native releases in tests. */
    public RecordingCloseGate(Attempt attempt, Executor executor) {
        this(attempt, executor, false);
    }

    private RecordingCloseGate(Attempt attempt, Executor executor, boolean ownsExecutor) {
        this.attempt = attempt;
        this.executor = executor;
        this.ownsExecutor = ownsExecutor;
    }

    public void close(Completion completion) {
        boolean alreadyReleased;
        synchronized (this) {
            alreadyReleased = released;
            if (!alreadyReleased) {
                waiting.add(completion);
                if (closing) return;
                closing = true;
            }
        }
        if (alreadyReleased) {
            deliver(completion, null, true);
            return;
        }
        try {
            executor.execute(() -> {
                Exception failure = null;
                try {
                    attempt.close();
                } catch (Exception error) {
                    failure = error;
                }
                boolean confirmed;
                try {
                    confirmed = attempt.released();
                } catch (Exception error) {
                    confirmed = false;
                    if (failure == null) failure = error;
                }
                if (!confirmed && failure == null) {
                    failure = new IllegalStateException("Recording release unconfirmed");
                }
                finish(failure, confirmed);
            });
        } catch (RuntimeException error) {
            // Rejection before execution retains ownership and permits retry.
            finish(error, false);
        }
    }

    private void finish(Exception error, boolean confirmed) {
        final List<Completion> completions;
        synchronized (this) {
            if (!closing) return;
            released = confirmed;
            closing = false;
            completions = new ArrayList<>(waiting);
            waiting.clear();
        }
        if (confirmed && ownsExecutor) ((ExecutorService) executor).shutdown();
        for (Completion completion : completions) deliver(completion, error, confirmed);
    }

    private static void deliver(Completion completion, Exception error, boolean confirmed) {
        try {
            completion.complete(error, confirmed);
        } catch (RuntimeException ignored) {
            // A dead Flutter reply recipient cannot retain native resources or
            // prevent a different waiting recipient from observing their state.
        }
    }
}

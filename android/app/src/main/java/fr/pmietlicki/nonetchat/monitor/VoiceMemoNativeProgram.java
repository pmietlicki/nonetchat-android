package fr.pmietlicki.nonetchat.monitor;

import android.media.AudioManager;
import android.os.SystemClock;

import com.cloudwebrtc.webrtc.record.RecordingCloseGate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Owns capture, encoder and the account's original file until native closure. */
public final class VoiceMemoNativeProgram {
    public enum Event { INTERRUPTED, LIMIT_REACHED, FAILED }
    private static final long LEVEL_PERIOD_MS = 100;

    private final String path;
    private final long budget;
    private final AudioManager audio;
    private final Consumer<Event> listener;
    private final IntConsumer levelListener;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private final RecordingCloseGate closeGate;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean unusable = new AtomicBoolean();
    private final CompletableFuture<Boolean> opening = new CompletableFuture<>();
    private RecordingOwnedFile file;
    private VoiceMemoMicrophone microphone;
    private VoiceMemoFileEncoder encoder;
    private ByteBuffer buffer;
    private RecordingOwnedFile.Closed completion;
    private boolean started, recording, interrupted, released;
    private long inputTurn;
    private int peak;
    private long nextLevelAt;

    public VoiceMemoNativeProgram(String path, long budget, AudioManager audio,
                                  Consumer<Event> listener, IntConsumer levelListener) {
        this.path = Objects.requireNonNull(path);
        if (budget <= 0 || budget > RecordingFragmentChannel.MAX_FILE_BYTES) {
            throw new IllegalArgumentException("Invalid memo file budget");
        }
        this.budget = budget;
        this.audio = Objects.requireNonNull(audio);
        this.listener = Objects.requireNonNull(listener);
        this.levelListener = Objects.requireNonNull(levelListener);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        closeGate = new RecordingCloseGate(new RecordingCloseGate.Attempt() {
            @Override public void close() throws Exception { closeOriginals(); }
            @Override public boolean released() { return released; }
        }, worker);
    }

    /** The caller indexes this operation before the synchronous file loan. */
    public synchronized CompletableFuture<Boolean> start(
            Callable<RecordingOwnedFile> borrow, BooleanSupplier permitted) {
        if (stopped.get() || file != null || opening.isDone()) return opening;
        try {
            requireCapture(permitted);
            file = Objects.requireNonNull(borrow.call());
            worker.execute(() -> open(permitted));
        } catch (Exception error) {
            opening.completeExceptionally(error);
            stop(false);
        }
        return opening;
    }

    private void requireCapture(BooleanSupplier permitted) throws IOException {
        if (stopped.get() || !permitted.getAsBoolean()) throw new IOException("Memo capture withdrawn");
    }

    private void open(BooleanSupplier permitted) {
        try {
            requireCapture(permitted);
            encoder = new VoiceMemoFileEncoder(file, budget, () -> {
                if (!stopped.get()) worker.execute(this::limitReached);
            });
            encoder.prepare(path);
            requireCapture(permitted);
            microphone = new VoiceMemoMicrophone(audio, worker);
            if (!microphone.start()) throw new IOException("Memo microphone unavailable");
            requireCapture(permitted);
            // Read two AAC-LC frame periods at a time. The encoder queues bounded
            // copies, so this single direct buffer can be reused after submit.
            buffer = ByteBuffer.allocateDirect(2 * 1024 * Short.BYTES).order(ByteOrder.nativeOrder());
            started = recording = true;
            opening.complete(true);
            startReading();
        } catch (Exception error) {
            opening.completeExceptionally(error);
            stop(false);
        }
    }

    private void startReading() {
        long turn = ++inputTurn;
        peak = 0;
        nextLevelAt = SystemClock.elapsedRealtime() + LEVEL_PERIOD_MS;
        worker.execute(() -> read(turn));
    }

    private void read(long turn) {
        if (stopped.get() || !recording || inputTurn != turn) return;
        try {
            int bytes = microphone.read(buffer);
            if (bytes < 0) {
                pauseInput();
                interrupted = true;
                listener.accept(Event.INTERRUPTED);
                return;
            }
            if (bytes > 0) {
                encoder.submitPcm(buffer);
                publishLevel(bytes);
            }
            if (!stopped.get() && recording) {
                long delayMs = bytes == buffer.capacity() ? 0
                        : 1024L * 1000 / VoiceMemoFileEncoder.SAMPLE_RATE;
                worker.schedule(() -> read(turn), delayMs, TimeUnit.MILLISECONDS);
            }
        } catch (Exception error) {
            fail();
        }
    }

    private void publishLevel(int bytes) {
        for (int offset = 0; offset < bytes; offset += Short.BYTES) {
            peak = Math.max(peak, Math.abs((int) buffer.getShort(offset)));
        }
        long now = SystemClock.elapsedRealtime();
        if (now >= nextLevelAt) {
            if (!stopped.get()) levelListener.accept(peak);
            peak = 0;
            nextLevelAt = now + LEVEL_PERIOD_MS;
        }
    }

    private void limitReached() {
        if (stopped.get()) return;
        stop(true);
        listener.accept(Event.LIMIT_REACHED);
    }

    private void fail() {
        if (stopped.get()) return;
        stop(false);
        listener.accept(Event.FAILED);
    }

    private void pauseInput() throws IOException {
        recording = false;
        ++inputTurn;
        if (microphone != null) microphone.pause();
    }

    public CompletableFuture<Boolean> pause() {
        return command(() -> {
            pauseInput();
            return true;
        });
    }

    /** The original operation is resumed only with a fresh visible admission. */
    public CompletableFuture<Boolean> resume(BooleanSupplier permitted) {
        return command(() -> {
            if (recording) return true;
            if (!permitted.getAsBoolean()) return false;
            if (!microphone.start()) {
                if (!interrupted) {
                    interrupted = true;
                    listener.accept(Event.INTERRUPTED);
                }
                return false;
            }
            try {
                requireCapture(permitted);
            } catch (IOException withdrawn) {
                pauseInput();
                return false;
            }
            interrupted = false;
            recording = true;
            startReading();
            return true;
        });
    }

    private synchronized CompletableFuture<Boolean> command(Callable<Boolean> action) {
        if (stopped.get()) return CompletableFuture.completedFuture(false);
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        worker.execute(() -> {
            try {
                result.complete(!stopped.get() && started && action.call());
            } catch (Exception error) {
                fail();
                result.completeExceptionally(error);
            }
        });
        return result;
    }

    public synchronized CompletableFuture<RecordingOwnedFile.Closed> stop(boolean keep) {
        if (!keep) unusable.set(true);
        stopped.set(true);
        opening.complete(false);
        CompletableFuture<RecordingOwnedFile.Closed> result = new CompletableFuture<>();
        closeGate.close((error, confirmed) -> {
            if (confirmed) result.complete(completion);
            else result.completeExceptionally(error);
        });
        return result;
    }

    private void closeOriginals() throws Exception {
        recording = false;
        if (microphone != null) {
            microphone.close();
            microphone = null;
        }
        if (encoder != null) {
            completion = encoder.finish(started && !unusable.get());
            encoder = null;
        } else if (file != null) {
            completion = file.finish(false);
            if (!completion.released) throw new IOException("Original memo output remains owned");
        }
        file = null;
        buffer = null;
        released = true;
        worker.shutdown();
    }
}

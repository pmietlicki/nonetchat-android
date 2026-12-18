package fr.pmietlicki.nonetchat.monitor;

import com.cloudwebrtc.webrtc.record.ReceivedRecordRenderer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Audio-only encoder and muxer, owned by one original microphone operation.
 * The owner serializes all calls and stops the input before finishing this file.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public final class VoiceMemoFileEncoder {
    public static final int SAMPLE_RATE = 44_100;

    private final RecordingOwnedFile file;
    private final Media3RecordingMuxer muxer;
    private final ReceivedRecordRenderer renderer;
    private final AtomicBoolean limitReached = new AtomicBoolean();
    private final Runnable onLimit;
    private boolean ready, stopping;
    private Exception failure;

    public VoiceMemoFileEncoder(RecordingOwnedFile file, long budget, Runnable onLimit) {
        this.file = Objects.requireNonNull(file);
        this.onLimit = Objects.requireNonNull(onLimit);
        this.muxer = new Media3RecordingMuxer(file, budget, false, this::limitReached);
        this.renderer = ReceivedRecordRenderer.forVoiceMemo();
    }

    public void prepare(String path) throws Exception {
        if (stopping || ready) throw new IllegalStateException("Memo encoder retired or prepared");
        file.prepare(path);
        renderer.initialize(muxer, null, false, this::limitReached);
        ready = true;
    }

    public void submitPcm(ByteBuffer mono) throws Exception {
        if (stopping || !ready || limitReached.get()) return;
        int size = mono.remaining();
        if (size == 0 || size % Short.BYTES != 0) throw new IllegalArgumentException("Invalid mono PCM");
        renderer.submitPcm(mono, Short.SIZE, SAMPLE_RATE, 1, size / Short.BYTES);
        if (renderer.recordingFailure() != null) throw renderer.recordingFailure();
    }

    private void limitReached() {
        if (limitReached.compareAndSet(false, true)) onLimit.run();
    }

    public RecordingOwnedFile.Closed finish(boolean retain) throws Exception {
        stopping = true;
        try {
            renderer.release();
        } catch (InterruptedException error) {
            throw error;
        } catch (Exception error) {
            if (failure == null) failure = error;
        }
        if (!renderer.resourcesReleased()) {
            throw new IOException("Original memo encoder remains owned", failure);
        }
        boolean finalized = retain && ready && failure == null && muxer.validPrefix();
        if (finalized && !limitReached.get()) {
            try {
                muxer.validateInputSummary(renderer.inputSummary());
            } catch (Exception error) {
                failure = error;
                finalized = false;
            }
        }
        RecordingOwnedFile.Closed closed = file.finish(finalized);
        if (!closed.released) throw new IOException("Original memo file closure is uncertain", failure);
        return closed;
    }
}

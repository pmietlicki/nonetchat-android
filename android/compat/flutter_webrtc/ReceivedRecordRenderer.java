package com.cloudwebrtc.webrtc.record;

import android.os.SystemClock;
import org.webrtc.AudioTrackSink;
import org.webrtc.EglBase;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

import java.nio.ByteBuffer;
import java.util.function.LongSupplier;

/** Uses the existing SDK encoder/EGL/drain implementation, with selected PCM. */
public final class ReceivedRecordRenderer implements AudioTrackSink, VideoSink {
    private final VideoFileRenderer renderer;
    private final RecordingCaptureBudget encoded = RecordingCaptureBudget.encoded();

    public ReceivedRecordRenderer() {
        this(new VideoFileRenderer());
    }

    ReceivedRecordRenderer(LongSupplier clock) {
        this(new VideoFileRenderer(clock));
    }

    private ReceivedRecordRenderer(VideoFileRenderer renderer) {
        this.renderer = renderer;
    }

    public static ReceivedRecordRenderer forVoiceMemo() {
        return new ReceivedRecordRenderer(new VideoFileRenderer(SystemClock::elapsedRealtimeNanos, 64_000));
    }

    public void initialize(RecordingMuxer muxer, EglBase.Context context, boolean video) {
        // Android KEY_I_FRAME_INTERVAL = 0 requests an independently decodable
        // frame for every image. Ordinary SDK recordings retain five seconds.
        renderer.initialize(muxer, context, true, video, 0, encoded);
    }

    public void initialize(RecordingMuxer muxer, EglBase.Context context, boolean video, Runnable durationLimit) {
        renderer.initialize(muxer, context, video, encoded, durationLimit);
    }

    public RecordingAvTimeline.InputSummary inputSummary() { return renderer.inputSummary(); }

    @Override
    public void onFrame(VideoFrame frame) {
        renderer.onFrame(frame);
    }

    @Override
    public void onData(
            ByteBuffer data, int bits, int rate, int channels, int frames, long senderCaptureMs) {
        submitPcm(data, bits, rate, channels, frames);
    }

    public void submitPcm(ByteBuffer data, int bits, int rate, int channels, int frames) {
        renderer.onAudioTrackData(data, bits, rate, channels, frames);
    }

    public void stopAdmission() {
        renderer.stopAdmission();
    }

    public void release() throws Exception {
        renderer.release();
        if (!encoded.drained()) throw new IllegalStateException("Encoded packets remain owned");
        encoded.retire();
    }

    public boolean resourcesReleased() {
        return renderer.resourcesReleased() && encoded.drained();
    }

    public Exception recordingFailure() { return renderer.recordingFailure(); }
    public String recordingError() {
        return renderer.recordingError();
    }
}

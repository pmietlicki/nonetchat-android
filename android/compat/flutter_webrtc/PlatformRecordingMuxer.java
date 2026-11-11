package com.cloudwebrtc.webrtc.record;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Preserves the original SDK's ordinary path and MediaMuxer operations. */
final class PlatformRecordingMuxer implements RecordingMuxer {
    private final MediaMuxer original;

    PlatformRecordingMuxer(String path) throws IOException {
        original = new MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
    }

    public int addTrack(MediaFormat format) {
        return original.addTrack(format);
    }

    public void start() {
        original.start();
    }

    public void writeSampleData(int track, ByteBuffer bytes, MediaCodec.BufferInfo info) {
        original.writeSampleData(track, bytes, info);
    }

    public void stop() {
        original.stop();
    }

    public void release() {
        original.release();
    }
}

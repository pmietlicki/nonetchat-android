package com.cloudwebrtc.webrtc.record;

import android.media.MediaCodec;
import android.media.MediaFormat;

import java.nio.ByteBuffer;

/** Codec adapter only. The supplying owner retains acquisition and close proof. */
public interface RecordingMuxer {
    int addTrack(MediaFormat format) throws Exception;

    void start() throws Exception;

    void writeSampleData(int track, ByteBuffer bytes, MediaCodec.BufferInfo info) throws Exception;

    default void writeOwned(
            int track,
            ByteBuffer bytes,
            MediaCodec.BufferInfo info,
            RecordingCaptureBudget.Lease charge)
            throws Exception {
        writeSampleData(track, bytes, info);
        if (charge != null) charge.close();
    }

    void stop() throws Exception;

    void release() throws Exception;
}

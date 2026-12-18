package fr.pmietlicki.nonetchat.monitor;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.SystemClock;

import com.cloudwebrtc.webrtc.record.RecordingCaptureBudget;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;

/** One local input for an original memo operation. All calls and callbacks
 * run serially on its worker. No system callback is allowed to start audio.
 */
public final class VoiceMemoMicrophone {
    private final AudioManager audio;
    private final Executor worker;
    private AudioRecord record;
    private AudioManager.AudioRecordingCallback callback;
    private boolean retired, dead, interrupted;
    private long checkedModeAt;

    public VoiceMemoMicrophone(AudioManager audio, Executor worker) {
        this.audio = Objects.requireNonNull(audio);
        this.worker = Objects.requireNonNull(worker);
    }

    // Permission and the original foreground service are confirmed by the operation before Start.
    @SuppressLint("MissingPermission")
    public boolean start() throws IOException {
        if (retired || dead || callback != null) throw new IllegalStateException("Memo input already active or retired");
        if (inCall()) return false;
        if (record == null) {
            final int rate = VoiceMemoFileEncoder.SAMPLE_RATE;
            final int mask = AudioFormat.CHANNEL_IN_MONO;
            final int encoding = AudioFormat.ENCODING_PCM_16BIT;
            int minimum = AudioRecord.getMinBufferSize(rate, mask, encoding);
            if (minimum <= 0 || minimum > RecordingCaptureBudget.MAX_BYTES) {
                throw new IOException("Memo input buffer is unavailable");
            }
            record = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                            .setEncoding(encoding).build())
                    .setBufferSizeInBytes(minimum).build();
        }
        final AudioRecord exact = record;
        if (exact.getState() != AudioRecord.STATE_INITIALIZED || exact.getRecordingState() != AudioRecord.RECORDSTATE_STOPPED
                || exact.getSampleRate() != VoiceMemoFileEncoder.SAMPLE_RATE || exact.getChannelCount() != 1
                || exact.getAudioFormat() != AudioFormat.ENCODING_PCM_16BIT) {
            throw new IOException("Memo input format is unavailable");
        }
        interrupted = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            callback = new AudioManager.AudioRecordingCallback() {
                @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                    if (record == exact && callback == this) {
                        for (AudioRecordingConfiguration config : configs) {
                            if (config.getClientAudioSessionId() == exact.getAudioSessionId()
                                    && config.isClientSilenced()) interrupted = true;
                        }
                    }
                }
            };
            exact.registerAudioRecordingCallback(worker, callback);
        }
        exact.startRecording();
        if (exact.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IOException("Memo microphone start was not confirmed");
        }
        checkedModeAt = SystemClock.elapsedRealtime();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            AudioRecordingConfiguration configuration = exact.getActiveRecordingConfiguration();
            if (configuration != null && configuration.isClientSilenced()) {
                pause();
                return false;
            }
        }
        return true;
    }

    /** Returns -1 on interruption, zero if the nonblocking input has no bytes. */
    public int read(ByteBuffer buffer) throws IOException {
        final AudioRecord exact = record;
        if (exact == null || retired) throw new IllegalStateException("Memo input retired");
        if (!buffer.isDirect() || buffer.capacity() == 0 || buffer.capacity() % Short.BYTES != 0
                || buffer.capacity() > RecordingCaptureBudget.MAX_BYTES) {
            throw new IllegalArgumentException("Invalid memo read buffer");
        }
        if (interrupted || exact.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) return -1;
        long now = SystemClock.elapsedRealtime();
        if (now - checkedModeAt >= 1000) {
            checkedModeAt = now;
            if (inCall()) return -1;
        }
        buffer.clear();
        int bytes = exact.read(buffer, buffer.capacity(), AudioRecord.READ_NON_BLOCKING);
        if (bytes == AudioRecord.ERROR_DEAD_OBJECT) {
            dead = true;
            return -1;
        }
        if (bytes < 0 || bytes > buffer.capacity() || bytes % Short.BYTES != 0) {
            throw new IOException("Memo microphone read failed");
        }
        buffer.limit(bytes);
        return bytes;
    }

    private boolean inCall() {
        int mode = audio.getMode();
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
    }

    public void pause() throws IOException {
        final AudioRecord exact = record;
        if (exact == null) return;
        if (!dead) {
            if (exact.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) exact.stop();
            if (exact.getRecordingState() != AudioRecord.RECORDSTATE_STOPPED) {
                throw new IOException("Original memo microphone is still active");
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && callback != null) {
            exact.unregisterAudioRecordingCallback(callback);
            callback = null;
        }
        if (dead) {
            // A dead native input cannot be restarted. Close the exact object
            // before a new visible Resume can obtain another physical input.
            exact.release();
            record = null;
            dead = false;
        }
    }

    private void releaseRecord() throws IOException {
        pause();
        if (record != null) {
            record.release();
            record = null;
        }
    }

    public void close() throws IOException {
        retired = true;
        releaseRecord();
    }
}

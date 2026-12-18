// Modifications by Signify, Copyright 2025, Signify Holding -  SPDX-License-Identifier: MIT
// NoNetChat compatibility: indexed acquisition and confirmed native retirement.

package com.cloudwebrtc.webrtc.record;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import org.webrtc.EglBase;
import org.webrtc.GlRectDrawer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoFrameDrawer;
import org.webrtc.VideoSink;
import org.webrtc.audio.JavaAudioDeviceModule;
import org.webrtc.audio.JavaAudioDeviceModule.SamplesReadyCallback;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.LongSupplier;

class VideoFileRenderer implements VideoSink, SamplesReadyCallback {
    private static final String TAG = "VideoFileRenderer";
    private HandlerThread renderThread;
    private Handler renderThreadHandler;
    private HandlerThread audioThread;
    private Handler audioThreadHandler;
    private int outputFileWidth = -1;
    private int outputFileHeight = -1;
    private ByteBuffer[] encoderOutputBuffers;
    private ByteBuffer[] audioInputBuffers;
    private ByteBuffer[] audioOutputBuffers;
    private EglBase eglBase;
    private EglBase.Context sharedContext;
    private VideoFrameDrawer frameDrawer;

    // TODO: these ought to be configurable as well
    private static final String MIME_TYPE = "video/avc";    // H.264 Advanced Video Coding
    private static final int FRAME_RATE = 30;               // 30fps
    private static final int IFRAME_INTERVAL = 5;           // 5 seconds between I-frames
    // Preserve the SDK's existing audio-output poll interval for input too.
    private static final long AUDIO_CODEC_WAIT_US = 1000;

    private RecordingMuxer mediaMuxer;
    private boolean nonetWithVideo = true;
    private boolean nonetSelectedOutput;
    private int nonetIFrameInterval = IFRAME_INTERVAL;
    private MediaCodec encoder;
    private MediaCodec.BufferInfo bufferInfo;
    private MediaCodec.BufferInfo audioBufferInfo;
    private RecordingMuxerGate<MediaFormat> muxerGate;
    private volatile boolean isRunning = true;
    private GlRectDrawer drawer;
    private Surface surface;
    private MediaCodec audioEncoder;
    private MediaCodec nonetCapabilityProbe;
    private boolean encoderInitFailed = false;

    private final RecordingAdmission callbackAdmission = new RecordingAdmission();
    private final RecordingFrameOwner frameOwner = new RecordingFrameOwner();
    private final LongSupplier continuousClock;
    private final int audioBitrate;
    private RecordingAvTimeline timeline;
    private final RecordingCaptureBudget videoBudget = RecordingCaptureBudget.video();
    private final RecordingCaptureBudget audioBudget = RecordingCaptureBudget.audio();
    private RecordingCleanupQueue.Queue renderInput, audioInput;
    private final Exception callbackFailure = new IllegalStateException("Received capture callback failed");
    private RecordingCleanupQueue renderCleanup, audioCleanup;
    private volatile boolean released, muxerReleased;
    private volatile boolean audioDrained, renderDrained;
    private volatile Exception recordingFailure;
    private Runnable nonetDurationLimit;
    private final java.util.concurrent.atomic.AtomicBoolean durationNotified = new java.util.concurrent.atomic.AtomicBoolean();
    private boolean nonetVideoCodecStarted, nonetAudioCodecStarted;
    private final RecordingCodecEnd videoEnd = new RecordingCodecEnd();
    private final RecordingCodecEnd audioEnd = new RecordingCodecEnd();

    VideoFileRenderer() { this(SystemClock::elapsedRealtimeNanos); }
    VideoFileRenderer(LongSupplier continuousClock) {
        this(continuousClock, 64 * 1024);
    }

    VideoFileRenderer(LongSupplier continuousClock, int audioBitrate) {
        this.continuousClock = java.util.Objects.requireNonNull(continuousClock);
        this.audioBitrate = audioBitrate;
    }

    private void activateHandoffs() {
        if (!isRunning || timeline != null) throw new IllegalStateException("Capture ingress retired or active");
        timeline = new RecordingAvTimeline(continuousClock.getAsLong(), nonetSelectedOutput && nonetDurationLimit != null);
    }

    // The recorder stores this renderer before initialize can acquire anything.
    void initialize(String outputFile, EglBase.Context context, boolean withAudio) throws IOException {
        if (!isRunning || mediaMuxer != null || released) throw new IllegalStateException("Renderer already initialized");
        // Preserve the ordinary SDK acquisition order: index its original muxer
        // before any later setup can fail or observe retired admission.
        mediaMuxer = new PlatformRecordingMuxer(outputFile);
        initializeOwned(context, withAudio, true, IFRAME_INTERVAL, null);
    }

    void initialize(RecordingMuxer original, EglBase.Context context, boolean withAudio,
                    boolean withVideo, int iframeInterval, RecordingCaptureBudget encodedBudget) {
        if (!isRunning || mediaMuxer != null || released || original == null || (!withAudio && !withVideo))
            throw new IllegalStateException("Renderer already initialized or missing original muxer");
        mediaMuxer = original;
        initializeOwned(context, withAudio, withVideo, iframeInterval, encodedBudget);
    }

    void initialize(RecordingMuxer original, EglBase.Context context, boolean video,
                    RecordingCaptureBudget encoded, Runnable durationLimit) {
        if (durationLimit == null) throw new IllegalArgumentException("Missing original duration callback");
        nonetDurationLimit = durationLimit;
        initialize(original, context, true, video, 0, encoded);
    }

    RecordingAvTimeline.InputSummary inputSummary() {
        if (!resourcesReleased() || recordingFailure != null || timeline == null)
            throw new IllegalStateException("Original input drain unavailable");
        return timeline.inputSummary();
    }

    private void callbackFailed(Throwable error) {
        if (nonetSelectedOutput && timeline != null && timeline.isDurationLimitFailure(error)
                && nonetDurationLimit != null) {
            stopAdmission();
            if (durationNotified.compareAndSet(false, true)) {
                try { nonetDurationLimit.run(); }
                catch (Throwable failure) {
                    failRecording(failure instanceof Exception ? (Exception) failure : callbackFailure);
                    if (failure instanceof Error) throw (Error) failure;
                }
            }
            return;
        }
        failRecording(error instanceof Exception ? (Exception) error : callbackFailure);
    }

    private void initializeOwned(EglBase.Context context, boolean withAudio,
                    boolean withVideo, int iframeInterval, RecordingCaptureBudget encodedBudget) {
        nonetWithVideo = withVideo;
        nonetSelectedOutput = encodedBudget != null;
        nonetIFrameInterval = iframeInterval;
        bufferInfo = new MediaCodec.BufferInfo();
        sharedContext = context;
        muxerGate = new RecordingMuxerGate<>(new RecordingMuxerGate.Sink<MediaFormat>() {
            @Override public int addTrack(MediaFormat format) throws Exception {
                return mediaMuxer.addTrack(format);
            }
            @Override public void start() throws Exception { mediaMuxer.start(); }
            @Override public void write(int track, ByteBuffer bytes, long stampUs, int flags) throws Exception {
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                info.set(bytes.position(), bytes.remaining(), stampUs, flags);
                mediaMuxer.writeSampleData(track, bytes, info);
            }
            @Override public void writeOwned(int track, ByteBuffer bytes, long stampUs, int flags,
                                             RecordingCaptureBudget.Lease charge) throws Exception {
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                info.set(bytes.position(), bytes.remaining(), stampUs, flags);
                mediaMuxer.writeOwned(track, bytes, info, charge);
            }
        }, withAudio, withVideo, encodedBudget);
        renderThread = new HandlerThread(TAG + "RenderThread");
        renderThread.start();
        renderThreadHandler = new Handler(renderThread.getLooper());
        renderInput = renderThreadHandler::post;
        renderCleanup = new RecordingCleanupQueue(renderInput);
        if (withAudio) {
            audioThread = new HandlerThread(TAG + "AudioThread");
            audioThread.start();
            audioThreadHandler = new Handler(audioThread.getLooper());
            audioInput = audioThreadHandler::post;
            audioCleanup = new RecordingCleanupQueue(audioInput);
        }
        activateHandoffs();
    }

    // A partial Handler construction never makes its still-live thread unowned.
    private void prepareCloseQueues() {
        if (renderThread != null && renderCleanup == null && renderThread.isAlive()) {
            renderThreadHandler = new Handler(renderThread.getLooper());
            renderCleanup = new RecordingCleanupQueue(renderThreadHandler::post);
        }
        if (audioThread != null && audioCleanup == null && audioThread.isAlive()) {
            audioThreadHandler = new Handler(audioThread.getLooper());
            audioCleanup = new RecordingCleanupQueue(audioThreadHandler::post);
        }
    }

    Exception recordingFailure() { return recordingFailure; }
    private void failRecording(Exception failure) {
        synchronized(this) { if(recordingFailure==null)recordingFailure = failure; }
        stopAdmission();
    }
    private boolean tryConfigureEncoder(EncoderConfig config) {
        try {
            MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, config.width, config.height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, config.bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, nonetIFrameInterval);

            Log.d(TAG, "Trying encoder config: " + config);

            encoder = MediaCodec.createEncoderByType(MIME_TYPE);
            String codecName = encoder.getName();
            Log.d(TAG, "Codec name: " + codecName);
            if (shouldForceCodecProfile(codecName)) {
                format.setInteger(MediaFormat.KEY_PROFILE, config.profile);
            } else {
                Log.w(TAG, "Skip explicit H264 profile for codec: " + codecName);
            }

            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            // Create input surface *before* starting the encoder
            surface = encoder.createInputSurface();
            Log.d(TAG, "Input surface created successfully: " + surface);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed to configure encoder for config: " + config + ", error: " + e.getMessage());
            if (surface != null) { surface.release(); surface = null; }
            if (encoder != null) {
                encoder.release(); encoder = null; nonetVideoCodecStarted = false;
            }
            return false;
        }
    }

    private boolean shouldForceCodecProfile(String codecName) {
        if (codecName == null) {
            return true;
        }
        return !codecName.startsWith("OMX.qcom.")
                && !"OMX.hisi.video.encoder.avc".equals(codecName);
    }

    private boolean startEncoder() {
        try {
            encoder.start();
            nonetVideoCodecStarted = true;
            encoderOutputBuffers = encoder.getOutputBuffers();
            Log.d(TAG, "Encoder started successfully");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed to start encoder: " + e.getMessage());
            if (surface != null) { surface.release(); surface = null; }
            if (encoder != null) {
                encoder.release(); encoder = null; nonetVideoCodecStarted = false;
            }
            return false;
        }
    }

    private List<EncoderConfig> getSupportedConfigurations(int frameWidth, int frameHeight) {

        int[] bitrates = {6000000, 4000000, 2000000, 1000000};
        int[] profiles = {
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        };
        List<int[]> resolutions = new ArrayList<>();
        resolutions.add(new int[]{frameWidth, frameHeight});
        for (int[] res : Arrays.asList(
                new int[]{1920, 1080},
                new int[]{1280, 720},
                new int[]{854, 480},
                new int[]{640, 360},
                new int[]{426, 240})) {
            // only add resolutions bellow the original stream resolution
            if (res[0] <= frameWidth && res[1] <= frameHeight
                    && !containsResolution(resolutions, res[0], res[1])) {
                resolutions.add(res);
            }
        }

        List<EncoderConfig> configs = new ArrayList<>();
        for (int[] res : resolutions) {
            for (int bitrate : bitrates) {
                for (int profile : profiles) {
                    configs.add(new EncoderConfig(res[0], res[1], bitrate, profile));
                }
            }
        }

        // Sort: prioritize higher resolutions, higher bitrates, Baseline profile
        Collections.sort(configs, new Comparator<EncoderConfig>() {
            @Override
            public int compare(EncoderConfig c1, EncoderConfig c2) {
                int resCompare = Integer.compare(c2.width * c2.height, c1.width * c1.height);
                if (resCompare != 0) return resCompare;
                int bitrateCompare = Integer.compare(c2.bitrate, c1.bitrate);
                if (bitrateCompare != 0) return bitrateCompare;
                return Integer.compare(c1.profile, c2.profile); // Baseline first
            }
        });

        return configs;
    }

    private boolean isProfileSupported(MediaCodecInfo codecInfo, String mimeType, int profile) {
        try {
            MediaCodecInfo.CodecCapabilities caps = codecInfo.getCapabilitiesForType(mimeType);
            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                if (pl.profile == profile) {
                    return true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to check profile support: " + e.getMessage());
        }
        return false;
    }

    private boolean containsResolution(List<int[]> resolutions, int width, int height) {
        for (int[] resolution : resolutions) {
            if (resolution[0] == width && resolution[1] == height) {
                return true;
            }
        }
        return false;
    }

    private void resetVideoEncoderState() {
        encoderStarted = false;
        outputFileWidth = -1;
        outputFileHeight = -1;
        encoderOutputBuffers = null;
    }

    private void releaseVideoEncoderResources() {
        try {
            if (Thread.currentThread() == renderThread) releaseVideoOnWorker();
            else renderCleanup.run(this::releaseVideoOnWorker);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            failRecording(error);
            throw new IllegalStateException("Encoder cleanup interrupted", error);
        } catch (Exception error) {
            failRecording(error);
            throw new IllegalStateException("Encoder cleanup unconfirmed", error);
        }
    }

    private boolean setupEncoderSurface(EglBase.Context eglContext, String contextLabel) {
        try {
            eglBase = EglBase.create(eglContext, EglBase.CONFIG_RECORDABLE);
            eglBase.createSurface(surface);
            eglBase.makeCurrent();
            drawer = new GlRectDrawer();
            return true;
        } catch (Exception error) {
            // A fallback is legal only after the original partial EGL retired.
            if (drawer != null) { drawer.release(); drawer = null; }
            if (eglBase != null) { eglBase.release(); eglBase = null; }
            return false;
        }
    }

    private void initVideoEncoder(int frameWidth, int frameHeight) {
        releaseVideoEncoderResources();
        resetVideoEncoderState();
        encoderInitFailed = false;

        // Check codec capabilities
        MediaCodecInfo codecInfo = null;
        String codecName = null;
        try {
            nonetCapabilityProbe = MediaCodec.createEncoderByType(MIME_TYPE);
            codecInfo = nonetCapabilityProbe.getCodecInfo();
            codecName = codecInfo.getName();
            nonetCapabilityProbe.release();
            nonetCapabilityProbe = null;
        } catch (Exception e) {
            failRecording(e);
            return;
        }

        List<EncoderConfig> configs = getSupportedConfigurations(frameWidth, frameHeight);

        for (EncoderConfig config : configs) {
            // Skip unsupported configurations
            if (codecInfo != null) {
                MediaCodecInfo.VideoCapabilities videoCaps = codecInfo.getCapabilitiesForType(MIME_TYPE).getVideoCapabilities();
                if (!videoCaps.isSizeSupported(config.width, config.height)) {
                    Log.d(TAG, "Skipping unsupported resolution: " + config);
                    continue;
                }
                if (!videoCaps.getBitrateRange().contains(config.bitrate)) {
                    Log.d(TAG, "Skipping unsupported bitrate: " + config);
                    continue;
                }
                if (!shouldForceCodecProfile(codecName)
                        && config.profile != MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline) {
                    Log.d(TAG, "Skipping redundant profile retry for codec " + codecName + ": " + config);
                    continue;
                }
                if (shouldForceCodecProfile(codecName)
                        && !isProfileSupported(codecInfo, MIME_TYPE, config.profile)) {
                    Log.d(TAG, "Skipping unsupported profile: " + config);
                    continue;
                }
            }

            if (tryConfigureEncoder(config) && startEncoder()) {
                outputFileWidth = config.width;
                outputFileHeight = config.height;
                CountDownLatch latch = new CountDownLatch(1);
                Runnable setup = () -> {
                    try {
                        boolean didSetup = false;
                        if (sharedContext != null) {
                            didSetup = setupEncoderSurface(sharedContext, "shared");
                        }
                        if (!didSetup) {
                            didSetup = setupEncoderSurface(null, "standalone");
                        }
                        encoderStarted = didSetup;
                        if (!didSetup) {
                            resetVideoEncoderState();
                            releaseVideoEncoderResources();
                            Log.e(TAG, "Failed to setup EGL surface for config: " + config);
                        }
                    } catch (Exception error) {
                        failRecording(error);
                        encoderStarted = false;
                    } finally {
                        encoderInitializing = false;
                        latch.countDown();
                    }
                };
                if (Thread.currentThread() == renderThread) setup.run();
                else if (!renderThreadHandler.post(setup)) {
                    throw new IllegalStateException("Encoder setup queue unavailable");
                }
                try {
                    latch.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failRecording(e);
                    return;
                }
                if (encoderStarted) {
                    return;
                }
            }
        }

        resetVideoEncoderState();
        encoderInitializing = false;
        encoderInitFailed = true;
        failRecording(new IllegalStateException("No supported encoder configuration"));
    }
    @Override
    public void onFrame(VideoFrame frame) {
        RecordingAdmission.Entry entry = callbackAdmission.enter();
        if (entry == null) return;
        RecordingCaptureBudget.Lease lease = null;
        RecordingFrameOwner.Entry owned = null;
        boolean transferred = false, posted = false;
        try {
            if (!isRunning || encoderInitFailed) return;
            if (!nonetWithVideo) throw new IllegalStateException("Unexpected video source");
            if (timeline == null || renderInput == null) throw new IllegalStateException("Video ingress unavailable");
            long now = continuousClock.getAsLong();
            VideoFrame.Buffer buffer = frame.getBuffer();
            lease = videoBudget.video(buffer.getWidth(), buffer.getHeight(), timeline.elapsedNs(now));
            long presentationUs = timeline.videoTimeUs(now);
            owned = frameOwner.prepare(frame::release, lease::close);
            transferred = true;
            owned.acquire(frame::retain);
            final RecordingFrameOwner.Entry exact = owned;
            posted = renderInput.post(() -> consumeVideo(frame, exact, presentationUs));
            if (!posted) throw new IllegalStateException("Frame queue unavailable");
        } catch (Throwable error) {
            callbackFailed(error);
            if (error instanceof Error) throw (Error) error;
        } finally {
            try {
                if (owned != null && !posted) owned.release();
                else if (!transferred && lease != null) lease.close();
            } catch (Throwable error) {
                failRecording(error instanceof Exception ? (Exception) error : callbackFailure);
                if (error instanceof Error) throw (Error) error;
            } finally { entry.close(); }
        }
    }

    private void consumeVideo(VideoFrame frame, RecordingFrameOwner.Entry owned, long presentationUs) {
        try {
            if (recordingFailure == null) encodeVideo(frame, presentationUs);
        } catch (Throwable error) {
            failRecording(error instanceof Exception ? (Exception) error : callbackFailure);
            if (error instanceof Error) throw (Error) error;
        } finally {
            try { owned.release(); }
            catch (Throwable error) {
                failRecording(error instanceof Exception ? (Exception) error : callbackFailure);
                if (error instanceof Error) throw (Error) error;
            }
        }
    }

    // Consuming render worker only; never EGL or encoder acquisition in onFrame.
    void encodeVideo(VideoFrame frame, long presentationUs) throws Exception {
        if (!encoderStarted) {
            encoderInitializing = true;
            initVideoEncoder(frame.getRotatedWidth(), frame.getRotatedHeight());
        }
        if (!encoderStarted || drawer == null || eglBase == null || encoder == null) {
            throw new IllegalStateException("Video encoder not prepared");
        }
        // Grafika VideoEncoderCore drains before swapBuffers, so a full output
        // queue cannot block the surface producer that must drain that queue.
        drainEncoder();
        if (frameDrawer == null) frameDrawer = new VideoFrameDrawer();
        frameDrawer.drawFrame(frame, drawer, null, 0, 0, outputFileWidth, outputFileHeight);
        eglBase.swapBuffers(presentationUs * 1000);
        drainEncoder();
    }

    /**
     * Release all resources. All already posted frames will be rendered first.
     */
    // Start Signify modification
    // Closure workers execute this; UI only retires admission.
    void stopAdmission() {
        isRunning = false;
        callbackAdmission.retire();
    }

    void release() throws Exception {
        if (released) return;
        stopAdmission();
        // Entries cover the complete callback, including its last enqueue.
        // Queue barriers posted earlier would race a retained VideoFrame.
        callbackAdmission.drain();
        // Already admitted callbacks may still acquire their bounded queue
        // charge. No new callback can enter after retirement above.
        videoBudget.retire();
        audioBudget.retire();
        prepareCloseQueues();
        Exception failure = null;
        // MediaMuxer's native adapters can wait for the other track. Admit
        // both EOS barriers before awaiting either original worker.
        if (audioCleanup != null &&
                (!audioDrained || audioEncoder != null || audioCleanup.hasPending())) {
            audioCleanup.enqueue(() -> {
                try { finishAudioOnWorker(); }
                finally { audioDrained = true; }
            });
        }
        if (renderCleanup != null &&
                (!renderDrained || !videoResourcesReleased() || renderCleanup.hasPending())) {
            renderCleanup.enqueue(() -> {
                try { finishVideoOnWorker(); }
                finally { renderDrained = true; }
            });
        }
        try {
            if (audioCleanup != null) audioCleanup.await();
            else audioDrained = true;
        } catch (InterruptedException error) { throw error; }
        catch (Exception error) { failure = error; }
        try {
            if (renderCleanup != null) renderCleanup.await();
            else {
                finishVideoOnWorker();
                renderDrained = true;
            }
        } catch (InterruptedException error) { throw error; }
        catch (Exception error) { if (failure == null) failure = error; }

        // Both codecs have crossed their actual barriers. A late second format
        // can have posted a flush behind the other track's first barrier.
        // Admit both final flushes before waiting on either native writer.
        if (audioDrained && renderDrained && muxerGate != null && !muxerReleased) {
            try {
                if (audioCleanup != null) audioCleanup.enqueue(() -> muxerGate.drain(RecordingMuxerGate.Track.AUDIO));
                if (nonetWithVideo && renderCleanup != null) renderCleanup.enqueue(() -> muxerGate.drain(RecordingMuxerGate.Track.VIDEO));
            }
            catch (Exception error) { if (failure == null) failure = error; }
            // A failed first task is terminal, not a reason to leave the other
            // admitted barrier unobserved forever. Interruption still retains
            // each original pending task for a later owner retry.
            try { if (audioCleanup != null) audioCleanup.await(); }
            catch (InterruptedException error) { throw error; }
            catch (Exception error) { if (failure == null) failure = error; }
            try { if (renderCleanup != null) renderCleanup.await(); }
            catch (InterruptedException error) { throw error; }
            catch (Exception error) { if (failure == null) failure = error; }
            // A failed or interrupted barrier stays owned. Never stop/release
            // the muxer while the other worker may still be inside native IO.
            if ((audioCleanup != null && audioCleanup.hasPending()) ||
                    (renderCleanup != null && renderCleanup.hasPending())) {
                if (failure != null) throw failure;
                throw new IllegalStateException("Muxer workers have not drained");
            }
        }

        // No track can touch the muxer after both actual queue barriers.
        if (audioDrained && renderDrained && audioEncoder == null && audioBudget.drained() && videoResourcesReleased()) {
            try {
                if (!muxerReleased) {
                    if (renderCleanup != null) renderCleanup.run(this::releaseMuxerOnWorker);
                    else releaseMuxerOnWorker();
                }
            }
            catch (InterruptedException error) { throw error; }
            catch (Exception error) { if (failure == null) failure = error; }
        }
        if (audioDrained && renderDrained && audioEncoder == null && audioBudget.drained() &&
                videoResourcesReleased() && muxerReleased) {
            if (audioThread != null) {
                if (!audioThread.quit() && audioThread.isAlive()) {
                    throw new IllegalStateException("Audio worker retirement refused");
                }
                audioThread.join();
            }
            if (renderThread != null) {
                if (!renderThread.quit() && renderThread.isAlive()) {
                    throw new IllegalStateException("Video worker retirement refused");
                }
                renderThread.join();
            }
            released = true;
        }
        if (failure != null) throw failure;
        if (recordingFailure != null) throw recordingFailure;
    }

    private boolean videoResourcesReleased() {
        return frameOwner.released() && videoBudget.drained() && nonetCapabilityProbe == null && encoder == null && surface == null && eglBase == null &&
                frameDrawer == null && drawer == null;
    }

    boolean resourcesReleased() { return released; }

    String recordingError() {
        return recordingFailure == null ? null : recordingFailure.getClass().getSimpleName();
    }

    private void releaseMuxerOnWorker() throws Exception {
        if (muxerReleased) return;
        if (mediaMuxer == null) { muxerReleased = true; return; }
        Exception failure = null;
        try { if (muxerGate != null) muxerGate.seal(); }
        catch (Exception error) { failure = error; }
        if (muxerGate != null && muxerGate.started()) {
            try { mediaMuxer.stop(); }
            catch (Exception error) { if (failure == null) failure = error; }
        }
        // An uncertain native release retains the original muxer and queued
        // bytes. Its positive release may retire an invalid file, never IO retry.
        mediaMuxer.release();
        muxerReleased = true;
        if (muxerGate != null) muxerGate.nativeReleased();
        if (failure != null) {
            if (recordingFailure == null) recordingFailure = failure;
            throw new IllegalStateException("Recording finalization failed", failure);
        }
    }

    void finishAudioOnWorker() throws Exception {
        Exception failure = null;
        if (audioEncoder != null && nonetAudioCodecStarted && recordingFailure == null) {
            try {
                audioEnd.finish(() -> {
                    while (true) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("AAC EOS interrupted");
                        int index = audioEncoder.dequeueInputBuffer(AUDIO_CODEC_WAIT_US);
                        if (index >= 0) {
                            // MediaCodec ignores an empty EOS timestamp.
                            audioEncoder.queueInputBuffer(index, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            return;
                        }
                        drainAudio();
                    }
                }, this::drainAudioOutput);
            } catch (Exception error) { failRecording(error); failure = error; }
        }
        try { releaseAudioOnWorker(); }
        catch (Exception error) { if (failure == null) failure = error; }
        if (failure != null) throw failure;
    }

    void finishVideoOnWorker() throws Exception {
        Exception failure = null;
        if (encoder != null && nonetVideoCodecStarted && recordingFailure == null) {
            try { videoEnd.finish(encoder::signalEndOfInputStream, this::drainVideoOutput); }
            catch (Exception error) { failRecording(error); failure = error; }
        }
        try { retireVideoOnWorker(); }
        catch (Exception error) { if (failure == null) failure = error; }
        if (failure != null) throw failure;
    }

    private void releaseAudioOnWorker() throws Exception {
        Exception failure = null;
        if (audioEncoder != null) {
            if (nonetAudioCodecStarted) {
                try { audioEncoder.stop(); nonetAudioCodecStarted = false; }
                catch (Exception error) { failure = error; }
            }
            try {
                audioEncoder.release();
                audioEncoder = null;
                nonetAudioCodecStarted = false;
            } catch (Exception error) { if (failure == null) failure = error; }
        }
        if (failure != null) throw failure;
    }

    // Only the original render worker may destroy its current GL resources.
    private void retireVideoOnWorker() throws Exception {
        frameOwner.releaseAll();
        releaseVideoOnWorker();
    }

    private void releaseVideoOnWorker() throws Exception {
        if (nonetCapabilityProbe != null) {
            nonetCapabilityProbe.release();
            nonetCapabilityProbe = null;
        }
        if (eglBase != null && (frameDrawer != null || drawer != null)) eglBase.makeCurrent();
        if (frameDrawer != null) { frameDrawer.release(); frameDrawer = null; }
        if (drawer != null) { drawer.release(); drawer = null; }
        if (eglBase != null) { eglBase.release(); eglBase = null; }
        if (surface != null) { surface.release(); surface = null; }
        Exception failure = null;
        if (encoder != null) {
            if (nonetVideoCodecStarted) {
                try { encoder.stop(); nonetVideoCodecStarted = false; }
                catch (Exception error) { failure = error; }
            }
            try {
                encoder.release();
                encoder = null;
                nonetVideoCodecStarted = false;
            } catch (Exception error) { if (failure == null) failure = error; }
        }
        if (failure != null) throw failure;
    }
    // End Signify modification
    private boolean encoderInitializing = false;
    private boolean encoderStarted = false;
    private void drainEncoder() throws Exception {
        // Media3 DefaultCodec.maybeDequeueOutputBuffer uses timeoutUs=0.
        // Normal selected callbacks drain available output without waiting twice
        // per image. EOS retains the original bounded blocking drain below.
        if (drainVideoOutput(nonetSelectedOutput ? 0 : 10000))
            throw new IllegalStateException("Unexpected video EOS");
    }
    private boolean drainVideoOutput() throws Exception { return drainVideoOutput(10000); }
    private boolean drainVideoOutput(long timeoutUs) throws Exception {
        while (true) {
            int status = encoder.dequeueOutputBuffer(bufferInfo, timeoutUs);
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
            if (status == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                encoderOutputBuffers = encoder.getOutputBuffers();
            } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxerGate.format(RecordingMuxerGate.Track.VIDEO, encoder.getOutputFormat())) wakeMuxerWorkers();
            } else if (status < 0) {
                throw new IllegalStateException("Unexpected video codec output status");
            } else {
                try {
                    writeEncoded(RecordingMuxerGate.Track.VIDEO,
                            encoderOutputBuffers[status], bufferInfo);
                } finally { encoder.releaseOutputBuffer(status, false); }
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return true;
                }
            }
        }
    }

    private void drainAudio() throws Exception {
        if (drainAudioOutput()) throw new IllegalStateException("Unexpected audio EOS");
    }
    private boolean drainAudioOutput() throws Exception {
        if (audioBufferInfo == null) audioBufferInfo = new MediaCodec.BufferInfo();
        while (true) {
            int status = audioEncoder.dequeueOutputBuffer(audioBufferInfo, AUDIO_CODEC_WAIT_US);
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
            if (status == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                audioOutputBuffers = audioEncoder.getOutputBuffers();
            } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxerGate.format(RecordingMuxerGate.Track.AUDIO, audioEncoder.getOutputFormat())) wakeMuxerWorkers();
            } else if (status < 0) {
                throw new IllegalStateException("Unexpected audio codec output status");
            } else {
                try {
                    writeEncoded(RecordingMuxerGate.Track.AUDIO,
                            audioOutputBuffers[status], audioBufferInfo);
                } finally { audioEncoder.releaseOutputBuffer(status, false); }
                if ((audioBufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return true;
                }
            }
        }
    }

    private void wakeMuxerWorkers() {
        if ((nonetWithVideo && !renderThreadHandler.post(() -> flushMuxer(RecordingMuxerGate.Track.VIDEO))) ||
                (audioThreadHandler != null && !audioThreadHandler.post(() -> flushMuxer(RecordingMuxerGate.Track.AUDIO)))) {
            throw new IllegalStateException("Muxer output queue unavailable");
        }
    }

    private void flushMuxer(RecordingMuxerGate.Track track) {
        try { muxerGate.drain(track); }
        catch (Throwable error) {
            failRecording(error instanceof Exception ? (Exception) error : callbackFailure);
            if (error instanceof Error) throw (Error) error;
        }
    }

    private void writeEncoded(RecordingMuxerGate.Track track, ByteBuffer data,
                              MediaCodec.BufferInfo info) throws Exception {
        if (info.size < 0) throw new IllegalStateException("Invalid codec output size");
        if (info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return;
        if (data == null) throw new IllegalStateException("Codec output buffer unavailable");
        muxerGate.sample(track, data, info.offset, info.size, info.presentationTimeUs, info.flags);
    }

    @Override
    public void onWebRtcAudioRecordSamplesReady(JavaAudioDeviceModule.AudioSamples audioSamples) {
        receiveAudio(ByteBuffer.wrap(audioSamples.getData()), audioSamples.getAudioFormat(),
                audioSamples.getSampleRate(), audioSamples.getChannelCount());
    }

    void onAudioTrackData(ByteBuffer data, int bits, int rate, int channels, int frames) {
        if (bits != 16 || data == null || channels <= 0 || channels > 2 || frames <= 0 ||
                frames > RecordingCaptureBudget.MAX_BYTES / (channels * 2) || data.remaining() != frames * channels * 2) {
            failRecording(new IllegalStateException("Unsupported original audio callback")); return;
        }
        receiveAudio(data, android.media.AudioFormat.ENCODING_PCM_16BIT, rate, channels);
    }

    private void receiveAudio(ByteBuffer data, int format, int rate, int channels) {
        RecordingAdmission.Entry entry = callbackAdmission.enter();
        if (entry == null) return;
        RecordingCaptureBudget.Lease lease = null;
        boolean posted = false;
        try {
            if (!isRunning) return;
            if (timeline == null || audioInput == null) throw new IllegalStateException("Audio ingress unavailable");
            long now = continuousClock.getAsLong();
            int byteCount = data.remaining();
            lease = audioBudget.audio(byteCount, rate, channels);
            long presentationUs = timeline.audioTimeUs(now, format, rate, channels, byteCount);
            byte[] copy = new byte[byteCount]; data.duplicate().get(copy);
            final RecordingCaptureBudget.Lease exact = lease;
            posted = audioInput.post(() -> {
                try {
                    if (recordingFailure == null) encodeAudio(copy, rate, channels, presentationUs);
                } catch (Throwable error) {
                    failRecording(error instanceof Exception ? (Exception) error : callbackFailure);
                    if (error instanceof Error) throw (Error) error;
                } finally { exact.close(); }
            });
            if (!posted) throw new IllegalStateException("Audio queue unavailable");
        } catch (Throwable error) {
            callbackFailed(error);
            if (error instanceof Error) throw (Error) error;
        } finally {
            try { if (!posted && lease != null) lease.close(); }
            finally { entry.close(); }
        }
    }

    // Consuming audio worker only. Preserve every admitted PCM frame when the
    // codec temporarily has no input slot; a queue overflow fails explicitly.
    void encodeAudio(byte[] data, int rate, int channels, long presentationUs) throws Exception {
        if (audioEncoder == null) {
            audioEncoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
            MediaFormat format = new MediaFormat();
            format.setString(MediaFormat.KEY_MIME, "audio/mp4a-latm");
            format.setInteger(MediaFormat.KEY_CHANNEL_COUNT, channels);
            format.setInteger(MediaFormat.KEY_SAMPLE_RATE, rate);
            format.setInteger(MediaFormat.KEY_BIT_RATE, audioBitrate);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            audioEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            audioEncoder.start();
            nonetAudioCodecStarted = true;
            audioInputBuffers = audioEncoder.getInputBuffers();
            audioOutputBuffers = audioEncoder.getOutputBuffers();
        }
        int offset = 0, bytesPerFrame = channels * 2;
        while (offset < data.length) {
            if (recordingFailure != null) throw recordingFailure;
            int bufferIndex = audioEncoder.dequeueInputBuffer(AUDIO_CODEC_WAIT_US);
            if (bufferIndex < 0) { drainAudio(); continue; }
            ByteBuffer buffer = audioInputBuffers[bufferIndex];
            buffer.clear();
            int available = buffer.remaining() / bytesPerFrame * bytesPerFrame;
            if (available == 0) throw new IllegalStateException("Codec input cannot hold one PCM frame");
            int count = Math.min(available, data.length - offset);
            buffer.put(data, offset, count);
            long stamp = presentationUs + (long) (offset / bytesPerFrame) * 1000000 / rate;
            audioEncoder.queueInputBuffer(bufferIndex, 0, count, stamp, 0);
            offset += count;
            drainAudio();
        }
    }
}

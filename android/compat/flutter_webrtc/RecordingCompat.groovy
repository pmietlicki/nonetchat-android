import java.security.MessageDigest

/** Exact SDK inputs, copied/changed only under this project's generated tree. */
class NonetRecordingCompat {
    static String once(String text, String before, String after) {
        int at = text.indexOf(before)
        if (at < 0 || text.indexOf(before, at + before.length()) >= 0) {
            throw new IllegalStateException('Review WebRTC recording patch anchor')
        }
        text.substring(0, at) + after + text.substring(at + before.length())
    }

    static String between(String text, String begin, String end, String replacement) {
        int at = text.indexOf(begin)
        int last = text.indexOf(end, at + begin.length())
        if (at < 0 || last <= at || text.indexOf(begin, at + begin.length()) >= 0) {
            throw new IllegalStateException('Review WebRTC recording method boundary')
        }
        text.substring(0, at) + replacement + text.substring(last)
    }

    static Map<String, String> patch(File source, File compat) {
        def hashes = new Properties()
        new File(compat, 'source-hashes.properties').withInputStream { hashes.load(it) }
        Map<String, String> result = [:]
        hashes.each { name, digest ->
            String text = new File(source, name).getText('UTF-8').replace('\r\n', '\n')
            String actual = MessageDigest.getInstance('SHA-256')
                    .digest(text.getBytes('UTF-8')).encodeHex().toString()
            if (actual != digest) {
                throw new IllegalStateException('Review WebRTC recording source: ' + name)
            }
            result[name] = text
        }
        def snippet = { String name -> new File(compat, name).getText('UTF-8') }
        String audio = result['record/AudioFileRenderer.java']
        audio = once(audio, 'private boolean isRunning = true;', '''private volatile boolean isRunning = true;
    private volatile boolean released = false;
    private volatile boolean muxerReleased = false;
    private volatile Exception recordingFailure;
    void stopAdmission() { isRunning = false; }''')
        audio = between(audio, '    void release() {', '    private long presTime',
                snippet('AudioRelease.java.inc'))
        // A constructor failure must not leave a handler thread running.
        audio = once(audio, '''        audioThread = new HandlerThread(TAG + "AudioThread");
        audioThread.start();
        audioThreadHandler = new Handler(audioThread.getLooper());

        // Create a MediaMuxer for audio-only recording
        mediaMuxer = new MediaMuxer(outputFile, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);''',
                '''        mediaMuxer = new MediaMuxer(outputFile, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        audioThread = new HandlerThread(TAG + "AudioThread");
        try {
            audioThread.start();
            audioThreadHandler = new Handler(audioThread.getLooper());
        } catch (RuntimeException error) {
            try { mediaMuxer.release(); } catch (RuntimeException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }''')
        audio = once(audio, '''                Log.e(TAG, "Error processing audio samples", e);''',
                '''                recordingFailure = e;
                isRunning = false;
                Log.e(TAG, "Error processing audio samples", e);''')
        audio = once(audio, '''            Log.e(TAG, "Failed to create audio encoder", e);
            audioEncoder = null;''', '''            recordingFailure = e;
            isRunning = false;
            // Retain a codec whose configure/start may have partially succeeded.
            Log.e(TAG, "Failed to create audio encoder", e);''')
        result['record/AudioFileRenderer.java'] = audio
        // Keep the original SDK copyright. The complete Java class is reviewed
        // beside its pinned input; no patch is ever written to the pub cache.
        result['record/VideoFileRenderer.java'] = snippet('VideoFileRenderer.java')

        String recorder = result['record/MediaRecorderImpl.java']
        recorder = once(recorder, 'private VideoFileRenderer videoFileRenderer;',
                'private volatile VideoFileRenderer videoFileRenderer;')
        recorder = once(recorder, 'private AudioFileRenderer audioFileRenderer;',
                'private volatile AudioFileRenderer audioFileRenderer;')
        recorder = once(recorder, '''            videoFileRenderer = new VideoFileRenderer(
                    file.getAbsolutePath(),
                    EglUtils.getRootEglBaseContext(),
                    audioInterceptor != null);''', '''            videoFileRenderer = new VideoFileRenderer();
            videoFileRenderer.initialize(file.getAbsolutePath(), EglUtils.getRootEglBaseContext(), audioInterceptor != null);''')
        recorder = between(recorder,
                '    private final ExecutorService releaseExecutor',
                '    private static final String TAG', snippet('RecorderStop.java.inc'))
        result['record/MediaRecorderImpl.java'] = recorder

        result['GetUserMediaImpl.java'] = between(result['GetUserMediaImpl.java'],
                '    void startRecordingToFile(', '    public void reStartCamera(',
                snippet('IndexedRecording.java.inc'))
        result['GetUserMediaImpl.java'] = once(result['GetUserMediaImpl.java'],
                'private final SparseArray<MediaRecorderImpl> mediaRecorders = new SparseArray<>();',
                'private final com.cloudwebrtc.webrtc.record.RecordingRegistry<MediaRecorderImpl> mediaRecorders = new com.cloudwebrtc.webrtc.record.RecordingRegistry<>();')
        result['MethodCallHandlerImpl.java'] = between(result['MethodCallHandlerImpl.java'],
                '      case "stopRecordToFile":', '      case "captureFrame":',
                snippet('StopRecord.java.inc'))
        result['MethodCallHandlerImpl.java'] = once(result['MethodCallHandlerImpl.java'],
                'getUserMediaImpl.startRecordingToFile(path, recorderId, videoTrack, audioChannel);',
                'getUserMediaImpl.startRecordingToFile(path, recorderId, videoTrack, audioChannel, call.argument("nonetToken"));')

        String intercept = result['record/AudioSamplesInterceptor.java']
        intercept = between(intercept, '    @Override\n    public void onWebRtcAudioRecordSamplesReady(',
                '    public void attachCallback(', '''    @Override
    public void onWebRtcAudioRecordSamplesReady(AudioSamples audioSamples) {
        final java.util.List<SamplesReadyCallback> snapshot;
        synchronized (this) { snapshot = new java.util.ArrayList<>(callbacks.values()); }
        // No callback executes under the registration lock. A detached late
        // snapshot is fenced by its own retired renderer.
        for (SamplesReadyCallback callback : snapshot) {
            callback.onWebRtcAudioRecordSamplesReady(audioSamples);
        }
    }

''')
        intercept = once(intercept, 'public void attachCallback(', 'public synchronized void attachCallback(')
        intercept = once(intercept, 'public void detachCallback(', 'public synchronized void detachCallback(')
        result['record/AudioSamplesInterceptor.java'] = intercept
        String output = result['record/OutputAudioSamplesInterceptor.java']
        output = once(output, 'public void attachCallback(', 'public synchronized void attachCallback(')
        output = once(output, 'public void detachCallback(', 'public synchronized void detachCallback(')
        result['record/OutputAudioSamplesInterceptor.java'] = output
        result['record/RecordingCloseGate.java'] = snippet('RecordingCloseGate.java')
        result['record/RecordingRegistry.java'] = snippet('RecordingRegistry.java')
        result['record/RecordingAdmission.java'] = snippet('RecordingAdmission.java')
        result['record/RecordingCleanupQueue.java'] = snippet('RecordingCleanupQueue.java')
        result['record/RecordingFrameOwner.java'] = snippet('RecordingFrameOwner.java')
        result['record/RecordingAvTimeline.java'] = snippet('RecordingAvTimeline.java')
        result['record/RecordingCaptureBudget.java'] = snippet('RecordingCaptureBudget.java')
        result['record/RecordingMuxerGate.java'] = snippet('RecordingMuxerGate.java')
        result['record/RecordingCodecEnd.java'] = snippet('RecordingCodecEnd.java')
        ['RecordingMuxer', 'PlatformRecordingMuxer', 'ReceivedRecordRenderer',
         'OriginalReceivedSource'].each { name ->
            result['record/' + name + '.java'] = snippet(name + '.java')
        }
        result['NonetReceivedSources.java'] = snippet('NonetReceivedSources.java')
        // Literal edits are separately pinned to the exact preceding shim.
        // No patch is ever applied to the SDK or Dart package in the pub cache.
        def received = new groovy.json.JsonSlurper().parse(new File(compat, 'received-source-patch.json'))
        if (received.format != 1) throw new IllegalStateException('Review received source patch format')
        received.files.each { name, patch ->
            def sha = { String text -> MessageDigest.getInstance('SHA-256')
                    .digest(text.getBytes('UTF-8')).encodeHex().toString() }
            String text = result[name]
            if (text == null || sha(text) != patch.baseSha256) {
                throw new IllegalStateException('Review received source base: ' + name)
            }
            patch.edits.each { edit -> text = once(text, edit.before, edit.after) }
            if (sha(text) != patch.resultSha256) {
                throw new IllegalStateException('Review received source result: ' + name)
            }
            result[name] = text
        }
        return result
    }
}

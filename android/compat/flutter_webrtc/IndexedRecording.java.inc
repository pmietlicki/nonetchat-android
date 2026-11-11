    void startRecordingToFile(
            String path, Integer id, @Nullable VideoTrack videoTrack,
            @Nullable AudioChannel audioChannel, @Nullable String purpose)
            throws Exception {
        AudioSamplesInterceptor interceptor = null;
        if (audioChannel == AudioChannel.INPUT) {
            interceptor = inputSamplesInterceptor;
        } else if (audioChannel == AudioChannel.OUTPUT) {
            if (outputSamplesInterceptor == null) {
                outputSamplesInterceptor = new OutputAudioSamplesInterceptor(audioDeviceModule);
            }
            interceptor = outputSamplesInterceptor;
        }
        final MediaRecorderImpl recorder;
        recorder = new MediaRecorderImpl(id, videoTrack, interceptor);
        // Register before an acquisition can partially succeed and throw.
        mediaRecorders.insert(id, purpose, recorder);
        recorder.startRecording(new File(path));
    }

    void stopRecording(Integer id, String albumName, @Nullable String purpose,
            com.cloudwebrtc.webrtc.record.RecordingCloseGate.Completion completion) {
        final com.cloudwebrtc.webrtc.record.RecordingRegistry.Entry<MediaRecorderImpl> entry =
                mediaRecorders.find(id, purpose);
        if (entry == null) {
            // An already closed/never acquired exact identifier is idempotent.
            completion.complete(null, true);
            return;
        }
        entry.value.stopRecording((error, released) -> {
            if (released) mediaRecorders.remove(entry);
            completion.complete(error, released);
        });
    }

    String nonetRecordingError(Integer id, @Nullable String purpose) {
        com.cloudwebrtc.webrtc.record.RecordingRegistry.Entry<MediaRecorderImpl> entry =
                mediaRecorders.find(id, purpose);
        return entry == null ? null : entry.value.recordingError();
    }

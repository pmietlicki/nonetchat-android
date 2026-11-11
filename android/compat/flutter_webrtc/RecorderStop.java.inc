    private boolean interceptorDetached = false;
    private boolean videoDetached = false;
    private Exception videoDetachFailure;
    private final RecordingCloseGate closeGate = new RecordingCloseGate(new RecordingCloseGate.Attempt() {
        @Override
        public void close() throws Exception {
            Exception failure = null;
            if (!interceptorDetached) {
                try {
                    if (audioInterceptor != null) audioInterceptor.detachCallback(id);
                    interceptorDetached = true;
                } catch (Exception error) {
                    failure = error;
                }
            }
            if (videoTrack != null && videoFileRenderer != null) {
                try {
                    if (!videoDetached) {
                        // VideoTrack removes its Java map entry before JNI.
                        // A failed JNI removal cannot be retried as a no-op proof.
                        if (videoDetachFailure != null) throw videoDetachFailure;
                        try { videoTrack.removeSink(videoFileRenderer); }
                        catch (Exception error) { videoDetachFailure = error; throw error; }
                        videoDetached = true;
                    }
                    videoFileRenderer.release();
                } catch (Exception error) {
                    if (failure == null) failure = error;
                }
            }
            if (videoFileRenderer != null && videoFileRenderer.resourcesReleased()) {
                videoFileRenderer = null;
            }
            if (audioFileRenderer != null) {
                try {
                    audioFileRenderer.release();
                } catch (Exception error) {
                    if (failure == null) failure = error;
                }
                if (audioFileRenderer.resourcesReleased()) audioFileRenderer = null;
            }
            if (failure != null) throw failure;
        }

        @Override
        public boolean released() {
            return interceptorDetached && videoFileRenderer == null && audioFileRenderer == null;
        }
    });

    public void stopRecording(RecordingCloseGate.Completion completion) {
        isRunning = false;
        VideoFileRenderer video = videoFileRenderer;
        if (video != null) video.stopAdmission();
        AudioFileRenderer renderer = audioFileRenderer;
        if (renderer != null) renderer.stopAdmission();
        closeGate.close(completion);
    }

    public String recordingError() {
        VideoFileRenderer video = videoFileRenderer;
        if (video != null) return video.recordingError();
        AudioFileRenderer renderer = audioFileRenderer;
        return renderer == null ? null : renderer.recordingError();
    }

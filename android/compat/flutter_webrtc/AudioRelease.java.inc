    /** Runs on RecordingCloseGate's worker, never the Flutter/UI thread. */
    void release() throws Exception {
        if (released) return;
        isRunning = false;
        final Exception[] failure = new Exception[1];
        if (audioEncoder != null || !muxerReleased) {
            final CountDownLatch completed = new CountDownLatch(1);
            if (!audioThreadHandler.post(() -> {
                try {
                    if (audioEncoder != null && audioEncoderStarted) {
                        try {
                            int input = audioEncoder.dequeueInputBuffer(10000);
                            if (input >= 0) {
                                audioEncoder.queueInputBuffer(input, 0, 0, presTime,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            }
                            drainAudio();
                            audioEncoder.stop();
                            audioEncoderStarted = false;
                        } catch (Exception error) {
                            failure[0] = error;
                        }
                    }
                    if (audioEncoder != null) {
                        try {
                            audioEncoder.release();
                            audioEncoder = null;
                            audioEncoderStarted = false;
                        } catch (Exception error) {
                            if (failure[0] == null) failure[0] = error;
                        }
                    }
                    if (!muxerReleased) {
                        if (muxerStarted) {
                            try {
                                mediaMuxer.stop();
                                muxerStarted = false;
                            } catch (Exception error) {
                                if (failure[0] == null) failure[0] = error;
                            }
                        }
                        try {
                            mediaMuxer.release();
                            muxerReleased = true;
                            muxerStarted = false;
                        } catch (Exception error) {
                            if (failure[0] == null) failure[0] = error;
                        }
                    }
                } finally {
                    completed.countDown();
                }
            })) {
                throw new IllegalStateException("Recording cleanup queue unavailable");
            }
            // No guessed timeout and no "proceed anyway". UI stays responsive;
            // the owner/indicator remain until this actual native work finishes.
            completed.await();
        }
        if (audioEncoder == null && muxerReleased) {
            audioThread.quit();
            audioThread.join();
            released = true;
        }
        if (failure[0] != null) throw failure[0];
        if (recordingFailure != null) throw recordingFailure;
    }

    boolean resourcesReleased() { return released; }

    String recordingError() {
        return recordingFailure == null ? null : recordingFailure.getClass().getSimpleName();
    }

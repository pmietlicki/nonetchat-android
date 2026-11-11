package com.cloudwebrtc.webrtc.record;

/** Original worker owns EOS until the codec positively ends its output. */
public final class RecordingCodecEnd {
    @FunctionalInterface public interface Signal { void run() throws Exception; }
    @FunctionalInterface public interface Drain { boolean run() throws Exception; }
    private boolean attempted, inputEnded, outputEnded;
    private Exception failure;

    public void finish(Signal signal, Drain drain) throws Exception {
        if (outputEnded) return;
        if (failure != null) throw failure;
        if (!attempted) {
            attempted = true;
            try { signal.run(); inputEnded = true; }
            catch (Exception error) { failure = error; throw error; }
        }
        if (!inputEnded) throw new IllegalStateException("Codec input EOS unconfirmed");
        while (!outputEnded) {
            // No elapsed timeout or empty-buffer timestamp can prove EOS.
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Codec drain interrupted");
            try { outputEnded = drain.run(); }
            catch (Exception error) { failure = error; throw error; }
        }
    }

    public boolean ended() { return outputEnded; }
}

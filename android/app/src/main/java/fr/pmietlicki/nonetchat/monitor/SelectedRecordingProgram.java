package fr.pmietlicki.nonetchat.monitor;

import com.cloudwebrtc.webrtc.NonetReceivedSources;
import com.cloudwebrtc.webrtc.record.OriginalReceivedSource;
import com.cloudwebrtc.webrtc.record.ReceivedRecordRenderer;
import com.cloudwebrtc.webrtc.record.RecordingAdmission;
import com.cloudwebrtc.webrtc.record.RecordingCloseGate;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.webrtc.AudioTrackSink;
import org.webrtc.EglBase;
import org.webrtc.VideoSink;

/** Prototype: one already-authorized local intent, never a network command. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public final class SelectedRecordingProgram {
    public interface Authority {
        boolean current();
        // Always complete on the actual platform thread, even after revocation.
        // Revocation returns false; it never drops this native continuation.
        void confirm(Consumer<Boolean> completed);
    }
    public interface Sources {
        NonetReceivedSources.Borrowed borrow(OriginalReceivedSource.Retirement retirement);
    }
    public interface Files {
        RecordingOwnedFile borrow() throws Exception;
    }
    public static final class State {
        public final boolean started, active, released, finalized, closing;
        public final long bytes;
        public final String failure, completion;
        State(boolean started, boolean active, boolean released, boolean finalized, long bytes,
              String failure, String completion, boolean closing) {
            this.started=started;this.active=active;this.released=released;this.finalized=finalized;
            this.bytes=bytes;this.failure=failure;this.completion=completion;this.closing=closing;
        }
    }

    private final Authority authority;
    private final String path;
    private final long budget;
    private final boolean video;
    private final EglBase.Context egl;
    private final RecordingAdmission startup = new RecordingAdmission();
    private final RecordingAdmission.Entry startupEntry = startup.enter();
    private final AtomicBoolean startupEnded = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean invalid = new AtomicBoolean();
    // 0 indexed, 1 synchronous loans, 2 queued preparation, 3 actual worker, 4 cancelled.
    private final AtomicInteger preparationPhase = new AtomicInteger();
    private final ExecutorService preparation = Executors.newSingleThreadExecutor();
    private final CompletableFuture<State> opening = new CompletableFuture<>();
    private final RecordingCloseGate closing;
    private volatile NonetReceivedSources.Borrowed source;
    private volatile RecordingOwnedFile file;
    private volatile ReceivedRecordRenderer renderer;
    private volatile Media3RecordingMuxer muxer;
    private volatile State terminal;
    private volatile Exception firstFailure;
    private volatile boolean started;
    private volatile long bytes;
    private volatile String completion;
    // Startup's admitted entry serializes attach against close; only the close
    // gate removes sinks. Attempt bits survive every retry and no-op SDK map.
    private AudioTrackSink audioSink;
    private VideoSink videoSink;
    private boolean audioAddAttempted, videoAddAttempted, audioAttached, videoAttached;
    private boolean audioRemoveAttempted, videoRemoveAttempted, audioRemoved, videoRemoved;
    private boolean sinkUncertain;

    public SelectedRecordingProgram(Authority authority,String path,long budget,
                                    boolean video,EglBase.Context egl) {
        if(authority==null||path==null||budget<=0||budget>RecordingFragmentChannel.MAX_FILE_BYTES)
            throw new IllegalArgumentException("Missing original recording intent");
        this.authority=authority;this.path=path;this.budget=budget;this.video=video;this.egl=egl;
        closing=new RecordingCloseGate(new RecordingCloseGate.Attempt(){
            @Override public void close() throws Exception {closeOriginals();}
            @Override public boolean released(){return terminal!=null&&terminal.released;}
        });
    }

    /** Caller indexes this object before invoking its synchronous native loans. */
    public CompletableFuture<State> acquireAndStart(Sources sources,Files files) {
        if(!preparationPhase.compareAndSet(0,1))return opening;
        try {
            if(startupEnded.get()||source!=null||file!=null||!permitted())
                throw new IllegalStateException("Recording acquisition retired");
            source=sources.borrow(()->retire(true));
            if(!permitted())throw new IllegalStateException("Original received source retired");
            file=files.borrow(); // Native duplicate exists before returning to IPC.
            if(!permitted())throw new IllegalStateException("Recording intent retired");
            if(!preparationPhase.compareAndSet(1,2))throw new IllegalStateException("Recording startup state lost");
            preparation.execute(this::prepareOriginals);
        } catch(Throwable error) {
            fail(error);
            // Executor creation can fail after accepting the exact Runnable.
            // Cancel its still-unclaimed body, or let its real owner drain.
            if(preparationPhase.compareAndSet(1,4)||preparationPhase.compareAndSet(2,4))endStartup();
            retire(true);
        }
        return opening;
    }

    private boolean permitted() {
        try {
            NonetReceivedSources.Borrowed original=source;
            return !stopped.get()&&authority.current()&&(original==null||original.current());
        } catch(Throwable error) {fail(error);return false;}
    }
    private void requireCurrent() {
        if(!permitted())throw new IllegalStateException("Original recording purpose retired");
    }
    private void endStartup() {if(startupEnded.compareAndSet(false,true))startupEntry.close();}
    private void fail(Throwable error) {
        invalid.set(true);
        synchronized(this){if(firstFailure==null)firstFailure=error instanceof Exception
            ?(Exception)error:new IllegalStateException("Recording native task failed",error);}
    }

    private void prepareOriginals() {
        if(!preparationPhase.compareAndSet(2,3))return;
        try {
            requireCurrent();final RecordingOwnedFile physical=file;physical.prepare(path);requireCurrent();
            RecordingFragmentChannel.Physical observed=new RecordingFragmentChannel.Physical(){
                @Override public long position() throws java.io.IOException{return physical.position();}
                @Override public long size() throws java.io.IOException{return physical.size();}
                @Override public int append(ByteBuffer input) throws java.io.IOException {
                    int count=physical.append(input);bytes=Math.addExact(bytes,count);return count;
                }
                @Override public int patch(long offset,ByteBuffer input) throws java.io.IOException {
                    return physical.patch(offset,input);
                }
            };
            muxer=new Media3RecordingMuxer(observed,budget,video,()->{
                Media3RecordingMuxer original=muxer;
                if(original==null)throw new IllegalStateException("Original recording muxer missing");
                String normal=original.completion();
                if(!"byteLimit".equals(normal)&&!"durationLimit".equals(normal))
                    throw new IllegalStateException("Original recording limit missing");
                completion=normal;retire(false);
            });
            renderer=new ReceivedRecordRenderer();renderer.initialize(muxer,egl,video,()->{
                completion="durationLimit";retire(false);
            });requireCurrent();
            // The continuation owns startupEntry through the final native add.
            authority.confirm(this::attachOriginals);
        } catch(Throwable error) {fail(error);endStartup();retire(true);}
    }

    private void attachOriginals(boolean confirmed) {
        try {
            if(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper()||!confirmed)
                throw new IllegalStateException("Recording platform confirmation unavailable");
            requireCurrent();
            final ReceivedRecordRenderer exact=renderer;
            final NonetReceivedSources.Borrowed original=source;
            audioSink=(data,bits,rate,channels,frames,remoteTime)->{
                if(!permitted()){if(!stopped.get())retire(true);return;}
                exact.onData(data,bits,rate,channels,frames,remoteTime);
            };
            audioAddAttempted=true;
            try {original.audio().addSink(audioSink);audioAttached=true;}
            catch(Throwable error){sinkUncertain=true;throw error;}
            requireCurrent();
            if(video){
                videoSink=frame->{if(!permitted()){if(!stopped.get())retire(true);return;}exact.onFrame(frame);};
                videoAddAttempted=true;
                try {original.video().addSink(videoSink);videoAttached=true;}
                catch(Throwable error){sinkUncertain=true;throw error;}
            }
            requireCurrent();
            if(exact.recordingError()!=null)throw new IllegalStateException("Received encoder unavailable");
            started=true;opening.complete(state());
        } catch(Throwable error){fail(error);retire(true);}
        finally{endStartup();}
    }

    /** Revocation closes ingress before waiting for any platform/codec barrier. */
    public void retire(boolean cancel) {
        if(cancel)invalid.set(true);
        if(!stopped.compareAndSet(false,true))return;
        startup.retire();
        // Only an unclaimed startup can retire without its original continuation.
        // Synchronous source/file loans keep the barrier until their return.
        if(preparationPhase.compareAndSet(0,4)||preparationPhase.compareAndSet(2,4))endStartup();
        ReceivedRecordRenderer exact=renderer;if(exact!=null)exact.stopAdmission();
        closing.close((error,released)->settled(error));
    }
    public CompletableFuture<State> stop() {
        retire(false);
        CompletableFuture<State> result=new CompletableFuture<>();
        closing.close((error,released)->{settled(error);result.complete(state());});
        return result;
    }
    private void settled(Exception error) {
        if(error!=null)fail(error);
        if(!opening.isDone())opening.complete(state());
    }
    public State state() {
        State done=terminal;if(done!=null)return done;
        ReceivedRecordRenderer exact=renderer;
        if(exact!=null&&exact.recordingError()!=null)retire(true);
        return new State(started,started&&!stopped.get(),false,false,bytes,
            invalid.get()?"unavailable":null,null,started&&stopped.get()&&!invalid.get()&&
            ("byteLimit".equals(completion)||"durationLimit".equals(completion)));
    }

    Exception recordingFailure() { return firstFailure; }
    private void closeOriginals() throws Exception {
        try {
            startup.retire();startup.drain();
            final NonetReceivedSources.Borrowed original=source;
            if(audioAttached&&!audioRemoved){
                if(audioRemoveAttempted)sinkUncertain=true;
                else{
                    audioRemoveAttempted=true;
                    try {original.audio().removeSink(audioSink);audioRemoved=true;}
                    catch(Throwable error){sinkUncertain=true;fail(error);}
                }
            }
            if(videoAttached&&!videoRemoved){
                if(videoRemoveAttempted)sinkUncertain=true;
                else{
                    videoRemoveAttempted=true;
                    try {original.video().removeSink(videoSink);videoRemoved=true;}
                    catch(Throwable error){sinkUncertain=true;fail(error);}
                }
            }
            final ReceivedRecordRenderer exact=renderer;
            if(exact!=null){
                if(exact.recordingFailure()!=null)fail(exact.recordingFailure());
                try {exact.release();}catch(Throwable error){if(exact.recordingFailure()!=null)fail(exact.recordingFailure());fail(error);}
                if(!exact.resourcesReleased())throw new IllegalStateException("Original received encoder remains owned");
            }
            if(sinkUncertain||(audioAddAttempted&&!audioRemoved)||(videoAddAttempted&&!videoRemoved))
                throw new IllegalStateException("Original received sink remains owned");
            boolean finalized=!invalid.get()&&muxer!=null&&muxer.validPrefix();
            if(finalized && completion==null) {
                try { muxer.validateInputSummary(exact.inputSummary()); }
                catch(Exception error) { fail(error); finalized=false; }
            }
            final RecordingOwnedFile physical=file;
            if(physical!=null){
                RecordingOwnedFile.Closed closed=physical.finish(finalized);bytes=closed.bytes;
                if(!closed.released)throw new IllegalStateException("Original recording file closure uncertain");
                finalized=finalized&&closed.valid;file=null;
            }else finalized=false;
            if(original!=null){original.released();source=null;}
            renderer=null;muxer=null;preparation.shutdown();
            terminal=new State(started,false,true,finalized,bytes,
                invalid.get()?"unavailable":null,finalized?completion:null,false);
        } catch(Throwable error){fail(error);throw error instanceof Exception?(Exception)error
            :new IllegalStateException("Original recording cleanup failed",error);}
    }
}

package fr.pmietlicki.nonetchat.monitor;

import android.content.Context;
import android.os.Looper;
import android.view.Surface;
import androidx.media3.common.util.UnstableApi;
import com.cloudwebrtc.webrtc.record.RecordingAdmission;
import com.cloudwebrtc.webrtc.record.RecordingCloseGate;
import io.flutter.view.TextureRegistry;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** One manual playback of an independently inspected original closed file.
 * The enclosing bridge indexes this owner before begin, retains it after detach
 * and retires it on native lifecycle/policy changes. All player/texture calls
 * use Flutter's platform looper; all file IO and drains use consuming workers.
 */
@UnstableApi
public final class RecordingPreviewSession {
    public interface Platform {
        boolean isCurrentThread();
        boolean current();
        boolean post(Runnable task);
    }
    public interface Loan { RecordingOwnedFile borrow() throws Exception; }
    private interface Task<T> { T run() throws Exception; }
    public static final class State {
        public final boolean released,failed;
        public final RecordingPreviewPlayer.State playback;
        public final RecordingMediaInspection.Result media;
        public final long textureId;
        public final String sha256;
        State(boolean released,boolean failed,RecordingPreviewPlayer.State playback,
              RecordingMediaInspection.Result media,long textureId,String sha256) {
            this.released=released;this.failed=failed;this.playback=playback;
            this.media=media;this.textureId=textureId;this.sha256=sha256;
        }
    }
    private final Context context;
    private final TextureRegistry registry;
    private final Platform platform;
    private final String path,nonce;
    private final long bytes;
    private final long catalogDurationMs;
    private final boolean video;
    private final byte[] expectedHash;
    private final AtomicBoolean retired=new AtomicBoolean(),failed=new AtomicBoolean(),ended=new AtomicBoolean();
    private final AtomicInteger phase=new AtomicInteger();
    private final RecordingAdmission startup=new RecordingAdmission();
    private final RecordingAdmission.Entry entry=startup.enter();
    private final ExecutorService preparation=Executors.newSingleThreadExecutor();
    private final CompletableFuture<State> opening=new CompletableFuture<>();
    private final RecordingCloseGate closing;
    private volatile RecordingOwnedFile file;
    private volatile RecordingOwnedDataSource inspectionSource;
    private volatile RecordingMediaReader reader;
    private volatile RecordingMediaInspection.Result media;
    private volatile RecordingPreviewDataSources sources;
    private volatile RecordingPreviewPlayer player;
    private volatile RecordingPreviewTexture texture;
    private volatile State terminal;
    private volatile long textureId=-1;
    private volatile String verifiedHash;

    public RecordingPreviewSession(Context context,TextureRegistry registry,Platform platform,
            String path,String nonce,long bytes,long durationMs,boolean video,byte[] expectedHash) {
        if(context==null||registry==null||platform==null||path==null||nonce==null||
            !nonce.matches("[A-Za-z0-9_-]{24}")||bytes<=0||bytes>RecordingFragmentChannel.MAX_FILE_BYTES||
            durationMs<=0||durationMs>RecordingFragmentTimeline.MAX_DURATION_US/1000||expectedHash==null||expectedHash.length!=32)
            throw new IllegalArgumentException("Missing original closed preview intent");
        this.context=context;this.registry=registry;this.platform=platform;this.path=path;
        this.nonce=nonce;this.bytes=bytes;catalogDurationMs=durationMs;this.video=video;this.expectedHash=expectedHash.clone();
        closing=new RecordingCloseGate(new RecordingCloseGate.Attempt() {
            public void close() throws Exception { closeOriginals(); }
            public boolean released() { return terminal!=null&&terminal.released; }
        });
    }
    private boolean current() { return !retired.get()&&!failed.get(); }
    private void permitted() throws IOException {
        if(!current())throw new IOException("Original recording preview retired");
    }
    private void endStartup() { if(ended.compareAndSet(false,true))entry.close(); }
    private void fail() { failed.set(true);retire(); }
    private void originalPlatform() throws IOException {
        if(!platform.isCurrentThread())throw new IOException("Original Flutter platform thread required");
        if(!platform.current()){retire();throw new IOException("Original foreground preview retired");}
        permitted();
    }
    private <T> CompletableFuture<T> post(Task<T> task) {
        CompletableFuture<T> result=new CompletableFuture<>();
        AtomicBoolean claimed=new AtomicBoolean();
        Runnable action=()->{
            if(!claimed.compareAndSet(false,true))return;
            try {
                if(!platform.isCurrentThread())throw new IOException("Preview platform dispatch changed");
                result.complete(task.run());
            }catch(Throwable error){result.completeExceptionally(error);}
        };
        try {
            if(platform.isCurrentThread())action.run();
            else if(!platform.post(action))throw new IOException("Preview platform dispatch unavailable");
        }catch(Throwable error){
            // An accepted-then-throwing dispatcher cannot later acquire natives.
            if(claimed.compareAndSet(false,true))result.completeExceptionally(error);
        }
        return result;
    }
    public CompletableFuture<State> begin(Loan loan) {
        if(!phase.compareAndSet(0,1))return opening;
        try {
            originalPlatform();file=loan.borrow();permitted();
            if(!phase.compareAndSet(1,2))throw new IOException("Preview preparation retired");
            preparation.execute(this::prepareOriginal);
        }catch(Throwable error){
            failed.set(true);
            if(phase.compareAndSet(1,4)||phase.compareAndSet(2,4))endStartup();
            retire();
        }
        return opening;
    }
    private void prepareOriginal() {
        if(!phase.compareAndSet(2,3))return;
        try {
            permitted();file.prepare(path);permitted();
            byte[] before=RecordingFileHash.digest(file,bytes,this::current);
            if(!MessageDigest.isEqual(before,expectedHash))throw new IOException("Original preview hash changed");
            inspectionSource=new RecordingOwnedDataSource(file,bytes,this::current);
            reader=new RecordingMediaReader(inspectionSource);reader.prepare();permitted();
            media=RecordingMediaInspection.inspect(bytes,video,reader,this::current);
            if((media.durationUs-1)/1000+1!=catalogDurationMs)
                throw new IOException("Original preview catalogue timeline changed");
            byte[] after=RecordingFileHash.digest(file,bytes,this::current);
            if(!MessageDigest.isEqual(before,after))throw new IOException("Preview changed during inspection");
            verifiedHash=String.format(java.util.Locale.ROOT,"%064x",new java.math.BigInteger(1,after));
            finishInspection();permitted();
            post(()->{preparePlayer();return null;}).whenComplete((unused,error)->{
                endStartup();
                if(error!=null)fail();
            });
        }catch(Throwable error){failed.set(true);endStartup();retire();}
    }
    private void finishInspection() throws Exception {
        RecordingOwnedDataSource exactSource=inspectionSource;
        if(exactSource!=null)exactSource.close();
        RecordingMediaReader exact=reader;
        if(exact!=null){exact.finish();if(!exact.closed())throw new IOException("Original preview extractor remains owned");reader=null;}
        if(exactSource!=null){exactSource.drain();inspectionSource=null;}
    }
    private void preparePlayer() throws Exception {
        originalPlatform();
        Surface surface=null;
        if(video){
            texture=new RecordingPreviewTexture(registry,()->{
                // Like official TextureVideoPlayer.onSurfaceCleanup, clear on
                // this very platform callback, before Flutter destroys it.
                retired.set(true);
                try {if(player!=null)player.detachSurface();}
                catch(Throwable error){failed.set(true);}
                finally {retire();}
            });
            surface=texture.prepare(media.width,media.height);textureId=texture.id();
        }
        originalPlatform();sources=new RecordingPreviewDataSources(file,bytes,nonce,this::current);
        player=new RecordingPreviewPlayer(context,Looper.getMainLooper(),sources,media,video,this::current);
        originalPlatform();player.prepare(surface).whenComplete((value,error)->{
            if(error!=null)fail();
            else if(current())opening.complete(state());
        });
    }
    public State state() {
        State done=terminal;if(done!=null)return done;
        RecordingPreviewPlayer exact=player;
        RecordingPreviewPlayer.State playback=exact==null?null:exact.cached();
        return new State(false,failed.get()||(playback!=null&&playback.failed),
            current()?playback:null,current()?media:null,textureId,current()?verifiedHash:null);
    }
    public State poll() throws Exception {
        originalPlatform();if(player==null)throw new IOException("Preview still preparing");
        player.poll();State value=state();if(value.failed)fail();return value;
    }
    public State play() throws Exception {originalPlatform();player.play();return state();}
    public State pause() throws Exception {originalPlatform();player.pause();return state();}
    public CompletableFuture<State> seek(long positionUs) throws Exception {
        originalPlatform();return player.seek(positionUs).thenApply(unused->state());
    }
    public CompletableFuture<State> setRate(int percent) throws Exception {
        originalPlatform();return player.setRate(percent).thenApply(unused->state());
    }
    public void retire() {
        retired.set(true);startup.retire();
        if(phase.compareAndSet(0,4)||phase.compareAndSet(2,4))endStartup();
        RecordingOwnedDataSource exact=inspectionSource;if(exact!=null)exact.close();
        RecordingPreviewDataSources bytes=sources;if(bytes!=null)bytes.retire();
        closing.close((error,released)->settled(error));
    }
    private void settled(Exception error) {if(error!=null)failed.set(true);opening.complete(state());}
    public CompletableFuture<State> stop() {
        retire();CompletableFuture<State> answer=new CompletableFuture<>();
        closing.close((error,released)->{settled(error);answer.complete(state());});return answer;
    }
    private void closeOriginals() throws Exception {
        startup.retire();startup.drain();finishInspection();
        // Startup has drained: a rejected/fenced platform task can never
        // publish a late player or texture. Do not require a dead platform
        // merely to close an original file when neither native was acquired.
        if(player!=null)post(()->{
            RecordingPreviewPlayer exact=player;
            if(exact!=null){exact.release();if(!exact.released())throw new IOException("Original preview player remains owned");player=null;}
            return null;
        }).get();
        RecordingPreviewDataSources exact=sources;if(exact!=null){exact.drain();sources=null;}
        if(texture!=null)post(()->{
            RecordingPreviewTexture image=texture;
            if(image!=null){image.release();if(!image.released())throw new IOException("Original preview texture remains owned");texture=null;}
            return null;
        }).get();
        RecordingOwnedFile physical=file;
        if(physical!=null){
            RecordingOwnedFile.Closed closed=physical.finish(true);
            if(!closed.released)throw new IOException("Original preview file remains owned");
            file=null;
        }
        preparation.shutdown();terminal=new State(true,failed.get(),null,null,-1,null);
    }
}

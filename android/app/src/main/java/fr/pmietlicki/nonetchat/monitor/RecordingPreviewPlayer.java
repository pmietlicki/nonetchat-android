package fr.pmietlicki.nonetchat.monitor;

import android.content.Context;
import android.os.Looper;
import android.view.Surface;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/** Calls the standard Media3 player on one owned application looper. No codec,
 * extraction, file opening, texture allocation or capture is implemented here.
 * The enclosing owner keeps its file through release and data-source drain. */
@UnstableApi
public final class RecordingPreviewPlayer {
    public static final class State {
        public final boolean ready,playing,completed,failed,imageReady;
        public final long positionUs,durationUs,seekLimitUs;
        public final int ratePercent;
        State(boolean ready,boolean playing,boolean completed,boolean failed,boolean imageReady,
              long positionUs,long durationUs,long seekLimitUs,int ratePercent) {
            this.ready=ready;this.playing=playing;this.completed=completed;this.failed=failed;this.imageReady=imageReady;
            this.positionUs=positionUs;this.durationUs=durationUs;this.seekLimitUs=seekLimitUs;
            this.ratePercent=ratePercent;
        }
    }
    private final Context context;
    private final Looper looper;
    private final RecordingPreviewDataSources source;
    private final RecordingMediaInspection.Result inspected;
    private final boolean video;
    private final BooleanSupplier current;
    private final RecordingPreviewRenderers renderers;
    private final CompletableFuture<State> opening=new CompletableFuture<>();
    private ExoPlayer player;
    private boolean attempted,releaseAttempted,released,failed,releaseError,imageReady,failureQuiesced;
    private CompletableFuture<State> pendingControl;
    private volatile State cached;
    public RecordingPreviewPlayer(Context context,Looper looper,RecordingPreviewDataSources source,
            RecordingMediaInspection.Result inspected,boolean video,BooleanSupplier current) {
        if(context==null||looper==null||source==null||inspected==null||current==null)
            throw new IllegalArgumentException("Missing original native preview");
        this.context=context;this.looper=looper;this.source=source;this.inspected=inspected;this.video=video;this.current=current;
        renderers=new RecordingPreviewRenderers(new DefaultRenderersFactory(context));
        cached=new State(false,false,false,false,false,0,inspected.durationUs,0,100);
    }
    private void thread(){if(Looper.myLooper()!=looper)throw new IllegalStateException("Preview player requires its original looper");}
    private void permitted()throws IOException {
        thread();if(releaseAttempted||!current.getAsBoolean())throw new IOException("Original preview purpose retired");
    }
    /** Returns after kickoff; Stop must never wait for the asynchronous READY. */
    public CompletableFuture<State> prepare(Surface surface) {
        thread();if(attempted)return opening;attempted=true;
        try {
            permitted();if(video&&surface==null)throw new IOException("Original preview surface unavailable");
            player=new ExoPlayer.Builder(context,renderers).setLooper(looper).build();
            player.addListener(new Player.Listener(){
                @Override public void onPlaybackStateChanged(int state){update();}
                @Override public void onIsPlayingChanged(boolean playing){update();}
                @Override public void onPlaybackParametersChanged(PlaybackParameters parameters){update();}
                @Override public void onPositionDiscontinuity(Player.PositionInfo old,Player.PositionInfo next,int reason){update();}
                @Override public void onVideoSizeChanged(VideoSize size){
                    if(video&&(size.width!=0||size.height!=0)&&(size.width!=inspected.width||size.height!=inspected.height)){fail();return;}update();
                }
                @Override public void onRenderedFirstFrame(){imageReady=true;update();}
                @Override public void onPlayerError(PlaybackException error){if(releaseAttempted)releaseError=true;fail();}
            });
            if(video)player.setVideoSurface(surface);
            player.setPlayWhenReady(false);
            player.setMediaSource(new ProgressiveMediaSource.Factory(source).createMediaSource(
                new MediaItem.Builder().setUri(source.uri()).setMimeType(video?"video/mp4":"audio/mp4").build()));
            permitted();player.prepare();update();
        }catch(Exception error){fail();}
        return opening;
    }
    private void fail(){failed=true;update();}
    private boolean formatsReady(){
        Format audio=player.getAudioFormat();if(audio==null)return false;
        if(!"audio/mp4a-latm".equals(audio.sampleMimeType)||audio.sampleRate!=inspected.sampleRate||audio.channelCount!=inspected.channels){failed=true;return false;}
        if(video){Format image=player.getVideoFormat();if(image==null)return false;
            if(!"video/avc".equals(image.sampleMimeType)||image.width!=inspected.width||image.height!=inspected.height){failed=true;return false;}}
        return true;
    }
    private void update(){
        thread();
        if(player==null||releaseAttempted){cached=new State(false,false,false,failed,false,0,inspected.durationUs,0,100);}
        else {
            int state=player.getPlaybackState();boolean ready=(state==Player.STATE_READY||state==Player.STATE_ENDED)&&formatsReady();
            long duration=player.getDuration(),limit=duration==C.TIME_UNSET||duration<=0?0:Math.min(inspected.durationUs,Math.multiplyExact(duration,1000));
            long position=Math.min(inspected.durationUs,Math.max(0,Math.multiplyExact(player.getCurrentPosition(),1000)));
            cached=new State(ready&&!failed,player.isPlaying(),state==Player.STATE_ENDED,failed,imageReady,
                position,inspected.durationUs,limit,Math.round(player.getPlaybackParameters().speed*100));
        }
        if(failed&&!failureQuiesced){
            failureQuiesced=true;source.retire();if(player!=null&&!releaseAttempted)player.pause();
        }
        if(cached.ready&&cached.seekLimitUs>0){opening.complete(cached);if(pendingControl!=null){pendingControl.complete(cached);pendingControl=null;}}
        else if(failed){IOException error=new IOException("Original local preview unavailable");opening.completeExceptionally(error);if(pendingControl!=null){pendingControl.completeExceptionally(error);pendingControl=null;}}
    }
    public State cached(){return cached;}
    public State poll()throws IOException{permitted();update();return cached;}
    public State play()throws IOException{permitted();if(failed||!cached.ready)throw new IOException("Preview not ready");player.play();update();return cached;}
    public State pause()throws IOException{permitted();player.pause();update();return cached;}
    public CompletableFuture<State> seek(long positionUs)throws IOException {
        permitted();if(positionUs<0||positionUs>inspected.durationUs||failed||!cached.ready||pendingControl!=null)
            throw new IOException("Local preview seek unavailable");
        CompletableFuture<State> answer=new CompletableFuture<>();pendingControl=answer;
        // Public Media3 seeking is in milliseconds. Floor the bounded target;
        // never round beyond either the actual player or inspected end.
        long target=Math.min(positionUs,cached.seekLimitUs)/1000;
        try{player.seekTo(target);update();}catch(RuntimeException error){failed=true;update();}
        return answer;
    }
    public CompletableFuture<State> setRate(int percent)throws IOException {
        permitted();
        if(video||percent<50||percent>200||failed||!cached.ready||pendingControl!=null||
                !player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH))
            throw new IOException("Local preview rate unavailable");
        player.setPlaybackSpeed(percent/100f);
        if(Math.round(player.getPlaybackParameters().speed*100)!=percent)
            throw new IOException("Original local preview rate was not confirmed");
        CompletableFuture<State> answer=new CompletableFuture<>();pendingControl=answer;
        update();
        return answer;
    }
    /** Flutter surface invalidation is a local platform action, never a resume.
     * Use the same clear-surface operation as the official video_player plugin.
     */
    public void detachSurface() {
        thread();source.retire();
        if(player!=null&&!releaseAttempted){player.pause();player.setVideoSurface(null);}
    }
    /** Call on its original looper, then drain the source on a separate worker. */
    public void release()throws IOException {
        thread();source.retire();
        if(released)return;
        if(releaseAttempted)throw new IOException("Original player release remains uncertain");
        releaseAttempted=true;
        IOException cancelled=new IOException("Original preview retired");opening.completeExceptionally(cancelled);
        if(pendingControl!=null){pendingControl.completeExceptionally(cancelled);pendingControl=null;}
        if(player!=null){player.release();if(releaseError||!renderers.released())throw new IOException("Original renderer or player release uncertain");player=null;}
        if(!renderers.released())throw new IOException("Partially constructed preview renderers remain owned");
        released=true;update();
    }
    public boolean released(){return released;}
}

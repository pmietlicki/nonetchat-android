package fr.pmietlicki.nonetchat.monitor;

import androidx.media3.common.Format;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.MediaClock;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.RendererConfiguration;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId;
import androidx.media3.exoplayer.source.SampleStream;
import java.io.IOException;

/** Delegate every public Renderer operation to Media3's original implementation.
 * ExoPlayer can swallow reset/disable failures. Preserve that original outcome
 * before its default release/no-op can look like a successful native drain. */
@UnstableApi
public final class RecordingPreviewRenderer implements Renderer {
    private final Renderer original;
    private volatile boolean uncertain,released;
    private boolean releaseAttempted;
    public RecordingPreviewRenderer(Renderer original){
        if(original==null)throw new IllegalArgumentException("Missing original preview renderer");
        this.original=original;
    }
    public boolean released(){return released&&!uncertain;}
    public Renderer original(){return original;}
    @Override public String getName(){return original.getName();}
    @Override public int getTrackType(){return original.getTrackType();}
    @Override public RendererCapabilities getCapabilities(){return original.getCapabilities();}
    @Override public void init(int index,PlayerId playerId,Clock clock){original.init(index,playerId,clock);}
    @Override public MediaClock getMediaClock(){return original.getMediaClock();}
    @Override public int getState(){return original.getState();}
    @Override public void enable(RendererConfiguration configuration,Format[] formats,SampleStream stream,
            long position,boolean joining,boolean mayRender,long start,long offset,MediaPeriodId period)throws ExoPlaybackException {
        original.enable(configuration,formats,stream,position,joining,mayRender,start,offset,period);
    }
    @Override public void start()throws ExoPlaybackException{original.start();}
    @Override public void replaceStream(Format[] formats,SampleStream stream,long start,long offset,MediaPeriodId period)throws ExoPlaybackException {
        original.replaceStream(formats,stream,start,offset,period);
    }
    @Override public SampleStream getStream(){return original.getStream();}
    @Override public boolean hasReadStreamToEnd(){return original.hasReadStreamToEnd();}
    @Override public long getReadingPositionUs(){return original.getReadingPositionUs();}
    @Override public long getDurationToProgressUs(long position,long realtime){return original.getDurationToProgressUs(position,realtime);}
    @Override public void setCurrentStreamFinal(){original.setCurrentStreamFinal();}
    @Override public boolean isCurrentStreamFinal(){return original.isCurrentStreamFinal();}
    @Override public void maybeThrowStreamError()throws IOException{original.maybeThrowStreamError();}
    @Override public void resetPosition(long position,boolean keyframe)throws ExoPlaybackException{original.resetPosition(position,keyframe);}
    @Override public boolean supportsResetPositionWithoutKeyFrameReset(long position){return original.supportsResetPositionWithoutKeyFrameReset(position);}
    @Override public void setPlaybackSpeed(float current,float target)throws ExoPlaybackException{original.setPlaybackSpeed(current,target);}
    @Override public void enableMayRenderStartOfStream(){original.enableMayRenderStartOfStream();}
    @Override public void setTimeline(Timeline timeline){original.setTimeline(timeline);}
    @Override public void render(long position,long realtime)throws ExoPlaybackException{original.render(position,realtime);}
    @Override public boolean isReady(){return original.isReady();}
    @Override public boolean isEnded(){return original.isEnded();}
    @Override public void handleMessage(int type,Object value)throws ExoPlaybackException{original.handleMessage(type,value);}
    @Override public void stop(){try{original.stop();}catch(RuntimeException|Error error){uncertain=true;throw error;}}
    @Override public void disable(){try{original.disable();}catch(RuntimeException|Error error){uncertain=true;throw error;}}
    @Override public void reset(){try{original.reset();}catch(RuntimeException|Error error){uncertain=true;throw error;}}
    @Override public void release(){
        if(releaseAttempted){if(released&&!uncertain)return;throw new IllegalStateException("Original preview renderer release remains uncertain");}
        releaseAttempted=true;
        try{original.release();released=true;}catch(RuntimeException|Error error){uncertain=true;throw error;}
    }
}

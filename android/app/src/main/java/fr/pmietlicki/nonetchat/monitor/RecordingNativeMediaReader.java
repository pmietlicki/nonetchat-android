package fr.pmietlicki.nonetchat.monitor;

import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.function.BooleanSupplier;

/** Actual original extractor, indexed before setDataSource and never reopened
 * after an uncertain release. Caller retains file/account until closed(). */
public final class RecordingNativeMediaReader implements RecordingInspectionJob.Reader {
    private final RecordingOwnedDataSource source;
    private MediaExtractor extractor;
    private RecordingClosedMp4Header durations;
    private ByteBuffer compatibilitySample;
    private boolean attempted,releaseAttempted,closed;
    public RecordingNativeMediaReader(RecordingOwnedDataSource source) {
        if(source==null)throw new IllegalArgumentException("Missing original recording data source");
        this.source=source;
    }
    public void prepare()throws IOException {
        if(attempted||releaseAttempted)throw new IOException("Local recording reader retired");
        attempted=true;extractor=new MediaExtractor();extractor.setDataSource(source);
        // getSampleSize arrived in API28. Older supported Android versions use
        // readSampleData and the existing encoded-packet ceiling, never grow it.
        if(Build.VERSION.SDK_INT<28)compatibilitySample=ByteBuffer.allocateDirect(RecordingFragmentTimeline.MAX_BYTES);
    }
    private MediaExtractor original()throws IOException {
        if(extractor==null||releaseAttempted)throw new IOException("Local recording extractor retired");
        return extractor;
    }
    @Override public int trackCount()throws IOException{return original().getTrackCount();}
    @Override public RecordingMediaInspection.Track track(int index)throws IOException {
        MediaFormat format=original().getTrackFormat(index);
        long duration=format.containsKey(MediaFormat.KEY_DURATION)?format.getLong(MediaFormat.KEY_DURATION):0;
        String mime=format.getString(MediaFormat.KEY_MIME);
        int rate=integer(format,MediaFormat.KEY_SAMPLE_RATE),channels=integer(format,MediaFormat.KEY_CHANNEL_COUNT);
        int width=integer(format,MediaFormat.KEY_WIDTH),height=integer(format,MediaFormat.KEY_HEIGHT);
        if(duration==0){
            if(durations==null)durations=RecordingClosedMp4Header.read(new RecordingClosedMp4Header.OriginalInput(){
                public long size()throws IOException{return source.getSize();}
                public int readAt(long at,byte[] output,int offset,int count)throws IOException{return source.readAt(at,output,offset,count);}
            },original().getTrackCount());
            duration=durations.durationUsForFormat(mime,rate,channels,width,height);
        }
        return new RecordingMediaInspection.Track(mime,duration,rate,channels,width,height);
    }
    private static int integer(MediaFormat format,String key){return format.containsKey(key)?format.getInteger(key):0;}
    @Override public void select(int index)throws IOException{original().selectTrack(index);}
    @Override public int sampleTrack()throws IOException{return original().getSampleTrackIndex();}
    @Override public long sampleTimeUs()throws IOException{return original().getSampleTime();}
    @Override public long sampleBytes()throws IOException {
        MediaExtractor exact=original();if(Build.VERSION.SDK_INT>=28)return exact.getSampleSize();
        compatibilitySample.clear();return exact.readSampleData(compatibilitySample,0);
    }
    @Override public boolean advance()throws IOException{return original().advance();}
    public void finish()throws Exception {
        if(closed)return;
        source.close();
        if(extractor!=null){
            if(releaseAttempted)throw new IOException("Original extractor release remains uncertain");
            releaseAttempted=true;extractor.release();extractor=null;
        }
        source.drain();compatibilitySample=null;closed=true;
    }
    public boolean closed(){return closed;}
}

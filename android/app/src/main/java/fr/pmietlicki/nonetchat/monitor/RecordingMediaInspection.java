package fr.pmietlicki.nonetchat.monitor;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/** Independent closed-file demux inspection, not a decoding/audibility proof.
 * The caller owns the original extractor/source and must separately prove close.
 * Uses the existing catalogue, encoded-packet and decoded-frame budgets. */
public final class RecordingMediaInspection {
    public interface Reader {
        int trackCount() throws Exception;
        Track track(int index) throws Exception;
        void select(int index) throws Exception;
        int sampleTrack() throws Exception;
        long sampleTimeUs() throws Exception;
        long sampleBytes() throws Exception;
        boolean advance() throws Exception;
    }
    public static final class Track {
        public final String codec;
        public final long durationUs;
        public final int sampleRate,channels,width,height;
        public Track(String codec,long durationUs,int sampleRate,int channels,int width,int height) {
            this.codec=codec;this.durationUs=durationUs;this.sampleRate=sampleRate;
            this.channels=channels;this.width=width;this.height=height;
        }
    }
    public static final class Result {
        public final long bytes,durationUs,firstSampleUs,secondSampleUs,endSampleUs;
        public final long videoFrames,firstFrameUs,secondFrameUs,endFrameUs;
        public final int sampleRate,channels,width,height;
        private Result(long bytes,long durationUs,Track audio,Track video,Progress sound,Progress image) {
            this.bytes=bytes;this.durationUs=durationUs;sampleRate=audio.sampleRate;channels=audio.channels;
            firstSampleUs=sound.first;secondSampleUs=sound.second;endSampleUs=sound.last;
            videoFrames=image==null?0:image.count;firstFrameUs=image==null?0:image.first;
            secondFrameUs=image==null?0:image.second;endFrameUs=image==null?0:image.last;
            width=video==null?0:video.width;height=video==null?0:video.height;
        }
    }
    private static final class Progress {
        long count,first,second,last;
        void sample(long at,long duration,boolean video)throws IOException {
            require((!video||at>=0)&&at<duration);
            if(count==0)first=at;
            else {require(at>last);if(count==1)second=at;}
            count=Math.addExact(count,1);last=at;
        }
    }
    private static void require(boolean condition)throws IOException {
        if(!condition)throw new IOException("Closed local media inspection unavailable");
    }
    private static void current(BooleanSupplier allowed)throws IOException {
        require(allowed.getAsBoolean());
    }
    private static void videoSize(Track track)throws IOException {
        require(track.width>0&&track.height>0);
        long y=Math.multiplyExact((long)track.width,track.height);
        long chroma=Math.multiplyExact(((long)track.width+1)/2,((long)track.height+1)/2);
        require(y<=RecordingFragmentTimeline.MAX_BYTES&&chroma<=(RecordingFragmentTimeline.MAX_BYTES-y)/2);
    }
    public static Result inspect(long bytes,boolean withVideo,Reader reader,BooleanSupplier allowed)throws Exception {
        require(bytes>0&&bytes<=RecordingFragmentChannel.MAX_FILE_BYTES&&reader!=null&&allowed!=null);
        current(allowed);int expected=withVideo?2:1;require(reader.trackCount()==expected);
        Track[] tracks=new Track[expected];Progress[] progress=new Progress[expected];
        int audio=-1,video=-1;long duration=0;
        for(int i=0;i<expected;i++) {
            current(allowed);Track track=reader.track(i);require(track!=null&&track.durationUs>0&&track.durationUs<=RecordingFragmentTimeline.MAX_DURATION_US);
            if("audio/mp4a-latm".equals(track.codec)) {
                require(audio<0&&track.sampleRate>0&&track.channels>0&&track.channels<=2);audio=i;
            }else {
                require(withVideo&&video<0&&"video/avc".equals(track.codec));videoSize(track);video=i;
            }
            tracks[i]=track;progress[i]=new Progress();duration=Math.max(duration,track.durationUs);
            reader.select(i);
        }
        require(audio>=0&&(video>=0)==withVideo);long payload=0;
        for(;;) {
            current(allowed);int index=reader.sampleTrack();
            if(index==-1)break;
            require(index>=0&&index<expected);long size=reader.sampleBytes();
            require(size>0&&size<=RecordingFragmentTimeline.MAX_BYTES&&size<=bytes-payload);
            payload=Math.addExact(payload,size);
            progress[index].sample(reader.sampleTimeUs(),tracks[index].durationUs,index==video);
            if(!reader.advance()){require(reader.sampleTrack()==-1);break;}
        }
        current(allowed);for(Progress value:progress)require(value.count>=2);
        return new Result(bytes,duration,tracks[audio],video<0?null:tracks[video],progress[audio],video<0?null:progress[video]);
    }
}

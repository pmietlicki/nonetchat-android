package fr.pmietlicki.nonetchat.monitor;
import java.io.IOException;
/** Adapts bounded format facts to the original already-borrowed source.
 * The inspection job still owns both SHA checks and real file retirement. */
public final class RecordingFragmentMediaReader implements RecordingInspectionJob.Reader {
 private final RecordingOwnedDataSource source;
 private final int tracks;
 private RecordingClosedFragmentReader metadata;
 private boolean attempted,closed;
 public RecordingFragmentMediaReader(RecordingOwnedDataSource source){this(source,0);}
 public RecordingFragmentMediaReader(RecordingOwnedDataSource source,boolean video){this(source,video?2:1);}
 private RecordingFragmentMediaReader(RecordingOwnedDataSource source,int tracks){
  if(source==null)throw new IllegalArgumentException("Missing original closed source");
  this.source=source;this.tracks=tracks;
 }
 public void prepare()throws IOException{
  if(attempted||closed)throw new IOException("Original metadata reader retired");attempted=true;
  metadata=new RecordingClosedFragmentReader(new RecordingClosedMp4Header.OriginalInput(){
   public long size()throws IOException{return source.getSize();}
   public int readAt(long at,byte[] output,int offset,int count)throws IOException{return source.readAt(at,output,offset,count);}
  },tracks);metadata.prepare();
 }
 private RecordingClosedFragmentReader original()throws IOException{
  if(metadata==null||closed)throw new IOException("Original metadata reader unavailable");return metadata;
 }
 public int trackCount()throws IOException{return original().trackCount();}
 public RecordingMediaInspection.Track track(int index)throws IOException{return original().track(index);}
 public void select(int index)throws IOException{original().select(index);}
 public int sampleTrack()throws IOException{return original().sampleTrack();}
 public long sampleTimeUs()throws IOException{return original().sampleTimeUs();}
 public long sampleBytes()throws IOException{return original().sampleBytes();}
 public boolean advance()throws IOException{return original().advance();}
 public void finish()throws Exception{
  if(closed)return;source.close();source.drain();metadata=null;closed=true;
 }
 public boolean closed(){return closed;}
}

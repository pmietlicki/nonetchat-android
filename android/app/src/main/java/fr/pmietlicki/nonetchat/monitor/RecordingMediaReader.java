package fr.pmietlicki.nonetchat.monitor;
import java.io.IOException;
import java.nio.ByteBuffer;
/** Route the pinned fragmented writer's exact prefix to its bounded metadata
 * reader; retain the existing native reader for ordinary OUTPUT recordings.
 * A failure in the selected reader never changes the original source or route. */
public final class RecordingMediaReader implements RecordingInspectionJob.Reader {
 private final RecordingOwnedDataSource source;
  private RecordingInspectionJob.Reader reader;
 private boolean attempted,closed;
 public RecordingMediaReader(RecordingOwnedDataSource source){
  if(source==null)throw new IllegalArgumentException("Missing original source");this.source=source;
 }
 private static int word(byte[] b,int at){return ByteBuffer.wrap(b,at,4).getInt();}
 private boolean fragmentedPrefix()throws IOException{
  if(source.getSize()<36)throw new IOException("Closed recording prefix unavailable");
  byte[] b=new byte[36];int done=0;
  while(done<b.length){int n=source.readAt(done,b,done,b.length-done);if(n<=0||n>b.length-done)throw new IOException("Closed recording prefix retired");done+=n;}
  // Boxes.ftyp from the exact local Media3 writer. The old PlatformRecordingMuxer
  // path remains separate; this marker is only a format choice, never authority.
  return word(b,0)==28&&word(b,4)==0x66747970&&word(b,8)==0x69736f6d&&word(b,12)==0x00020000
      &&word(b,16)==0x69736f6d&&word(b,20)==0x69736f32&&word(b,24)==0x6d703431&&word(b,32)==0x6d6f6f76;
 }
 public void prepare()throws Exception{
  if(attempted||closed)throw new IOException("Original reader retired");attempted=true;
  reader=fragmentedPrefix()?new RecordingFragmentMediaReader(source):new RecordingNativeMediaReader(source);
  reader.prepare();
 }
 private RecordingInspectionJob.Reader original()throws IOException{if(reader==null||closed)throw new IOException("Original reader unavailable");return reader;}
 public int trackCount()throws Exception{return original().trackCount();}
 public RecordingMediaInspection.Track track(int index)throws Exception{return original().track(index);}
 public void select(int index)throws Exception{original().select(index);}
 public int sampleTrack()throws Exception{return original().sampleTrack();}
 public long sampleTimeUs()throws Exception{return original().sampleTimeUs();}
 public long sampleBytes()throws Exception{return original().sampleBytes();}
 public boolean advance()throws Exception{return original().advance();}
 public void finish()throws Exception{
  if(closed)return;
  if(reader!=null){reader.finish();if(!reader.closed())throw new IOException("Original reader remains owned");}
  else {source.close();source.drain();}
  reader=null;closed=true;
 }
 public boolean closed(){return closed;}
}

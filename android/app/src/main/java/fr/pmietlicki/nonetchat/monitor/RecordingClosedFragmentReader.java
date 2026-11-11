package fr.pmietlicki.nonetchat.monitor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
/** Read-only facts for the pinned writer's closed fMP4 profile. No path, codec,
 * byte admission, file owner, capture or playback authority is created here. */
public final class RecordingClosedFragmentReader implements RecordingMediaInspection.Reader {
 private final RecordingClosedMp4Header.OriginalInput input;
 private final int requested;
 private int expected;
 private RecordingClosedMp4Header header;
 private List<RecordingClosedMp4Header.Description> descriptions;
 private long bytes,position,sequence=1;
 private long[] decoded,ends;
 private boolean[] selected;
 private List<Sample> current=Collections.emptyList();private int cursor;
 private boolean attempted,prepared,failed,eof;
 // moof+mfhd:24; each traf+tfhd+tfdt+trun header:72; each trun entry:16.
 // Exact RecordingFragmentTimeline.planImpl output and its existing200-AU limit.
 private static final int MAX_MOOF=24+2*72+RecordingFragmentTimeline.MAX_PACKETS*16;
 private static final long U32=0xffffffffL;
 private static final class Sample {
  final int track;final long time,size;
  Sample(int track,long time,long size){this.track=track;this.time=time;this.size=size;}
 }
 private static final class Box {
  final int at,size,kind;
  Box(int at,int size,int kind){this.at=at;this.size=size;this.kind=kind;}
  int end(){return at+size;}
 }
 public RecordingClosedFragmentReader(RecordingClosedMp4Header.OriginalInput input){this(input,0);}
 public RecordingClosedFragmentReader(RecordingClosedMp4Header.OriginalInput input,int tracks){
  if(input==null||(tracks!=0&&tracks!=1&&tracks!=2))throw new IllegalArgumentException("Missing original closed profile");
  this.input=input;requested=tracks;expected=tracks;
 }
 private void require(boolean valid)throws IOException{if(!valid){failed=true;throw new IOException("Closed fragment metadata unavailable");}}
 private void live()throws IOException{require(prepared&&!failed);}
 private static int word(byte[] b,int at){return ByteBuffer.wrap(b,at,4).getInt();}
 private static long unsigned(byte[] b,int at){return Integer.toUnsignedLong(word(b,at));}
 private static long wide(byte[] b,int at){return ByteBuffer.wrap(b,at,8).getLong();}
 private byte[] read(long at,int count)throws IOException{
  require(at>=0&&count>0&&count<=MAX_MOOF&&at<=bytes&&count<=bytes-at);
  byte[] b=new byte[count];int done=0;
  while(done<count){int n=input.readAt(at+done,b,done,count-done);require(n>0&&n<=count-done);done+=n;}
  return b;
 }
 public void prepare()throws IOException{
  require(!attempted&&!failed);attempted=true;bytes=input.size();require(bytes>0&&bytes<=RecordingFragmentChannel.MAX_FILE_BYTES);
  header=requested==0?RecordingClosedMp4Header.read(input):RecordingClosedMp4Header.read(input,requested);
  descriptions=header.descriptions();if(requested==0)expected=descriptions.size();
  require(descriptions.size()==expected);position=header.firstFragmentAt();
  decoded=new long[expected];ends=new long[expected];selected=new boolean[expected];prepared=true;
 }
 private List<Box> children(byte[] b,int start,int end,int maximum,int... kinds)throws IOException{
  List<Box> list=new ArrayList<>();
  for(int at=start;at<end;){require(end-at>=8&&list.size()<maximum);int size=word(b,at);require(size>=8&&size<=end-at);
   int kind=word(b,at+4);boolean allowed=false;for(int k:kinds)allowed|=kind==k;require(allowed);
   list.add(new Box(at,size,kind));at+=size;
  }return list;
 }
 private Box only(List<Box> list,int kind)throws IOException{
  Box result=null;for(Box value:list)if(value.kind==kind){require(result==null);result=value;}require(result!=null);return result;
 }
 private int indexForTrack(int id)throws IOException{
  for(int i=0;i<expected;i++)if(descriptions.get(i).id==id)return i;
  require(false);return -1;
 }
 private void load()throws IOException{
  live();if(cursor<current.size()||eof)return;
  require(position<=bytes);
  if(position==bytes){
   for(int i=0;i<expected;i++)require(ends[i]==descriptions.get(i).durationTicks);
   eof=true;current=Collections.emptyList();cursor=0;return;
  }
  for(boolean chosen:selected)require(chosen);
  byte[] root=read(position,8);long length=unsigned(root,0);
  require(word(root,4)==0x6d6f6f66&&length>=24&&length<=MAX_MOOF&&length<=bytes-position);
  byte[] moof=read(position,(int)length);
  List<Box> fields=children(moof,8,moof.length,expected+1,0x6d666864,0x74726166);
  Box mfhd=only(fields,0x6d666864);require(mfhd.size==16&&word(moof,mfhd.at+8)==0&&unsigned(moof,mfhd.at+12)==sequence&&sequence<=U32);
  List<Sample> result=new ArrayList<>();long[] nextDecode=decoded.clone(),nextEnds=ends.clone();boolean[] seen=new boolean[expected];
  long payload=0;int fragments=0;
  for(Box traf:fields){
   if(traf.kind==0x6d666864)continue;fragments++;
   List<Box> boxes=children(moof,traf.at+8,traf.end(),3,0x74666864,0x74666474,0x7472756e);
   require(boxes.size()==3);Box tfhd=only(boxes,0x74666864),tfdt=only(boxes,0x74666474),trun=only(boxes,0x7472756e);
   require(tfhd.size==24&&word(moof,tfhd.at+8)==1&&wide(moof,tfhd.at+16)==position);
   int index=indexForTrack(word(moof,tfhd.at+12));require(!seen[index]);seen[index]=true;
   require(tfdt.size==20&&word(moof,tfdt.at+8)==0x01000000&&wide(moof,tfdt.at+12)==decoded[index]);
   require(trun.size>=20&&word(moof,trun.at+8)==0x01000f01);
   int count=word(moof,trun.at+12);require(count>0&&count<=RecordingFragmentTimeline.MAX_PACKETS-result.size()&&trun.size==20+count*16);
   require(word(moof,trun.at+16)==moof.length+8+payload);
   RecordingClosedMp4Header.Description desc=descriptions.get(index);
   for(int n=0;n<count;n++){
    int at=trun.at+20+n*16;long duration=unsigned(moof,at),size=unsigned(moof,at+4),pts=Math.addExact(nextDecode[index],word(moof,at+12));
    require(duration>0&&size>0&&size<=RecordingFragmentTimeline.MAX_BYTES-payload&&pts>=0&&pts<=U32);
    long end=Math.addExact(pts,duration);nextDecode[index]=Math.addExact(nextDecode[index],duration);
    require(nextDecode[index]<=U32&&end<=desc.durationTicks);nextEnds[index]=Math.max(nextEnds[index],end);
    long micros=Math.multiplyExact(pts,1000000L)/desc.scale;require(micros<desc.durationUs);
    result.add(new Sample(index,micros,size));payload=Math.addExact(payload,size);
   }
  }
  require(fragments>0&&fragments<=expected&&!result.isEmpty());
  long mdatAt=Math.addExact(position,length);byte[] body=read(mdatAt,8);
  require(word(body,4)==0x6d646174&&unsigned(body,0)==payload+8&&payload<=bytes-mdatAt-8);
  position=Math.addExact(mdatAt,payload+8);decoded=nextDecode;ends=nextEnds;current=result;cursor=0;sequence++;
 }
 public int trackCount()throws IOException{live();return expected;}
 public RecordingMediaInspection.Track track(int index)throws IOException{
  live();require(index>=0&&index<expected);RecordingClosedMp4Header.Description d=descriptions.get(index);
  return new RecordingMediaInspection.Track(d.video?"video/avc":"audio/mp4a-latm",d.durationUs,d.rate,d.channels,d.width,d.height);
 }
 public void select(int index)throws IOException{live();require(index>=0&&index<expected);selected[index]=true;}
 public int sampleTrack()throws IOException{load();return eof?-1:current.get(cursor).track;}
 public long sampleTimeUs()throws IOException{load();return eof?-1:current.get(cursor).time;}
 public long sampleBytes()throws IOException{load();return eof?-1:current.get(cursor).size;}
 public boolean advance()throws IOException{load();if(eof)return false;cursor++;load();return !eof;}
}

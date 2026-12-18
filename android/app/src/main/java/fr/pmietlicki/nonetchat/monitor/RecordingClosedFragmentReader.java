package fr.pmietlicki.nonetchat.monitor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.function.BooleanSupplier;
/** Read-only facts for the pinned writer's closed fMP4 profile. No path, codec,
 * byte admission, file owner, capture or playback authority is created here. */
public final class RecordingClosedFragmentReader implements RecordingMediaInspection.Reader {
 private final RecordingClosedMp4Header.OriginalInput input;
 private final int requested;
 private final boolean recovering;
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
 private static final int MOOF = 0x6d6f6f66, MDAT = 0x6d646174;
 private static final int MIN_MEMO_MOOF = 24 + 72 + 16;
 private static final int MAX_MEMO_MOOF = 24 + 72 + RecordingFragmentTimeline.MAX_PACKETS * 16;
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
  this(input, tracks, false);
 }

 private RecordingClosedFragmentReader(
   RecordingClosedMp4Header.OriginalInput input, int tracks, boolean recovering) {
  if (input == null || (tracks != 0 && tracks != 1 && tracks != 2)) {
   throw new IllegalArgumentException("Missing original closed profile");
  }
  this.input = input;
  requested = expected = tracks;
  this.recovering = recovering;
 }

 /**
  * Plan a bounded, read-only view over the closed local memo. The caller must
  * retain its original source and current account/erasure guard for the view's
  * lifetime. No file is opened, written, truncated or admitted by this method.
  */
 public static RecordingClosedMp4Header.OriginalInput recoverVoiceMemo(
   RecordingClosedMp4Header.OriginalInput original, BooleanSupplier current) throws Exception {
  RecordingClosedMp4Header.MemoPrefix prefix = findMemoPrefix(original, current);
  inspectMemoPrefix(prefix, current);
  return prefix;
 }

 static RecordingClosedMp4Header.MemoPrefix findMemoPrefix(
   RecordingClosedMp4Header.OriginalInput original, BooleanSupplier current) throws IOException {
  Objects.requireNonNull(original);
  Objects.requireNonNull(current);
  RecordingClosedMp4Header.OriginalInput guarded = new RecordingClosedMp4Header.OriginalInput() {
   @Override
   public long size() throws IOException {
    requireCurrent(current);
    long size = original.size();
    requireCurrent(current);
    return size;
   }

   @Override
   public int readAt(long at, byte[] output, int offset, int count) throws IOException {
    requireCurrent(current);
    int read = original.readAt(at, output, offset, count);
    requireCurrent(current);
    return read;
   }
  };
  RecordingClosedFragmentReader scan = new RecordingClosedFragmentReader(guarded, 1, true);
  scan.prepare();
  scan.select(0);
  while (!scan.eof) {
   scan.load();
   scan.cursor = scan.current.size();
  }
  return scan.header.recoveredVoiceMemo(scan.ends[0], scan.position);
 }

 static RecordingMediaInspection.Result inspectMemoPrefix(
   RecordingClosedMp4Header.MemoPrefix prefix, BooleanSupplier current) throws Exception {
  RecordingClosedFragmentReader closed = new RecordingClosedFragmentReader(prefix, 1);
  closed.prepare();
  RecordingMediaInspection.Result media =
    RecordingMediaInspection.inspect(prefix.size(), false, closed, current);
  requireCurrent(current);
  return media;
 }

 private static void requireCurrent(BooleanSupplier current) throws IOException {
  if (!current.getAsBoolean()) throw new IOException("Original memo recovery retired");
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
  header = recovering ? RecordingClosedMp4Header.readVoiceMemoPrefix(input)
    : requested == 0 ? RecordingClosedMp4Header.read(input)
    : RecordingClosedMp4Header.read(input, requested);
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
 private void endOfInput() throws IOException {
  if (!recovering) {
   for (int i = 0; i < expected; i++) require(ends[i] == descriptions.get(i).durationTicks);
  }
  eof = true;
  current = Collections.emptyList();
  cursor = 0;
 }

 private void checkPartialMoofHeader(int available) throws IOException {
  byte[] prefix = read(position, available);
  int sizeBytes = Math.min(available, 4);
  long minimum = 0;
  for (int i = 0; i < sizeBytes; i++) minimum |= (prefix[i] & 255L) << (24 - i * 8);
  long maximum = minimum | ((1L << (32 - sizeBytes * 8)) - 1);
  require(minimum <= MAX_MEMO_MOOF && maximum >= MIN_MEMO_MOOF);
  for (int i = 4; i < available; i++) {
   require(prefix[i] == (byte) (MOOF >>> (24 - (i - 4) * 8)));
  }
 }

 private boolean hasCompleteMediaData(long at, long payload) throws IOException {
  long available = bytes - at;
  if (recovering && available < 8) {
   if (available > 0) {
    byte[] prefix = read(at, (int) available);
    byte[] expected = ByteBuffer.allocate(8).putInt((int) (payload + 8)).putInt(MDAT).array();
    for (int i = 0; i < prefix.length; i++) require(prefix[i] == expected[i]);
   }
   return false;
  }
  byte[] body = read(at, 8);
  require(word(body, 4) == MDAT && unsigned(body, 0) == payload + 8);
  if (recovering && payload > available - 8) return false;
  require(payload <= available - 8);
  return true;
 }

 private void load()throws IOException{
  live();if(cursor<current.size()||eof)return;
  require(position<=bytes);
  if (position == bytes) {
   endOfInput();
   return;
  }
  for (boolean chosen : selected) require(chosen);
  long available = bytes - position;
  if (recovering && available < 8) {
   checkPartialMoofHeader((int) available);
   endOfInput();
   return;
  }
  byte[] root = read(position, 8);
  long length = unsigned(root, 0);
  require(word(root, 4) == MOOF && length >= (recovering ? MIN_MEMO_MOOF : 24)
    && length <= (recovering ? MAX_MEMO_MOOF : MAX_MOOF));
  if (recovering && length > available) {
   endOfInput();
   return;
  }
  require(length <= available);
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
    require(nextDecode[index] <= U32);
    long micros = Math.multiplyExact(pts, 1_000_000L) / desc.scale;
    if (recovering) {
     require(end < U32 && Math.multiplyExact(end, 1_000_000L) / desc.scale
       <= RecordingFragmentTimeline.MAX_DURATION_US);
    } else {
     require(end <= desc.durationTicks && micros < desc.durationUs);
    }
    nextEnds[index] = Math.max(nextEnds[index], end);
    result.add(new Sample(index,micros,size));payload=Math.addExact(payload,size);
   }
  }
  require(fragments>0&&fragments<=expected&&!result.isEmpty());
  long mdatAt = Math.addExact(position, length);
  if (!hasCompleteMediaData(mdatAt, payload)) {
   endOfInput();
   return;
  }
  position = Math.addExact(mdatAt, payload + 8);
  decoded = nextDecode;
  ends = nextEnds;
  current = result;
  cursor = 0;
  sequence++;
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

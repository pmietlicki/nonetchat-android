package fr.pmietlicki.nonetchat.monitor;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSourceException;
import androidx.media3.datasource.DataSpec;
import com.cloudwebrtc.webrtc.record.RecordingAdmission;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** Media3 reads one already-owned original, never a path, content provider or
 * network URL. Open streams and admitted reads drain independently after retire.
 * DataSource request lengths/EOF follow Media3 FileDataSource 1.9.2. */
@UnstableApi
public final class RecordingPreviewDataSources implements DataSource.Factory {
    private final RecordingOwnedFile file;
    private final long bytes;
    private final Uri uri;
    private final BooleanSupplier current;
    private final RecordingAdmission streams=new RecordingAdmission(),reads=new RecordingAdmission();
    private volatile boolean retired;
    public RecordingPreviewDataSources(RecordingOwnedFile file,long bytes,String nonce,BooleanSupplier current) {
        if(file==null||bytes<=0||bytes>RecordingFragmentChannel.MAX_FILE_BYTES||nonce==null||!nonce.matches("[A-Za-z0-9_-]{24}")||current==null)
            throw new IllegalArgumentException("Missing original preview input");
        this.file=file;this.bytes=bytes;this.current=current;uri=Uri.parse("nonet-owned-recording:"+nonce);
    }
    public Uri uri(){return uri;}
    private void permitted()throws IOException {
        if(retired||!current.getAsBoolean())throw new IOException("Original local preview retired");
    }
    @Override public DataSource createDataSource(){return new Source();}
    public void retire(){retired=true;streams.retire();reads.retire();}
    public void drain()throws InterruptedException{retire();streams.drain();reads.drain();}
    private final class Source extends BaseDataSource {
        private RecordingAdmission.Entry stream;
        private long position,remaining,generation;
        private boolean started;
        Source(){super(false);}
        private void original(long issued)throws IOException {
            permitted();synchronized(this){if(stream==null||generation!=issued)throw new IOException("Original preview stream retired");}
        }
        @Override public long open(DataSpec request)throws IOException {
            if(request==null||!uri.equals(request.uri)||request.position<0||request.length<C.LENGTH_UNSET)
                throw new IOException("Invalid local preview request");
            if(request.position>bytes)throw new DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
            final long issued,resolved;
            synchronized(this){
                permitted();if(stream!=null)throw new IOException("Preview stream already open");
                long next=Math.incrementExact(generation);
                stream=streams.enter();if(stream==null)throw new IOException("Preview source retired");
                generation=next;issued=next;position=request.position;
                remaining=request.length==C.LENGTH_UNSET?bytes-position:request.length;resolved=remaining;
            }
            try {
                transferInitializing(request);original(issued);
                synchronized(this){started=true;}
                transferStarted(request);original(issued);return resolved;
            }catch(IOException|RuntimeException|Error error){
                try{closeOriginal(issued);}catch(IOException|RuntimeException|Error cleanup){error.addSuppressed(cleanup);}throw error;
            }
        }
        @Override public int read(byte[] target,int offset,int count)throws IOException {
            if(target==null||offset<0||count<0||offset>target.length||count>target.length-offset)
                throw new IOException("Invalid local preview read");
            RecordingAdmission.Entry entry=reads.enter();if(entry==null)throw new IOException("Original preview IO retired");
            try {
                final long at,issued;final int requested;
                synchronized(this){
                    permitted();if(stream==null)throw new IOException("Original preview stream closed");
                    if(count==0)return 0;if(remaining==0)return C.RESULT_END_OF_INPUT;
                    issued=generation;at=position;requested=(int)Math.min(count,remaining);
                }
                int received=file.readAt(at,target,offset,requested);
                synchronized(this){
                    if(stream==null||generation!=issued)throw new IOException("Original preview read retired");
                    if(received>0){position=Math.addExact(position,received);remaining-=received;}
                }
                if(received>0)bytesTransferred(received);return received;
            }finally{entry.close();}
        }
        @Override public synchronized Uri getUri(){return stream==null?null:uri;}
        @Override public void close()throws IOException {long issued;synchronized(this){issued=generation;}closeOriginal(issued);}
        private void closeOriginal(long issued)throws IOException {
            final RecordingAdmission.Entry original;final boolean ended;
            synchronized(this){
                if(generation!=issued||stream==null)return;
                original=stream;stream=null;ended=started;started=false;
            }
            try{if(ended)transferEnded();}finally{original.close();}
        }
    }
}

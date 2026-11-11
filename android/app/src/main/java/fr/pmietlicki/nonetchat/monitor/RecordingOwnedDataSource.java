package fr.pmietlicki.nonetchat.monitor;

import android.media.MediaDataSource;
import com.cloudwebrtc.webrtc.record.RecordingAdmission;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** Borrowed original bytes. Framework close retires only this source's ingress;
 * the enclosing owner drains it and positively closes the file separately. */
public final class RecordingOwnedDataSource extends MediaDataSource {
    private final RecordingOwnedFile file;
    private final long bytes;
    private final BooleanSupplier current;
    private final RecordingAdmission reads=new RecordingAdmission();
    public RecordingOwnedDataSource(RecordingOwnedFile file,long bytes,BooleanSupplier current) {
        if(file==null||current==null||bytes<=0||bytes>RecordingFragmentChannel.MAX_FILE_BYTES)
            throw new IllegalArgumentException("Missing original recording input");
        this.file=file;this.bytes=bytes;this.current=current;
    }
    private RecordingAdmission.Entry enter()throws IOException {
        RecordingAdmission.Entry entry=reads.enter();
        if(entry==null)throw new IOException("Local recording source retired");
        try {
            if(!current.getAsBoolean())throw new IOException("Local recording purpose retired");
            return entry;
        } catch(IOException|RuntimeException|Error error){entry.close();throw error;}
    }
    @Override public long getSize()throws IOException {
        RecordingAdmission.Entry entry=enter();try{return bytes;}finally{entry.close();}
    }
    @Override public int readAt(long at,byte[] data,int offset,int count)throws IOException {
        RecordingAdmission.Entry entry=enter();
        try{return file.readAt(at,data,offset,count);}finally{entry.close();}
    }
    @Override public void close(){reads.retire();}
    public void drain()throws InterruptedException {reads.retire();reads.drain();}
}

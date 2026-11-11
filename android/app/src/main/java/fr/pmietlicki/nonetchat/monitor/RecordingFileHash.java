package fr.pmietlicki.nonetchat.monitor;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.function.BooleanSupplier;

/** Hash actual owned bytes; expected hashes are never returned as evidence. */
public final class RecordingFileHash {
    private RecordingFileHash(){}
    public static byte[] digest(RecordingOwnedFile file,long bytes,BooleanSupplier current)throws Exception {
        if(file==null||current==null||bytes<=0||bytes>RecordingFragmentChannel.MAX_FILE_BYTES||!current.getAsBoolean()||file.size()!=bytes)
            throw new IOException("Invalid closed recording size");
        MessageDigest hash=MessageDigest.getInstance("SHA-256");byte[] buffer=new byte[file.readBlockSize()];long at=0;
        while(at<bytes){
            if(!current.getAsBoolean())throw new IOException("Recording inspection retired");
            int requested=(int)Math.min(buffer.length,bytes-at),received=file.readAt(at,buffer,0,requested);
            if(received<=0||received>requested)throw new IOException("Closed recording bytes unavailable");
            hash.update(buffer,0,received);at=Math.addExact(at,received);
        }
        if(!current.getAsBoolean()||file.size()!=bytes||file.readAt(at,buffer,0,1)!=-1)
            throw new IOException("Closed recording changed during hash");
        return hash.digest();
    }
}

package fr.pmietlicki.nonetchat.monitor;

import android.content.Context;
import java.io.IOException;
import java.nio.ByteBuffer;

/** A new file and a duplicate of the catalogue's original account description.
 * Borrow synchronously before yielding. Prepare, muxer IO and finish belong on
 * the recording worker. This owner grants no capture, playback or SQL authority.
 */
public final class RecordingOwnedFile implements RecordingFragmentChannel.Physical {
    static { System.loadLibrary("nonet_recording_file"); }
    private final byte[] scratch;
    private final boolean reader;
    private boolean prepared, sealed, failed;
    private long closedBits;

    private RecordingOwnedFile(Context context, String account, String id, String binding,
                               boolean video, long budget, int borrowed, boolean reader,
                               boolean voiceMemo, long expected) throws IOException {
        this.reader = reader;
        int page = nativePageSize();
        if (page <= 0 || page > RecordingFragmentTimeline.MAX_BYTES) {
            throw new IOException("Unavailable native recording page size");
        }
        scratch = new byte[page];
        String root = context.getFilesDir().getCanonicalPath();
        if (reader) nativeBorrowInput(root, account, id, binding, video, budget, borrowed, voiceMemo, expected);
        else nativeBorrow(root, account, id, binding, video, budget, borrowed, voiceMemo);
    }

    public static RecordingOwnedFile borrow(Context context, String account, String id,
                                             String binding, boolean video, long budget,
                                             int originalAccountDescriptor) throws IOException {
        if (context == null) throw new IOException("Missing recording context");
        return new RecordingOwnedFile(context, account, id, binding, video, budget,
                                      originalAccountDescriptor, false, false, 0);
    }

    public static RecordingOwnedFile borrowVoiceMemo(Context context, String account, String id,
            String binding, long budget, int originalAccountDescriptor) throws IOException {
        if (context == null) throw new IOException("Missing recording context");
        return new RecordingOwnedFile(context, account, id, binding, false, budget,
                originalAccountDescriptor, false, true, 0);
    }

    public static RecordingOwnedFile borrowInput(Context context,String account,String id,
            String binding,boolean video,long budget,int originalAccountDescriptor,long expectedBytes) throws IOException {
        return borrowInput(context, account, id, binding, video, budget,
                originalAccountDescriptor, expectedBytes, false);
    }

    public static RecordingOwnedFile borrowInput(Context context, String account, String id,
            String binding, boolean video, long budget, int originalAccountDescriptor,
            long expectedBytes, boolean voiceMemo) throws IOException {
        if (context == null || video && voiceMemo) throw new IOException("Invalid recording read purpose");
        return new RecordingOwnedFile(context, account, id, binding, video, budget,
                originalAccountDescriptor, true, voiceMemo, expectedBytes);
    }

    /** Positional bounded IO only; caller owns its separate reader admission. */
    public synchronized int readAt(long at,byte[] bytes,int offset,int count) throws IOException {
        live();
        try {
            if(!reader||at<0||bytes==null||offset<0||count<0||offset>bytes.length||count>bytes.length-offset)
                throw new IOException("Invalid closed recording read");
            if(count==0)return 0;
            int received=nativeRead(at,bytes,offset,Math.min(count,scratch.length));
            if(received<0||received>Math.min(count,scratch.length))throw new IOException("Invalid recording read progress");
            return received==0?-1:received;
        } catch(IOException|RuntimeException|Error error) {failed=true;throw error;}
    }

    public int readBlockSize() { return scratch.length; }

    private void live() throws IOException {
        if (!prepared || sealed || failed) throw new IOException("Recording file retired");
    }

    public synchronized void prepare(String requestedPath) throws IOException {
        if (prepared || sealed || failed) throw new IOException("Recording file already prepared");
        try {
            nativePrepare(requestedPath);
            prepared = true;
        } catch (IOException | RuntimeException | Error error) {
            failed = true;
            throw error;
        }
    }

    @Override public synchronized long position() throws IOException {
        live();
        try { return nativeValue(false); }
        catch (IOException | RuntimeException | Error error) { failed = true; throw error; }
    }

    @Override public synchronized long size() throws IOException {
        live();
        try { return nativeValue(true); }
        catch (IOException | RuntimeException | Error error) { failed = true; throw error; }
    }

    @Override public synchronized int append(ByteBuffer bytes) throws IOException {
        return write(bytes, 0, false);
    }

    @Override public synchronized int patch(long offset, ByteBuffer bytes) throws IOException {
        return write(bytes, offset, true);
    }

    private int write(ByteBuffer bytes, long offset, boolean patch) throws IOException {
        live();
        try {
            if (bytes == null || offset < 0) throw new IOException("Invalid recording write");
            if (!bytes.hasRemaining()) return 0;
            int count = Math.min(bytes.remaining(), scratch.length);
            bytes.duplicate().get(scratch, 0, count);
            int written = nativeWrite(scratch, count, offset, patch);
            if (written <= 0 || written > count) throw new IOException("Invalid recording progress");
            bytes.position(bytes.position() + written);
            return written;
        } catch (IOException | RuntimeException | Error error) {
            failed = true;
            throw error;
        }
    }

    /** Call only after the original muxer and every producer have drained.
     * A false release remains false permanently; retry never closes a recycled fd.
     */
    public synchronized Closed finish(boolean containerFinalized) {
        if (!sealed) {
            closedBits = nativeFinish(containerFinalized && prepared && !failed);
            sealed = true;
        }
        return new Closed((closedBits & 1) != 0, (closedBits & 2) != 0, closedBits >>> 2);
    }

    public static final class Closed {
        public final boolean released, valid;
        public final long bytes;
        private Closed(boolean released, boolean valid, long bytes) {
            this.released = released; this.valid = valid; this.bytes = bytes;
        }
    }

    private static native int nativePageSize();
    private native void nativeBorrow(String root, String account, String id, String binding,
                                     boolean video, long budget, int borrowed, boolean voiceMemo) throws IOException;
    private native void nativeBorrowInput(String root,String account,String id,String binding,
        boolean video,long budget,int borrowed,boolean voiceMemo,long expectedBytes) throws IOException;
    private native int nativeRead(long at,byte[] bytes,int offset,int count) throws IOException;
    private native void nativePrepare(String path) throws IOException;
    private native long nativeValue(boolean size) throws IOException;
    private native int nativeWrite(byte[] bytes, int count, long offset, boolean patch) throws IOException;
    private native long nativeFinish(boolean finalized);
}

package fr.pmietlicki.nonetchat.monitor;

import com.cloudwebrtc.webrtc.record.RecordingAdmission;
import com.cloudwebrtc.webrtc.record.RecordingCloseGate;
import java.io.IOException;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** One indexed native inspection, not an IPC/file/player authority.
 * Duplicate the original account descriptor synchronously before scheduling IO.
 * All replies are cached and require real extractor/source/file closure. */
public final class RecordingInspectionJob {
    public interface Loan {RecordingOwnedFile borrow()throws Exception;}
    public interface Reader extends RecordingMediaInspection.Reader {
        void prepare()throws Exception;
        void finish()throws Exception;
        boolean closed();
    }
    interface ReaderFactory {Reader create(RecordingOwnedDataSource source);}
    public static final class MemoRecovery {
        public final long sourceBytes;
        public final String sha256;
        private final long[] durationOffsets;
        private final byte[] durationBytes;

        private MemoRecovery(long sourceBytes, String sha256, RecordingClosedMp4Header.MemoPrefix prefix) {
            this.sourceBytes = sourceBytes;
            this.sha256 = sha256;
            durationOffsets = prefix.durationOffsets();
            durationBytes = prefix.durationBytes();
        }

        public long[] durationOffsets() { return durationOffsets.clone(); }
        public byte[] durationBytes() { return durationBytes.clone(); }
    }

    public static final class State {
        public final boolean released,failed;
        public final RecordingMediaInspection.Result media;
        public final String sha256;
        public final MemoRecovery memoRecovery;
        State(boolean released,boolean failed,RecordingMediaInspection.Result media,String sha256,
              MemoRecovery memoRecovery) {
            this.released=released;this.failed=failed;this.media=media;this.sha256=sha256;
            this.memoRecovery = memoRecovery;
        }
    }
    private final String path;
    private final long expectedBytes;
    private final boolean video;
    private final byte[] expectedHash;
    private final ReaderFactory readers;
    private final boolean recoverMemo;
    private final AtomicBoolean cancelled=new AtomicBoolean(),failed=new AtomicBoolean(),ended=new AtomicBoolean();
    // 0 indexed,1 synchronous loan,2 queued,3 actual IO,4 cancelled before IO.
    private final AtomicInteger phase=new AtomicInteger();
    private final RecordingAdmission startup=new RecordingAdmission();
    private final RecordingAdmission.Entry entry=startup.enter();
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final CompletableFuture<State> opening=new CompletableFuture<>();
    private final RecordingCloseGate closing;
    private volatile RecordingOwnedFile file;
    private volatile RecordingOwnedDataSource source;
    private volatile Reader reader;
    private volatile RecordingMediaInspection.Result inspected;
    private volatile byte[] hash;
    private volatile MemoRecovery memoRecovery;
    private volatile State terminal;

    public RecordingInspectionJob(String path,long bytes,boolean video,byte[] expectedHash) {
        this(path,bytes,video,expectedHash,RecordingMediaReader::new);
    }
    RecordingInspectionJob(String path,long bytes,boolean video,byte[] expectedHash,ReaderFactory readers) {
        this(path, bytes, video, expectedHash, readers, false);
    }
    public static RecordingInspectionJob recoverVoiceMemo(String path, long bytes, byte[] expectedHash) {
        return new RecordingInspectionJob(path, bytes, false, expectedHash, RecordingMediaReader::new, true);
    }
    private RecordingInspectionJob(String path, long bytes, boolean video, byte[] expectedHash,
                                    ReaderFactory readers, boolean recoverMemo) {
        if(path==null||bytes<=0||bytes>RecordingFragmentChannel.MAX_FILE_BYTES||expectedHash==null||expectedHash.length!=32||readers==null)
            throw new IllegalArgumentException("Missing original inspection intent");
        this.path=path;expectedBytes=bytes;this.video=video;this.expectedHash=expectedHash.clone();this.readers=readers;
        this.recoverMemo = recoverMemo;
        closing=new RecordingCloseGate(new RecordingCloseGate.Attempt(){
            public void close()throws Exception{closeOriginals();}
            public boolean released(){return terminal!=null&&terminal.released;}
        });
    }
    public CompletableFuture<State> begin(Loan loan) {
        if(!phase.compareAndSet(0,1))return opening;
        try {
            current();file=loan.borrow();current();
            if(!phase.compareAndSet(1,2))throw new IOException("Inspection startup retired");
            worker.execute(this::inspectOriginal);
        }catch(Throwable error){failed.set(true);if(phase.compareAndSet(1,4)||phase.compareAndSet(2,4))endStartup();retire();}
        return opening;
    }
    private boolean permitted(){return !cancelled.get()&&!failed.get();}
    private void current()throws IOException{if(!permitted())throw new IOException("Recording inspection retired");}
    private void endStartup(){if(ended.compareAndSet(false,true))entry.close();}
    private void inspectOriginal() {
        if(!phase.compareAndSet(2,3))return;
        try {
            current();file.prepare(path);current();
            byte[] before=RecordingFileHash.digest(file,expectedBytes,this::permitted);
            if(!MessageDigest.isEqual(before,expectedHash))throw new IOException("Closed recording hash changed");
            source=new RecordingOwnedDataSource(file,expectedBytes,this::permitted);
            RecordingMediaInspection.Result media = recoverMemo ? inspectMemoPrefix() : inspectMedia();
            byte[] after=RecordingFileHash.digest(file,expectedBytes,this::permitted);
            current();if(!MessageDigest.isEqual(before,after))throw new IOException("Recording changed during inspection");
            inspected=media;hash=after;
        }catch(Throwable error){failed.set(true);}
        finally{endStartup();requestClose();}
    }
    private RecordingMediaInspection.Result inspectMedia() throws Exception {
        reader=readers.create(source);current();reader.prepare();current();
        return RecordingMediaInspection.inspect(expectedBytes,video,reader,this::permitted);
    }
    private RecordingMediaInspection.Result inspectMemoPrefix() throws Exception {
        RecordingOwnedDataSource original = source;
        RecordingClosedMp4Header.MemoPrefix prefix = RecordingClosedFragmentReader.findMemoPrefix(
            new RecordingClosedMp4Header.OriginalInput() {
                public long size() throws IOException { return original.getSize(); }
                public int readAt(long at, byte[] output, int offset, int count) throws IOException {
                    return original.readAt(at, output, offset, count);
                }
            }, this::permitted);
        RecordingMediaInspection.Result media =
            RecordingClosedFragmentReader.inspectMemoPrefix(prefix, this::permitted);
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[file.readBlockSize()];
        for (long at = 0; at < media.bytes;) {
            int limit = (int) Math.min(buffer.length, media.bytes - at);
            int read = prefix.readAt(at, buffer, 0, limit);
            sha256.update(buffer, 0, read);
            at += read;
        }
        current();
        memoRecovery = new MemoRecovery(expectedBytes, hex(sha256.digest()), prefix);
        return media;
    }
    private static String hex(byte[] digest) {
        return String.format(Locale.ROOT, "%064x", new BigInteger(1, digest));
    }
    private void retire() {
        cancelled.set(true);startup.retire();
        if(phase.compareAndSet(0,4)||phase.compareAndSet(2,4))endStartup();
        RecordingOwnedDataSource exact=source;if(exact!=null)exact.close();
        requestClose();
    }
    private void requestClose(){closing.close((error,released)->settled(error));}
    private void settled(Exception error){if(error!=null)failed.set(true);opening.complete(state());}
    public CompletableFuture<State> stop() {
        retire();CompletableFuture<State> result=new CompletableFuture<>();
        closing.close((error,released)->{settled(error);result.complete(state());});return result;
    }
    public State state(){State done=terminal;return done!=null?done:new State(false,failed.get()||cancelled.get(),null,null,null);}
    private void closeOriginals()throws Exception {
        startup.retire();startup.drain();
        RecordingOwnedDataSource bytes=source;if(bytes!=null)bytes.close();
        Reader exact=reader;
        if(exact!=null){exact.finish();if(!exact.closed())throw new IOException("Original extractor remains owned");reader=null;}
        if(bytes!=null){bytes.drain();source=null;}
        boolean valid=!cancelled.get()&&!failed.get()&&inspected!=null&&hash!=null&&(!recoverMemo||memoRecovery!=null);
        RecordingOwnedFile physical=file;
        if(physical!=null){RecordingOwnedFile.Closed closed=physical.finish(valid);
            if(!closed.released)throw new IOException("Original recording file remains owned");
            valid=valid&&closed.valid;file=null;
        }else valid=false;
        worker.shutdown();
        valid = valid && permitted();
        terminal=new State(true,!valid,valid?inspected:null,valid?hex(hash):null,valid?memoRecovery:null);
    }
}

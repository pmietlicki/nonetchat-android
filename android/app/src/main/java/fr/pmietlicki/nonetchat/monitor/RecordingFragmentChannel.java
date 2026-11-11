package fr.pmietlicki.nonetchat.monitor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.WritableByteChannel;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Bounded stream adapter for the pinned Media3 fragmented recording profile.
 * The owner serializes admission, muxer writes and retirement off the UI thread.
 * This class borrows an already authorized new file; it never opens a path or
 * closes that physical owner. A format prefix is not a native closure proof.
 */
public final class RecordingFragmentChannel implements WritableByteChannel {
    // MonitorRecording.maxAccountBytes / FileTransferLayout.maxNativeBytes.
    public static final long MAX_FILE_BYTES = 2_000_000_000L;

    public interface Physical {
        long position() throws IOException;
        long size() throws IOException;
        int append(ByteBuffer bytes) throws IOException;
        int patch(long offset, ByteBuffer bytes) throws IOException;
    }

    /** Container facts only; force/close/inspection/SQL remain the owner's work. */
    public static final class FormatPrefix {
        public final boolean present, byteLimit, durationLimit;
        public final long bytes;

        private FormatPrefix(boolean present, boolean byteLimit, boolean durationLimit, long bytes) {
            this.present = present;
            this.byteLimit = byteLimit;
            this.durationLimit = durationLimit;
            this.bytes = bytes;
        }
    }

    private enum Stage { FTYP, MOOV, MOOF, MDAT, BODY }
    private final Physical file;
    private final long budget;
    private final RecordingFragmentTimeline timeline;
    private final int maxMoof;
    private final ByteBuffer header = ByteBuffer.allocate(8);
    private final IOException byteSignal = new IOException("Owned recording fragment limit");
    private final IOException durationSignal = new IOException("Owned recording duration limit");
    private IOException limitSignal = byteSignal;
    private ByteBuffer metadata;
    private RecordingFragmentTimeline.Plan plan;
    private Stage stage = Stage.FTYP;
    private long position, initializationEnd, bodyRemaining;
    private boolean closed, limited, inWrite;
    private Throwable hardFailure;
    private FormatPrefix finalized;

    public RecordingFragmentChannel(Physical file, long budget,
                                    RecordingFragmentTimeline.Track... tracks) throws IOException {
        require(file != null && budget > 0 && budget <= MAX_FILE_BYTES);
        require(file.position() == 0 && file.size() == 0);
        this.file = file;
        this.budget = budget;
        timeline = new RecordingFragmentTimeline(tracks);
        // mfhd + one tfhd/trun per track; all samples share MAX_PACKETS.
        maxMoof = 24 + tracks.length * 52 + RecordingFragmentTimeline.MAX_PACKETS * 12;
    }

    private static void require(boolean condition) throws IOException {
        if (!condition) throw new IOException("Unsupported native recording stream");
    }

    private void live() throws IOException {
        if (closed) throw new ClosedChannelException();
        if (hardFailure != null) throw new IOException("Recording stream retired", hardFailure);
        if (limited) throw limitSignal;
    }

    private void fail(Throwable error) {
        if (error != byteSignal && error != durationSignal) {
            if (hardFailure == null) hardFailure = error;
            timeline.fail();
        }
    }

    /** Keep the original owned packet charged until its complete fragment commits. */
    public void admit(int track, long timeUs, int bytes) throws IOException { admit(track, timeUs, bytes, null); }
    public void admit(int track, long timeUs, int bytes, Runnable retirement) throws IOException {
        try {
            live();
            require(!inWrite);
            timeline.admit(track, timeUs, bytes, retirement);
        } catch (IOException | RuntimeException | Error error) {
            if (timeline.isDurationLimitFailure(error)) durationQuota();
            fail(error);
            throw error;
        }
    }

    public void checkResidentSpan() throws IOException {
        try {
            live();
            timeline.checkResidentSpan();
        } catch (IOException | RuntimeException | Error error) {
            fail(error);
            throw error;
        }
    }

    /** The caller first drains/releases its actual original muxer. */
    public void releaseAdmittedPackets() throws IOException {
        require(closed && !inWrite);
        timeline.releaseAdmittedPackets();
    }

    public boolean hasCommittedFragment() { return timeline.hasCommittedFragment(); }

    public int pendingPackets() { return timeline.pendingPackets(); }
    public int pendingBytes() { return timeline.pendingBytes(); }

    /** Inspect wrapped SDK errors by identity, never by a message or error code. */
    public boolean isByteLimitFailure(Throwable error) {
        return limitSignal == byteSignal && isOwnLimitFailure(error);
    }
    public boolean isDurationLimitFailure(Throwable error) {
        return limitSignal == durationSignal && isOwnLimitFailure(error);
    }
    public boolean isOwnLimitFailure(Throwable error) {
        if (!limited) return false;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            for (Throwable current = error; current != null && seen.add(current); current = current.getCause()) {
                if (current == limitSignal) return true;
            }
        } catch (RuntimeException ignored) {
            // An uninspectable foreign exception cannot certify our own limit.
        }
        return false;
    }

    private void quota() throws IOException {
        positionUnchanged();
        limited = true;
        limitSignal = byteSignal;
        throw limitSignal;
    }

    private void durationQuota() throws IOException {
        try {
            positionUnchanged();
            limited = true;
            limitSignal = durationSignal;
            throw limitSignal;
        } catch (IOException | RuntimeException | Error error) {
            fail(error);
            throw error;
        }
    }

    private void positionUnchanged() throws IOException {
        require(file.position() == position && file.size() == position);
    }

    private void appendAll(ByteBuffer bytes) throws IOException {
        require(position <= budget && bytes.remaining() <= budget - position);
        while (bytes.hasRemaining()) {
            positionUnchanged();
            int before = bytes.position(), available = bytes.remaining();
            int count = file.append(bytes);
            require(count > 0 && count <= available && bytes.position() - before == count);
            position = Math.addExact(position, count);
            positionUnchanged();
        }
    }

    private static void take(ByteBuffer source, ByteBuffer destination) {
        int count = Math.min(source.remaining(), destination.remaining());
        ByteBuffer view = source.duplicate();
        view.limit(view.position() + count);
        destination.put(view);
        source.position(source.position() + count);
    }

    private void fullHeader() throws IOException {
        int length = header.getInt(0), kind = header.getInt(4);
        require(length >= 8);
        if (stage == Stage.MDAT) {
            require(kind == 0x6d646174 && plan != null && length - 8L == plan.payloadBytes);
            long pair = Math.addExact(plan.metadataBytes(), (long) length);
            if (pair > budget - position) quota();
            // Admission precedes the first physical moof byte, not only its body.
            bodyRemaining = plan.payloadBytes;
            appendAll(plan.bytes());
            header.flip();
            appendAll(header);
            header.clear();
            stage = Stage.BODY;
            return;
        }
        require((stage == Stage.FTYP && kind == 0x66747970 && length == 28) ||
                (stage == Stage.MOOV && kind == 0x6d6f6f76 && length <= RecordingFragmentTimeline.MAX_BYTES) ||
                (stage == Stage.MOOF && kind == 0x6d6f6f66 && length <= maxMoof));
        if (stage != Stage.MOOF && length > budget - position) quota();
        metadata = ByteBuffer.allocate(length);
        header.flip();
        metadata.put(header);
        header.clear();
    }

    private void fullMetadata() throws IOException {
        metadata.flip();
        byte[] bytes = metadata.array();
        if (stage == Stage.FTYP) {
            require(metadata.getInt(8) == 0x69736f6d && metadata.getInt(12) == 0x00020000 &&
                    metadata.getInt(16) == 0x69736f6d && metadata.getInt(20) == 0x69736f32 &&
                    metadata.getInt(24) == 0x6d703431);
            appendAll(metadata);
            stage = Stage.MOOV;
        } else if (stage == Stage.MOOV) {
            timeline.initialize(bytes, position);
            appendAll(metadata);
            initializationEnd = position;
            stage = Stage.MOOF;
        } else {
            plan = timeline.plan(bytes, position);
            stage = Stage.MDAT;
        }
        metadata = null;
    }

    @Override
    public int write(ByteBuffer bytes) throws IOException {
        boolean ownsWrite = false;
        try {
            live();
            require(!inWrite && bytes != null);
            inWrite = true;
            ownsWrite = true;
            int accepted = bytes.remaining();
            while (bytes.hasRemaining()) {
                if (stage == Stage.BODY) {
                    int count = (int) Math.min(bodyRemaining, bytes.remaining());
                    ByteBuffer view = bytes.slice();
                    view.limit(count);
                    try {
                        appendAll(view);
                    } finally {
                        bytes.position(bytes.position() + view.position());
                        bodyRemaining -= view.position();
                    }
                    if (bodyRemaining == 0) {
                        timeline.commit(plan, plan.payloadBytes);
                        plan = null;
                        stage = Stage.MOOF;
                    }
                } else if (metadata != null) {
                    take(bytes, metadata);
                    if (!metadata.hasRemaining()) fullMetadata();
                } else {
                    take(bytes, header);
                    if (!header.hasRemaining()) fullHeader();
                }
            }
            return accepted;
        } catch (IOException | RuntimeException | Error error) {
            if (timeline.isDurationLimitFailure(error)) durationQuota();
            fail(error);
            throw error;
        } finally {
            if (ownsWrite) inWrite = false;
        }
    }

    @Override
    public boolean isOpen() { return !closed; }

    /** Retires only this borrowed muxer channel, never the underlying file owner. */
    @Override
    public void close() throws IOException {
        if (inWrite) {
            IOException error = new IOException("Native recording write is still active");
            fail(error);
            throw error;
        }
        if (closed) return;
        closed = true;
        if (!limited && hardFailure == null &&
                (stage != Stage.MOOF || metadata != null || header.position() != 0)) {
            fail(new IOException("Incomplete original native stream"));
        }
    }

    /** Patch the same original new file after the muxer has positively retired. */
    public FormatPrefix finishFormat() throws IOException {
        require(closed && !inWrite);
        if (hardFailure != null) throw new IOException("Invalid recording completion", hardFailure);
        if (finalized != null) return finalized;
        try {
            positionUnchanged();
            if (!timeline.hasPrefix()) return finalized = new FormatPrefix(false, limited && limitSignal == byteSignal, limited && limitSignal == durationSignal, position);
            if (limited && limitSignal == durationSignal) timeline.sealDurationLimit();
            else if (limited) timeline.sealRefused(plan);
            else timeline.seal();
            for (RecordingFragmentTimeline.Patch patch : timeline.durationPatches()) {
                require(patch.offset <= initializationEnd - 4);
                ByteBuffer bytes = ByteBuffer.allocate(4).putInt((int) patch.value);
                bytes.flip();
                long offset = patch.offset;
                while (bytes.hasRemaining()) {
                    positionUnchanged();
                    int before = bytes.position(), available = bytes.remaining();
                    int count = file.patch(offset, bytes);
                    require(count > 0 && count <= available && bytes.position() - before == count);
                    offset += count;
                    positionUnchanged();
                }
            }
            return finalized = new FormatPrefix(true, limited && limitSignal == byteSignal, limited && limitSignal == durationSignal, position);
        } catch (IOException | RuntimeException | Error error) {
            fail(error);
            throw error;
        }
    }
}

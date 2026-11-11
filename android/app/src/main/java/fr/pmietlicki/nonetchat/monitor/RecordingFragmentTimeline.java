package fr.pmietlicki.nonetchat.monitor;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thread-confined admission for the pinned Media3 1.9.2 fragmented AAC/AVC profile.
 * No codec, file, capture, clock, playback or application authority is held here.
 *
 * Media3 FragmentedMp4Writer/Boxes omit tfdt and normalize each track separately.
 * Preserve the supplied common local epoch with cumulative decode times and
 * signed trun composition offsets. AOSP android15 MPEG4Source::read also needs
 * those offsets: it advances its own uint32 decode clock and ignores tfdt.
 * A plan retires no input until its entire matching mdat is positively committed.
 */
public final class RecordingFragmentTimeline {
    // Existing RecordingCaptureBudget / native local_{pcm,video}_queue bounds.
    public static final int MAX_PACKETS = 200;
    public static final int MAX_BYTES = 10 * 1024 * 1024;
    public static final long MAX_SPAN_US = 1_000_000L;
    // Existing catalogue/Pixel Recorder bound; native uint32 clocks may end sooner.
    public static final long MAX_DURATION_US = 18L * 60 * 60 * 1_000_000;
    private static final long U32 = 0xffff_ffffL;
    private static final int MOOV = tag("moov"), MVHD = tag("mvhd"), TRAK = tag("trak"),
            MDIA = tag("mdia"), TKHD = tag("tkhd"), MDHD = tag("mdhd"),
            HDLR = tag("hdlr"), MINF = tag("minf"), DINF = tag("dinf"),
            DREF = tag("dref"), STBL = tag("stbl"), MVEX = tag("mvex"),
            MOOF = tag("moof"), MFHD = tag("mfhd"), TRAF = tag("traf"),
            TFHD = tag("tfhd"), TRUN = tag("trun"), TFDT = tag("tfdt");

    public static final class Track {
        public final int id;
        public final long scale;
        public final boolean video;

        public Track(int id, long scale, boolean video) {
            require(id > 0 && scale > 0 && scale <= U32);
            this.id = id;
            this.scale = scale;
            this.video = video;
        }
    }

    public static final class Patch {
        public final long offset, value;
        private Patch(long offset, long value) {
            require(offset >= 0 && value >= 0 && value <= U32);
            this.offset = offset;
            this.value = value;
        }
    }

    /** Immutable description. Identity, rather than a received numeric ID, binds commit. */
    public static final class Plan {
        private final RecordingFragmentTimeline owner;
        private final byte[] moof;
        private final int[] counts;
        private final long[] decoded, ends;
        private final long logicalEnd, physicalEnd;
        public final long payloadBytes;

        private Plan(RecordingFragmentTimeline owner, byte[] moof, int[] counts,
                     long[] decoded, long[] ends, long payloadBytes, long logicalEnd, long physicalEnd) {
            this.owner = owner;
            this.moof = moof;
            this.counts = counts;
            this.decoded = decoded;
            this.ends = ends;
            this.payloadBytes = payloadBytes;
            this.logicalEnd = logicalEnd;
            this.physicalEnd = physicalEnd;
        }

        public ByteBuffer bytes() { return ByteBuffer.wrap(moof).asReadOnlyBuffer(); }
        public int metadataBytes() { return moof.length; }
    }

    private static final class Sample {
        final long us;
        final int bytes;
        final Runnable retirement;
        Sample(long us, int bytes, Runnable retirement) { this.us = us; this.bytes = bytes; this.retirement = retirement; }
        void retire() { if (retirement != null) retirement.run(); }
    }

    private static final class State {
        final Track spec;
        final ArrayDeque<Sample> samples = new ArrayDeque<>();
        long lastUs = -1, decodeTicks, endTicks, mediaDurationOffset, trackDurationOffset, committedSamples;
        State(Track spec) { this.spec = spec; }
    }

    private static final class Box {
        final int at, size, kind;
        Box(int at, int size, int kind) { this.at = at; this.size = size; this.kind = kind; }
        int end() { return at + size; }
    }

    private final LinkedHashMap<Integer, State> tracks = new LinkedHashMap<>();
    private long movieScale, movieDurationOffset, initializationEnd, logicalPosition, physicalPosition, nextSequence = 1;
    private int pendingPackets, pendingBytes;
    private boolean initialized, committed, sealed, failed, durationLimited;
    private Plan pending;
    private static final class DurationLimit extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        DurationLimit() { super("Owned recording duration limit"); }
    }
    private final DurationLimit durationSignal = new DurationLimit();
    private void durationLimit() { durationLimited = true; throw durationSignal; }
    public boolean isDurationLimitFailure(Throwable error) {
        return durationLimited && error == durationSignal;
    }

    public RecordingFragmentTimeline(Track... specs) {
        require(specs != null && specs.length >= 1 && specs.length <= 2);
        int audio = 0, video = 0;
        for (Track spec : specs) {
            require(spec != null && !tracks.containsKey(spec.id));
            tracks.put(spec.id, new State(spec));
            if (spec.video) video++; else audio++;
        }
        require(audio == 1 && video == specs.length - 1);
    }

    private static int tag(String value) {
        return value.charAt(0) << 24 | value.charAt(1) << 16 |
                value.charAt(2) << 8 | value.charAt(3);
    }

    private static void require(boolean value) {
        if (!value) throw new IllegalStateException("Unsupported local recording fragment");
    }

    private void live() { require(!sealed && !failed && !durationLimited); }

    /** Caller owns a copy before passing it to the synchronous muxer. */
    public void admit(int track, long presentationUs, int bytes) { admit(track, presentationUs, bytes, null); }
    public void admit(int track, long presentationUs, int bytes, Runnable retirement) {
        try { admitImpl(track, presentationUs, bytes, retirement); }
        catch (RuntimeException | Error error) { if (error != durationSignal) failed = true; throw error; }
    }

    private void admitImpl(int track, long presentationUs, int bytes, Runnable retirement) {
        live();
        State state = tracks.get(track);
        require(pending == null && state != null && presentationUs >= 0 &&
                presentationUs >= state.lastUs &&
                bytes > 0 && pendingPackets < MAX_PACKETS && bytes <= MAX_BYTES - pendingBytes);
        if (presentationUs > MAX_DURATION_US || ticks(presentationUs, state.spec.scale) > U32)
            durationLimit();
        state.samples.addLast(new Sample(presentationUs, bytes, retirement));
        state.lastUs = presentationUs;
        pendingPackets++;
        pendingBytes += bytes;
    }

    /**
     * Check after synchronous writeSampleData: a keyframe may first drain the
     * previous GOP. Bootstrap retains the existing count/byte bounds until the
     * first physical commit, just as RecordingMuxerGate's initial codec prefix.
     */
    public void checkResidentSpan() {
        try { checkResidentSpanImpl(); }
        catch (RuntimeException | Error error) { failed = true; throw error; }
    }

    private void checkResidentSpanImpl() {
        live();
        if (!committed) return;
        long first = Long.MAX_VALUE, last = 0;
        for (State state : tracks.values()) if (!state.samples.isEmpty()) {
            first = Math.min(first, state.samples.getFirst().us);
            last = Math.max(last, state.samples.getLast().us);
        }
        require(first == Long.MAX_VALUE || last - first < MAX_SPAN_US);
    }

    public boolean hasCommittedFragment() { return committed; }

    public int pendingPackets() { return pendingPackets; }
    public int pendingBytes() { return pendingBytes; }

    private static int word(byte[] bytes, int offset) {
        require(offset >= 0 && offset <= bytes.length - 4);
        return ByteBuffer.wrap(bytes, offset, 4).getInt();
    }

    private static long unsigned(byte[] bytes, int offset) {
        return Integer.toUnsignedLong(word(bytes, offset));
    }

    private static void word(byte[] bytes, int offset, int value) {
        require(offset >= 0 && offset <= bytes.length - 4);
        ByteBuffer.wrap(bytes, offset, 4).putInt(value);
    }

    private static void wide(byte[] bytes, int offset, long value) {
        require(offset >= 0 && offset <= bytes.length - 8 && value >= 0);
        ByteBuffer.wrap(bytes, offset, 8).putLong(value);
    }

    private static List<Box> boxes(byte[] bytes, int from, int end, int maximum) {
        require(bytes != null && bytes.length <= MAX_BYTES && from >= 0 && from <= end && end <= bytes.length);
        List<Box> result = new ArrayList<>();
        for (int at = from; at < end;) {
            require(end - at >= 8 && result.size() < maximum);
            int size = word(bytes, at);
            // This exact native profile uses only explicit 32-bit box sizes.
            require(size >= 8 && size <= end - at);
            result.add(new Box(at, size, word(bytes, at + 4)));
            at += size;
        }
        return result;
    }

    private static List<Box> root(byte[] bytes, int kind, int maximum) {
        require(bytes != null && bytes.length >= 8 && bytes.length <= MAX_BYTES &&
                word(bytes, 0) == bytes.length && word(bytes, 4) == kind);
        return boxes(bytes, 8, bytes.length, maximum);
    }

    private static Box only(List<Box> boxes, int kind) {
        Box found = null;
        for (Box box : boxes) if (box.kind == kind) { require(found == null); found = box; }
        require(found != null);
        return found;
    }

    private static void kinds(List<Box> boxes, int... allowed) {
        for (Box box : boxes) {
            boolean known = false;
            for (int kind : allowed) known |= box.kind == kind;
            require(known);
        }
    }

    private static void selfContainedData(byte[] bytes, Box mediaInfo, boolean video) {
        List<Box> info = boxes(bytes, mediaInfo.at + 8, mediaInfo.end(), 3);
        int mediaHeader = tag(video ? "vmhd" : "smhd");
        kinds(info, mediaHeader, DINF, STBL);
        Box header = only(info, mediaHeader);
        require(header.size == (video ? 20 : 16) && word(bytes, header.at + 8) == 0);
        Box data = only(info, DINF);
        List<Box> references = boxes(bytes, data.at + 8, data.end(), 1);
        Box dref = only(references, DREF);
        require(dref.size == 28 && word(bytes, dref.at + 8) == 0 && word(bytes, dref.at + 12) == 1);
        List<Box> entries = boxes(bytes, dref.at + 16, dref.end(), 1);
        Box url = only(entries, tag("url "));
        require(url.size == 12 && word(bytes, url.at + 8) == 1);
        Box stbl = only(info, STBL);
        List<Box> tables = boxes(bytes, stbl.at + 8, stbl.end(), video ? 6 : 5);
        kinds(tables, tag("stsd"), tag("stts"), tag("stsz"), tag("stsc"), tag("stco"), tag("stss"));
        Box description = only(tables, tag("stsd"));
        require(description.size >= 32 && word(bytes, description.at + 8) == 0 && word(bytes, description.at + 12) == 1);
        List<Box> descriptions = boxes(bytes, description.at + 16, description.end(), 1);
        Box entry = only(descriptions, tag(video ? "avc1" : "mp4a"));
        require(entry.size >= 16 && (bytes[entry.at + 14] & 255) == 0 && (bytes[entry.at + 15] & 255) == 1);
        for (String name : new String[] {"stts", "stsz", "stsc", "stco"}) {
            Box table = only(tables, tag(name));
            require(table.size == (name.equals("stsz") ? 20 : 16) && word(bytes, table.at + 8) == 0 &&
                    word(bytes, table.at + 12) == 0 && (!name.equals("stsz") || word(bytes, table.at + 16) == 0));
        }
        if (video) {
            Box sync = only(tables, tag("stss"));
            require(sync.size == 16 && word(bytes, sync.at + 8) == 0 && word(bytes, sync.at + 12) == 0);
        } else require(tables.size() == 5);
    }

    public void initialize(byte[] moov, long absoluteOffset) {
        try { initializeImpl(moov, absoluteOffset); }
        catch (RuntimeException | Error error) { failed = true; throw error; }
    }

    private void initializeImpl(byte[] moov, long absoluteOffset) {
        live();
        require(!initialized && pending == null && absoluteOffset >= 0);
        List<Box> movie = root(moov, MOOV, tracks.size() + 2);
        kinds(movie, MVHD, TRAK, MVEX);
        Box mvhd = only(movie, MVHD);
        require(mvhd.size == 108 && word(moov, mvhd.at + 8) == 0 && unsigned(moov, mvhd.at + 24) == 0);
        long scale = unsigned(moov, mvhd.at + 20);
        require(scale > 0);
        Map<Integer, long[]> locations = new LinkedHashMap<>();
        for (Box track : movie) if (track.kind == TRAK) {
            List<Box> children = boxes(moov, track.at + 8, track.end(), 2);
            kinds(children, TKHD, MDIA);
            Box tkhd = only(children, TKHD), mdia = only(children, MDIA);
            require(tkhd.size == 92 && word(moov, tkhd.at + 8) == 7 && unsigned(moov, tkhd.at + 28) == 0);
            int id = word(moov, tkhd.at + 20);
            State state = tracks.get(id);
            require(state != null && !locations.containsKey(id));
            List<Box> media = boxes(moov, mdia.at + 8, mdia.end(), 3);
            kinds(media, MDHD, HDLR, MINF);
            Box mdhd = only(media, MDHD), handler = only(media, HDLR);
            require(mdhd.size == 32 && word(moov, mdhd.at + 8) == 0 && unsigned(moov, mdhd.at + 24) == 0 &&
                    unsigned(moov, mdhd.at + 20) == state.spec.scale);
            require(handler.size >= 32 && word(moov, handler.at + 8) == 0 &&
                    word(moov, handler.at + 16) == tag(state.spec.video ? "vide" : "soun"));
            selfContainedData(moov, only(media, MINF), state.spec.video);
            locations.put(id, new long[] {Math.addExact(absoluteOffset, mdhd.at + 24),
                    Math.addExact(absoluteOffset, tkhd.at + 28)});
        }
        require(locations.size() == tracks.size());
        Box mvex = only(movie, MVEX);
        List<Box> defaults = boxes(moov, mvex.at + 8, mvex.end(), tracks.size());
        require(defaults.size() == tracks.size());
        List<Integer> seen = new ArrayList<>();
        for (Box trex : defaults) {
            int id = word(moov, trex.at + 12);
            require(trex.kind == tag("trex") && trex.size == 32 && word(moov, trex.at + 8) == 0 &&
                    tracks.containsKey(id) && !seen.contains(id) && word(moov, trex.at + 16) == 1 &&
                    word(moov, trex.at + 20) == 0 && word(moov, trex.at + 24) == 0 && word(moov, trex.at + 28) == 0);
            seen.add(id);
        }
        long end = Math.addExact(absoluteOffset, moov.length);
        long durationOffset = Math.addExact(absoluteOffset, mvhd.at + 24);
        for (Map.Entry<Integer, long[]> entry : locations.entrySet()) {
            State state = tracks.get(entry.getKey());
            state.mediaDurationOffset = entry.getValue()[0];
            state.trackDurationOffset = entry.getValue()[1];
        }
        movieScale = scale;
        movieDurationOffset = durationOffset;
        initializationEnd = end;
        logicalPosition = physicalPosition = end;
        initialized = true;
    }

    private static long ticks(long us, long scale) {
        return Math.addExact(Math.multiplyExact(us / 1_000_000, scale),
                Math.multiplyExact(us % 1_000_000, scale) / 1_000_000);
    }

    public Plan plan(byte[] moof, long physicalStart) {
        try { return planImpl(moof, physicalStart); }
        catch (RuntimeException | Error error) { if (error != durationSignal) failed = true; throw error; }
    }

    private Plan planImpl(byte[] moof, long physicalStart) {
        live();
        require(initialized && pending == null && physicalStart == physicalPosition && physicalStart >= initializationEnd);
        if (nextSequence > U32) durationLimit();
        List<Box> children = root(moof, MOOF, tracks.size() + 1);
        kinds(children, MFHD, TRAF);
        Box mfhd = only(children, MFHD);
        require(mfhd.size == 16 && word(moof, mfhd.at + 8) == 0 && unsigned(moof, mfhd.at + 12) == nextSequence);
        int count = 0, fragments = 0;
        for (Box child : children) if (child.kind == TRAF) {
            fragments++;
            List<Box> fields = boxes(moof, child.at + 8, child.end(), 2);
            kinds(fields, TFHD, TRUN);
            Box run = only(fields, TRUN);
            require(run.size >= 20 && word(moof, run.at + 8) == 0x01000701);
            int samples = word(moof, run.at + 12);
            require(samples > 0 && samples <= MAX_PACKETS - count && run.size == 20 + samples * 12);
            count += samples;
        }
        require(fragments > 0 && fragments <= tracks.size());
        int extra = fragments * 20 + count * 4;
        require(moof.length <= MAX_BYTES - extra);
        ByteArrayOutputStream output = new ByteArrayOutputStream(moof.length + extra);
        byte[] header = new byte[8]; word(header, 0, moof.length + extra); word(header, 4, MOOF);
        output.write(header, 0, header.length);
        int[] counts = new int[tracks.size()];
        long[] decode = new long[tracks.size()], ends = new long[tracks.size()];
        int slot = 0;
        for (State state : tracks.values()) { decode[slot] = state.decodeTicks; ends[slot++] = state.endTicks; }
        long payload = 0;
        for (Box child : children) {
            if (child.kind == MFHD) { output.write(moof, child.at, child.size); continue; }
            List<Box> fields = boxes(moof, child.at + 8, child.end(), 2);
            Box tfhd = only(fields, TFHD), run = only(fields, TRUN);
            require(tfhd.size == 24 && word(moof, tfhd.at + 8) == 1 &&
                    ByteBuffer.wrap(moof, tfhd.at + 16, 8).getLong() == logicalPosition);
            int id = word(moof, tfhd.at + 12);
            State state = tracks.get(id);
            require(state != null);
            slot = new ArrayList<>(tracks.keySet()).indexOf(id);
            require(counts[slot] == 0);
            int samples = word(moof, run.at + 12);
            require(samples <= state.samples.size());
            Sample[] stamps = state.samples.toArray(new Sample[0]);
            counts[slot] = samples;
            int originalOffset = word(moof, run.at + 16);
            // Media3's borrowed channel counts its own unmodified metadata. Validate
            // relative media offsets below; bind the rewritten base to actual IO.
            require(originalOffset >= moof.length + 8 && originalOffset <= Integer.MAX_VALUE - extra);
            require(originalOffset == moof.length + 8 + payload);
            byte[] trackHeader = new byte[8];
            word(trackHeader, 0, child.size + 20 + samples * 4); word(trackHeader, 4, TRAF);
            output.write(trackHeader, 0, trackHeader.length);
            byte[] rewrittenTfhd = Arrays.copyOfRange(moof, tfhd.at, tfhd.end());
            wide(rewrittenTfhd, 16, physicalStart); output.write(rewrittenTfhd, 0, rewrittenTfhd.length);
            byte[] tfdt = new byte[20]; word(tfdt, 0, 20); word(tfdt, 4, TFDT);
            word(tfdt, 8, 0x01000000); wide(tfdt, 12, decode[slot]); output.write(tfdt, 0, tfdt.length);
            byte[] rewrittenRun = new byte[20 + samples * 16];
            System.arraycopy(moof, run.at, rewrittenRun, 0, 20);
            word(rewrittenRun, 0, rewrittenRun.length); word(rewrittenRun, 8, 0x01000f01);
            word(rewrittenRun, 16, originalOffset + extra);
            for (int sample = 0; sample < samples; sample++) {
                int at = run.at + 20 + sample * 12, to = 20 + sample * 16;
                long duration = unsigned(moof, at), size = unsigned(moof, at + 4);
                // Media3's one/two-AU fragments may end with duration zero.
                // Only the next already owned/charged original AU supplies the
                // exact interval; missing/reversed lookahead is still invalid.
                if (duration == 0 && sample == samples - 1 && samples <= 2 && sample + 1 < stamps.length)
                    duration = Math.subtractExact(ticks(stamps[sample + 1].us, state.spec.scale),
                            ticks(stamps[sample].us, state.spec.scale));
                require(duration > 0 && size > 0 && size <= MAX_BYTES);
                if (duration > U32) durationLimit();
                long wanted = ticks(stamps[sample].us, state.spec.scale);
                long offset = Math.subtractExact(wanted, decode[slot]);
                if (offset < Integer.MIN_VALUE || offset > Integer.MAX_VALUE) durationLimit();
                long end = Math.addExact(wanted, duration);
                decode[slot] = Math.addExact(decode[slot], duration);
                if (end > ticks(MAX_DURATION_US, state.spec.scale) || end > U32 || decode[slot] > U32)
                    durationLimit();
                ends[slot] = Math.max(ends[slot], end);
                payload = Math.addExact(payload, size);
                require(payload <= MAX_BYTES);
                System.arraycopy(moof, at, rewrittenRun, to, 12);
                word(rewrittenRun, to, (int) duration);
                word(rewrittenRun, to + 12, (int) offset);
            }
            output.write(rewrittenRun, 0, rewrittenRun.length);
        }
        byte[] rewritten = output.toByteArray();
        require(rewritten.length == moof.length + extra && count <= pendingPackets);
        long logicalEnd = Math.addExact(logicalPosition, Math.addExact(moof.length + 8L, payload));
        long physicalEnd = Math.addExact(physicalPosition, Math.addExact(rewritten.length + 8L, payload));
        pending = new Plan(this, rewritten, counts, decode, ends, payload, logicalEnd, physicalEnd);
        return pending;
    }

    public void commit(Plan plan, long positivelyWrittenPayloadBytes) {
        try { commitImpl(plan, positivelyWrittenPayloadBytes); }
        catch (RuntimeException | Error error) { failed = true; throw error; }
    }

    private void commitImpl(Plan plan, long positivelyWrittenPayloadBytes) {
        live();
        require(plan != null && plan.owner == this && pending == plan &&
                positivelyWrittenPayloadBytes == plan.payloadBytes);
        int slot = 0;
        for (State state : tracks.values()) {
            for (int sample = 0; sample < plan.counts[slot]; sample++) {
                state.samples.getFirst().retire();
                pendingBytes -= state.samples.removeFirst().bytes;
                pendingPackets--;
            }
            state.decodeTicks = plan.decoded[slot];
            state.endTicks = plan.ends[slot];
            state.committedSamples += plan.counts[slot++];
        }
        pending = null;
        committed = true;
        logicalPosition = plan.logicalEnd;
        physicalPosition = plan.physicalEnd;
        nextSequence++;
    }

    /** Seal only after the original muxer has synchronously drained/closed. */
    public void seal() { require(!failed && initialized && pending == null); sealed = true; }

    /** The original owned clock/representation limit preceded all bytes of the
     * refused fragment. Only the channel's positively retired muxer may seal. */
    public void sealDurationLimit() {
        require(!failed && initialized && durationLimited && pending == null);
        sealed = true;
    }

    /** The exact pair was refused before its first physical byte, by the owning channel. */
    public void sealRefused(Plan refused) {
        require(!failed && initialized && refused != null && refused.owner == this && pending == refused);
        sealed = true;
    }

    /** Trusted owner calls only after the original muxer has positively retired
     * and discarded every borrowed packet view. This grants no file validity.
     */
    public void releaseAdmittedPackets() {
        sealed = true;
        try {
            for (State state : tracks.values()) while (!state.samples.isEmpty()) {
                state.samples.getFirst().retire();
                pendingBytes -= state.samples.removeFirst().bytes; pendingPackets--;
            }
            pending = null;
        } catch (RuntimeException | Error error) { failed = true; throw error; }
    }

    /** Hard IO/format failures never become a normal quota completion. */
    public void fail() { failed = true; }

    public boolean hasPrefix() {
        if (!initialized || failed || !committed) return false;
        for (State state : tracks.values()) if (state.endTicks == 0 || state.committedSamples < 2) return false;
        return true;
    }

    private static long scaleCeil(long value, long from, long to) {
        long whole = Math.multiplyExact(value / from, to), fraction = Math.multiplyExact(value % from, to);
        return Math.addExact(whole, fraction / from + (fraction % from == 0 ? 0 : 1));
    }

    /** Patches for the same original new file, never an instruction to reopen a path. */
    public List<Patch> durationPatches() {
        require(sealed && hasPrefix());
        List<Patch> patches = new ArrayList<>();
        long duration = 0;
        for (State state : tracks.values()) {
            long movie = scaleCeil(state.endTicks, state.spec.scale, movieScale);
            duration = Math.max(duration, movie);
            patches.add(new Patch(state.mediaDurationOffset, state.endTicks));
            patches.add(new Patch(state.trackDurationOffset, movie));
        }
        patches.add(new Patch(movieDurationOffset, duration));
        return patches;
    }
}

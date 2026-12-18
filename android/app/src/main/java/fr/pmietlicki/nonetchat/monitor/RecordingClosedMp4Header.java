package fr.pmietlicki.nonetchat.monitor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Duration facts from the original closed Media3 recording, not an inspection
 * result or playback grant. This reads only the pinned local writer's profile.
 * Android vendor extractors may omit a duration that is present in mdhd.
 * No catalogue value, pathname, codec, capture or native resource is owned here.
 */
public final class RecordingClosedMp4Header {
    public interface OriginalInput {
        long size() throws IOException;
        int readAt(long at, byte[] output, int offset, int count) throws IOException;
    }

    private static final int FTYP = tag("ftyp"), MOOV = tag("moov"),
            MVHD = tag("mvhd"), TRAK = tag("trak"), MDIA = tag("mdia"),
            TKHD = tag("tkhd"), MDHD = tag("mdhd"), HDLR = tag("hdlr"),
            MINF = tag("minf"), DINF = tag("dinf"), DREF = tag("dref"), STBL = tag("stbl"),
            MVEX = tag("mvex"), TREX = tag("trex"),
            MOOF = tag("moof");

    private static final class Box {
        final long at, size;
        final int kind;
        Box(long at, long size, int kind) { this.at = at; this.size = size; this.kind = kind; }
        long end() { return Math.addExact(at, size); }
    }

    private static final class Track {
        final boolean video;
        final long durationUs, scale, durationTicks;
        final int rate, channels, width, height;
        Track(boolean video, long durationUs, int[] format, long scale, long durationTicks) {
            this.video = video; this.durationUs = durationUs; this.scale = scale; this.durationTicks = durationTicks;
            rate = format[0]; channels = format[1]; width = format[2]; height = format[3];
        }
    }

    private long fragmentsAt;
    private RecoveryDurations recovery;
    private final OriginalInput input;
    private final long bytes;
    private final Map<Integer, Track> tracks = new LinkedHashMap<>();

    private RecordingClosedMp4Header(OriginalInput input) throws IOException {
        require(input != null);
        this.input = input;
        bytes = input.size();
        require(bytes > 0 && bytes <= RecordingFragmentChannel.MAX_FILE_BYTES);
    }

    private static int tag(String value) {
        return value.charAt(0) << 24 | value.charAt(1) << 16 |
                value.charAt(2) << 8 | value.charAt(3);
    }
    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Closed recording duration unavailable");
    }
    private static int word(byte[] value, int at) { return ByteBuffer.wrap(value, at, 4).getInt(); }
    private static long unsigned(byte[] value, int at) { return Integer.toUnsignedLong(word(value, at)); }
    private static int small(byte[] value, int at) { return (value[at] & 255) << 8 | (value[at + 1] & 255); }

    // At most mvhd's fixed 108 bytes are allocated. All reads use the caller's
    // admitted original source; short reads progress, zero/EOF never spin.
    private byte[] read(long at, int count) throws IOException {
        require(at >= 0 && count > 0 && at <= bytes && count <= bytes - at);
        byte[] value = new byte[count];
        int done = 0;
        while (done < count) {
            int got = input.readAt(at + done, value, done, count - done);
            require(got > 0 && got <= count - done);
            done += got;
        }
        return value;
    }
    private Box box(long at, long end) throws IOException {
        require(at >= 0 && end <= bytes && at <= end && end - at >= 8);
        byte[] header = read(at, 8);
        long size = unsigned(header, 0);
        // The pinned writer emits explicit 32-bit sizes, never an EOF/large box.
        require(size >= 8 && size <= end - at);
        return new Box(at, size, word(header, 4));
    }
    private List<Box> children(Box parent, int maximum, int... kinds) throws IOException {
        return childrenFrom(parent, 8, maximum, kinds);
    }
    private List<Box> childrenFrom(Box parent, int skip, int maximum, int... kinds) throws IOException {
        require(skip >= 8 && skip <= parent.size);
        List<Box> result = new ArrayList<>();
        for (long at = parent.at + skip; at < parent.end();) {
            require(result.size() < maximum);
            Box child = box(at, parent.end());
            boolean allowed = false;
            for (int kind : kinds) allowed |= kind == child.kind;
            require(allowed);
            result.add(child);
            at = child.end();
        }
        return result;
    }
    private static Box only(List<Box> children, int kind) throws IOException {
        Box found = null;
        for (Box child : children) if (child.kind == kind) {
            require(found == null);
            found = child;
        }
        require(found != null);
        return found;
    }
    private byte[] fixed(Box box, int size, int flags) throws IOException {
        require(box.size == size);
        byte[] value = read(box.at, size);
        require(word(value, 8) == flags);
        return value;
    }
    private static long scaleCeil(long value, long from, long to) {
        long whole = Math.multiplyExact(value / from, to);
        long part = Math.multiplyExact(value % from, to);
        return Math.addExact(whole, part / from + (part % from == 0 ? 0 : 1));
    }

    // Match the same self-contained stsd profile as the original writer. A
    // provider's track-id is not the ISO track ID on every Android extractor.
    // One AAC and one AVC sample entry provide an unambiguous original binding.
    private int[] format(Box minf, boolean video) throws IOException {
        int mediaKind = tag(video ? "vmhd" : "smhd");
        List<Box> info = children(minf, 3, mediaKind, DINF, STBL);
        fixed(only(info, mediaKind), video ? 20 : 16, 0);
        Box dref = only(children(only(info, DINF), 1, DREF), DREF);
        byte[] reference = fixed(dref, 28, 0);
        require(word(reference, 12) == 1);
        Box url = only(childrenFrom(dref, 16, 1, tag("url ")), tag("url "));
        fixed(url, 12, 1);
        List<Box> tables = children(only(info, STBL), video ? 6 : 5,
                tag("stsd"), tag("stts"), tag("stsz"), tag("stsc"), tag("stco"), tag("stss"));
        Box stsd = only(tables, tag("stsd"));
        require(stsd.size >= 32);
        byte[] description = read(stsd.at, 16);
        require(word(description, 8) == 0 && word(description, 12) == 1);
        int codec = tag(video ? "avc1" : "mp4a");
        Box entry = only(childrenFrom(stsd, 16, 1, codec), codec);
        require(entry.size >= (video ? 86 : 36));
        byte[] sample = read(entry.at, video ? 86 : 36);
        require(small(sample, 14) == 1);
        int[] format = new int[4];
        if (video) {
            format[2] = small(sample, 32); format[3] = small(sample, 34);
            require(format[2] > 0 && format[3] > 0);
        } else {
            long rate = unsigned(sample, 32);
            require((rate & 0xffff) == 0 && rate >>> 16 > 0 &&
                    small(sample, 24) > 0 && small(sample, 24) <= 2 && small(sample, 26) == 16);
            format[0] = (int) (rate >>> 16); format[1] = small(sample, 24);
        }
        for (String name : new String[] {"stts", "stsz", "stsc", "stco"}) {
            byte[] table = fixed(only(tables, tag(name)), name.equals("stsz") ? 20 : 16, 0);
            require(word(table, 12) == 0 && (!name.equals("stsz") || word(table, 16) == 0));
        }
        if (video) require(word(fixed(only(tables, tag("stss")), 16, 0), 12) == 0);
        else require(tables.size() == 5);
        return format;
    }

    public static RecordingClosedMp4Header read(OriginalInput source, int expectedTracks) throws IOException {
        require(expectedTracks == 1 || expectedTracks == 2);
        RecordingClosedMp4Header header = new RecordingClosedMp4Header(source);
        header.prepare(expectedTracks, false);
        return header;
    }

    public static RecordingClosedMp4Header read(OriginalInput source) throws IOException {
        RecordingClosedMp4Header header = new RecordingClosedMp4Header(source);
        header.prepare(0, false);
        return header;
    }

    static RecordingClosedMp4Header readVoiceMemoPrefix(OriginalInput source) throws IOException {
        RecordingClosedMp4Header header = new RecordingClosedMp4Header(source);
        header.prepare(1, true);
        return header;
    }

    private void prepare(int expected, boolean recovering) throws IOException {
        Box ftyp = box(0, bytes);
        require(ftyp.kind == FTYP && ftyp.size == 28);
        byte[] brand = read(0, 28);
        require(word(brand, 8) == tag("isom") && word(brand, 12) == 0x00020000 &&
                word(brand, 16) == tag("isom") && word(brand, 20) == tag("iso2") &&
                word(brand, 24) == tag("mp41"));
        Box moov = box(ftyp.end(), bytes);
        require(moov.kind == MOOV && moov.size <= RecordingFragmentTimeline.MAX_BYTES);
        // One/two tracks plus mvhd/mvex: the same fixed local writer profile.
        List<Box> movie = children(moov, 4, MVHD, TRAK, MVEX);
        int count = 0;
        for (Box item : movie) if (item.kind == TRAK) count++;
        require((count == 1 || count == 2) && (expected == 0 || expected == count));
        Box movieHeader = only(movie, MVHD);
        byte[] mvhd = fixed(movieHeader, 108, 0);
        long movieScale = unsigned(mvhd, 20), movieDuration = unsigned(mvhd, 24);
        require(movieScale > 0 &&
                (recovering || movieDuration > 0 && movieDuration != 0xffff_ffffL));
        long maximum = 0;
        boolean audio = false, video = false;
        for (Box track : movie) if (track.kind == TRAK) {
            List<Box> fields = children(track, 2, TKHD, MDIA);
            Box trackHeader = only(fields, TKHD);
            byte[] tkhd = fixed(trackHeader, 92, 7);
            int id = word(tkhd, 20);
            require(id > 0 && !tracks.containsKey(id));
            List<Box> media = children(only(fields, MDIA), 3, MDHD, HDLR, MINF);
            Box mediaHeader = only(media, MDHD);
            byte[] mdhd = fixed(mediaHeader, 32, 0);
            long scale = unsigned(mdhd, 20), duration = unsigned(mdhd, 24);
            require(scale > 0);
            long micros = 0;
            if (recovering) {
                recovery = new RecoveryDurations(movieScale, scale,
                        new long[] {mediaHeader.at + 24, trackHeader.at + 28, movieHeader.at + 24},
                        new int[] {word(mdhd, 24), word(tkhd, 28), word(mvhd, 24)});
            } else {
                require(duration > 0 && duration != 0xffff_ffffL);
                micros = Math.multiplyExact(duration, 1_000_000L) / scale;
                require(micros > 0 && micros <= RecordingFragmentTimeline.MAX_DURATION_US);
                long movieTicks = scaleCeil(duration, scale, movieScale);
                require(movieTicks > 0 && movieTicks < 0xffff_ffffL && movieTicks == unsigned(tkhd, 28));
                maximum = Math.max(maximum, movieTicks);
            }
            Box hdlr = only(media, HDLR);
            require(hdlr.size >= 32);
            byte[] handler = read(hdlr.at, 20);
            require(word(handler, 8) == 0);
            boolean isVideo = word(handler, 16) == tag("vide");
            require(isVideo || word(handler, 16) == tag("soun"));
            require(isVideo ? !video && count == 2 : !audio);
            if (isVideo) video = true; else audio = true;
            int[] description = format(only(media, MINF), isVideo);
            if (recovering) {
                require(id == 1 && scale == 44_100 && description[0] == 44_100 &&
                        description[1] == 1);
            }
            tracks.put(id, new Track(isVideo, micros, description, scale, duration));
        }
        require(tracks.size() == count && audio && video == (count == 2) &&
                (recovering || maximum == movieDuration));
        List<Box> defaults = children(only(movie, MVEX), count, TREX);
        require(defaults.size() == count);
        List<Integer> ids = new ArrayList<>();
        for (Box entry : defaults) {
            byte[] trex = fixed(entry, 32, 0);
            int id = word(trex, 12);
            require(tracks.containsKey(id) && !ids.contains(id) && word(trex, 16) == 1 &&
                    word(trex, 20) == 0 && word(trex, 24) == 0 && word(trex, 28) == 0);
            ids.add(id);
        }
        if (!recovering) require(box(moov.end(), bytes).kind == MOOF);
        fragmentsAt = moov.end();
    }

    /**
     * A read-only view over the same source. Only overlapped duration bytes are
     * replaced, and no byte from an unfinished fragment is exposed.
     */
    MemoPrefix recoveredVoiceMemo(long endTicks, long prefixBytes) throws IOException {
        RecoveryDurations original = recovery;
        require(original != null && endTicks > 0 && endTicks < 0xffff_ffffL &&
                prefixBytes > fragmentsAt && prefixBytes <= bytes);
        long movieTicks = scaleCeil(endTicks, original.mediaScale, original.movieScale);
        require(movieTicks > 0 && movieTicks < 0xffff_ffffL);
        byte[] replacement = ByteBuffer.allocate(12)
                .putInt((int) endTicks).putInt((int) movieTicks).putInt((int) movieTicks).array();
        require(original.possibleInterruptedPatch(replacement));
        return new MemoPrefix(prefixBytes, original.offsets, replacement);
    }

    final class MemoPrefix implements OriginalInput {
        private final long prefixBytes;
        private final long[] offsets;
        private final byte[] replacement;

        private MemoPrefix(long prefixBytes, long[] offsets, byte[] replacement) {
            this.prefixBytes = prefixBytes;
            this.offsets = offsets.clone();
            this.replacement = replacement;
        }

        long[] durationOffsets() { return offsets.clone(); }
        byte[] durationBytes() { return replacement.clone(); }

        @Override
        public long size() throws IOException {
            require(input.size() == bytes);
            return prefixBytes;
        }

        @Override
        public int readAt(long at, byte[] output, int offset, int count) throws IOException {
            size(); // This view never adopts a changed source length.
            require(at >= 0 && offset >= 0 && count >= 0 &&
                    offset <= output.length && count <= output.length - offset);
            if (count == 0) return 0;
            if (at >= prefixBytes) return -1;
            int limit = (int) Math.min(count, prefixBytes - at);
            int read = input.readAt(at, output, offset, limit);
            require(read > 0 && read <= limit);
            for (int i = 0; i < offsets.length; i++) {
                long start = offsets[i];
                long first = Math.max(start, at), last = Math.min(start + 4, at + read);
                if (first < last) {
                    System.arraycopy(replacement, i * 4 + (int) (first - start),
                            output, offset + (int) (first - at), (int) (last - first));
                }
            }
            return read;
        }
    }

    private static final class RecoveryDurations {
        final long movieScale, mediaScale;
        final long[] offsets;
        final int[] previous;

        RecoveryDurations(long movieScale, long mediaScale, long[] offsets, int[] previous) {
            this.movieScale = movieScale;
            this.mediaScale = mediaScale;
            this.offsets = offsets;
            this.previous = previous;
        }

        // Media3 starts all three words at zero. finishFormat writes media,
        // track, then movie duration, advancing even on a short physical write.
        boolean possibleInterruptedPatch(byte[] replacement) {
            boolean unwritten = false;
            for (int i = 0; i < replacement.length; i++) {
                byte observed = (byte) (previous[i / 4] >>> (24 - 8 * (i % 4)));
                if (observed != replacement[i]) unwritten = true;
                if (unwritten && observed != 0) return false;
            }
            return true;
        }
    }

    public static final class Description {
        public final int id; public final boolean video;
        public final long scale, durationTicks, durationUs;
        public final int rate, channels, width, height;
        private Description(int id, Track track) {
            this.id=id;video=track.video;scale=track.scale;durationTicks=track.durationTicks;
            durationUs=track.durationUs;rate=track.rate;channels=track.channels;
            width=track.width;height=track.height;
        }
    }
    public List<Description> descriptions() {
        List<Description> values=new ArrayList<>();
        for(Map.Entry<Integer,Track> entry:tracks.entrySet())
            values.add(new Description(entry.getKey(),entry.getValue()));
        return values;
    }
    public long firstFragmentAt() { return fragmentsAt; }

    /** The caller still checks sample progression and both original SHA values. */
    public long durationUs(int trackId, String mime) throws IOException {
        Track track = tracks.get(trackId);
        require(track != null && (track.video ? "video/avc" : "audio/mp4a-latm").equals(mime));
        return track.durationUs;
    }

    /** Bind the native format to the unique original sample entry, including
     * its profile dimensions. No provider index/ID becomes file authority. */
    public long durationUsForFormat(String mime, int rate, int channels, int width, int height) throws IOException {
        Track found = null;
        for (Track track : tracks.values()) {
            if (!(track.video ? "video/avc" : "audio/mp4a-latm").equals(mime)) continue;
            require(found == null);
            require(track.video ? track.width == width && track.height == height :
                    track.rate == rate && track.channels == channels);
            found = track;
        }
        require(found != null);
        return found.durationUs;
    }
}

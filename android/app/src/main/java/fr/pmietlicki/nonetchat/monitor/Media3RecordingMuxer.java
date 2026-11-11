package fr.pmietlicki.nonetchat.monitor;

import android.media.MediaCodec;
import android.media.MediaFormat;

import androidx.media3.common.Format;
import androidx.media3.muxer.BufferInfo;
import androidx.media3.muxer.FragmentedMp4Muxer;

import com.cloudwebrtc.webrtc.record.RecordingCaptureBudget;
import com.cloudwebrtc.webrtc.record.RecordingMuxer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Pinned Media3 adapter: existing SDK encoders and the original physical file. */
@androidx.media3.common.util.UnstableApi
public final class Media3RecordingMuxer implements RecordingMuxer {
    private static final class Track {
        final Format format;
        final boolean video;
        final int id;
        final long scale;
        final ArrayDeque<Packet> incoming = new ArrayDeque<>();
        boolean received, eosSent, audioContiguous = true;
        long first, last, previous;
        int observed, pending;

        Track(Format format, boolean video, int id, long scale) {
            this.format = format;
            this.video = video;
            this.id = id;
            this.scale = scale;
        }
    }

    private static final class Packet {
        final Track track;
        final ByteBuffer bytes;
        final long pts;
        final int flags;
        final RecordingCaptureBudget.Lease charge;
        boolean admitted;

        Packet(
                Track track,
                ByteBuffer bytes,
                long pts,
                int flags,
                RecordingCaptureBudget.Lease charge) {
            this.track = track;
            this.bytes = bytes;
            this.pts = pts;
            this.flags = flags;
            this.charge = charge;
        }
    }

    private final RecordingFragmentChannel.Physical file;
    private final long budget;
    private final boolean withVideo;
    private final Runnable onLimit;
    private final List<Track> tracks = new ArrayList<>();
    private RecordingFragmentChannel channel;
    private FragmentedMp4Muxer muxer;
    private RecordingFragmentChannel.FormatPrefix prefix;
    private boolean started, epochBound, limited, closeAttempted, muxerRetired, released;
    private long epoch;
    private Exception hardFailure;
    private String normalCompletion;
    private int peakCount, peakBytes;

    public Media3RecordingMuxer(
            RecordingFragmentChannel.Physical file,
            long budget,
            boolean video,
            Runnable onLimit) {
        if (file == null || budget <= 0 || budget > 2000000000L || onLimit == null)
            throw new IllegalArgumentException("Missing original recording owner");
        this.file = file;
        this.budget = budget;
        this.withVideo = video;
        this.onLimit = onLimit;
    }

    private static void require(boolean condition) throws IOException {
        if (!condition) throw new IOException("Unsupported local muxer state or codec format");
    }

    private static Format format(MediaFormat nativeFormat) throws IOException {
        Format.Builder result = new Format.Builder();
        String mime = nativeFormat.getString(MediaFormat.KEY_MIME);
        require("video/avc".equals(mime) || "audio/mp4a-latm".equals(mime));
        result.setSampleMimeType(mime);
        List<byte[]> configs = new ArrayList<>();
        int total = 0;
        for (int i = 0; nativeFormat.containsKey("csd-" + i); i++) {
            ByteBuffer original = nativeFormat.getByteBuffer("csd-" + i);
            require(original != null);
            ByteBuffer view = original.duplicate();
            require(view.remaining() <= RecordingCaptureBudget.MAX_BYTES - total);
            byte[] copy = new byte[view.remaining()];
            view.get(copy);
            configs.add(copy);
            total += copy.length;
        }
        require(!configs.isEmpty());
        result.setInitializationData(configs);
        if ("video/avc".equals(mime))
            result.setWidth(nativeFormat.getInteger(MediaFormat.KEY_WIDTH))
                    .setHeight(nativeFormat.getInteger(MediaFormat.KEY_HEIGHT));
        else {
            // AacUtil.AAC_LC_AUDIO_SAMPLE_COUNT assumes frameLengthFlag == 0.
            // This local encoder profile uses the ordinary indexed-frequency ASC.
            byte[] asc = configs.get(0);
            require(asc.length >= 2 && ((asc[0] & 255) >>> 3) == 2);
            int frequency = ((asc[0] & 7) << 1) | ((asc[1] & 255) >>> 7);
            require(frequency != 15 && (asc[1] & 4) == 0);
            androidx.media3.extractor.AacUtil.Config parsed =
                    androidx.media3.extractor.AacUtil.parseAudioSpecificConfig(asc);
            require(parsed.sampleRateHz == nativeFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    && parsed.channelCount == nativeFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
            // Boxes.trun uses MimeTypes.allSamplesAreSyncSamples. Without the
            // already-validated AAC-LC profile it marks every audio AU dependent.
            result.setCodecs("mp4a.40.2")
                    .setSampleRate(nativeFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                    .setChannelCount(nativeFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
        }
        return result.build();
    }

    @Override
    public synchronized int addTrack(MediaFormat nativeFormat) throws IOException {
        require(!started && !closeAttempted && tracks.size() < (withVideo ? 2 : 1));
        Format format = format(nativeFormat);
        boolean video = "video/avc".equals(format.sampleMimeType);
        require(!video || withVideo);
        for (Track track : tracks) require(track.video != video);
        int index = tracks.size();
        long scale = video ? 90000 : format.sampleRate;
        require(scale > 0);
        tracks.add(new Track(format, video, index + 1, scale));
        return index;
    }

    @Override
    public synchronized void start() throws IOException {
        require(!started && !closeAttempted && tracks.size() == (withVideo ? 2 : 1));
        RecordingFragmentTimeline.Track[] specs =
                new RecordingFragmentTimeline.Track[tracks.size()];
        Track audio = null;
        for (int i = 0; i < tracks.size(); i++) {
            Track track = tracks.get(i);
            specs[i] = new RecordingFragmentTimeline.Track(track.id, track.scale, track.video);
            if (!track.video) audio = track;
        }
        require(audio != null);
        channel = new RecordingFragmentChannel(file, budget, specs);
        // Writer checks the old span before adding its next AU. Reserve exactly
        // one AAC-LC access unit from the existing one-second queue bound.
        long audioPeriodUs = (1024L * 1000000 + audio.scale - 1) / audio.scale;
        long durationMs =
                withVideo ? 0 : (RecordingFragmentTimeline.MAX_SPAN_US - audioPeriodUs) / 1000;
        require(durationMs >= 0 && (withVideo || durationMs > 0));
        muxer =
                new FragmentedMp4Muxer.Builder(channel)
                        .setSampleCopyingEnabled(false)
                        .setFragmentDurationMs(durationMs)
                        .build();
        for (int i = 0; i < tracks.size(); i++) require(muxer.addTrack(tracks.get(i).format) == i);
        started = true;
    }

    @Override
    public void writeSampleData(int index, ByteBuffer bytes, MediaCodec.BufferInfo info)
            throws Exception {
        throw new IOException("Original encoded packet charge required");
    }

    @Override
    public synchronized void writeOwned(
            int index,
            ByteBuffer bytes,
            MediaCodec.BufferInfo info,
            RecordingCaptureBudget.Lease charge)
            throws Exception {
        require(
                started
                        && !closeAttempted
                        && !released
                        && index >= 0
                        && index < tracks.size()
                        && charge != null
                        && info.size > 0
                        && bytes != null);
        if (limited) {
            charge.close();
            return;
        }
        try {
            require(info.offset >= 0 && info.offset <= bytes.capacity() - info.size);
            Track track = tracks.get(index);
            require(!track.received || info.presentationTimeUs >= track.last);
            if (!track.video && track.received) {
                // C2SoftAacEnc timestamps combine integer-microsecond input
                // and consumed-PCM offsets. Their two truncations can differ
                // from the sample clock by less than two microseconds. This
                // quantization interval cannot cover a missing AAC access unit.
                long wanted = Math.multiplyExact((long) track.observed,
                        androidx.media3.extractor.AacUtil.AAC_LC_AUDIO_SAMPLE_COUNT * 1000000L);
                long actual = Math.multiplyExact(
                        Math.subtractExact(info.presentationTimeUs, track.first), track.scale);
                long quantization = Math.multiplyExact(2L, track.scale);
                track.audioContiguous &= actual >= wanted - quantization
                        && actual <= wanted + quantization;
            }
            ByteBuffer view = bytes.duplicate();
            view.clear();
            view.position(info.offset);
            view.limit(info.offset + info.size);
            Packet packet =
                    new Packet(track, view.slice(), info.presentationTimeUs, info.flags, charge);
            if (!track.received) {
                track.received = true;
                track.first = info.presentationTimeUs;
            } else track.previous = track.last;
            track.last = info.presentationTimeUs;
            track.observed = Math.incrementExact(track.observed);
            track.incoming.addLast(packet);
            if (!epochBound) {
                boolean all = true;
                long first = Long.MAX_VALUE;
                for (Track value : tracks) {
                    all &= value.received;
                    if (value.received) first = Math.min(first, value.first);
                }
                if (all) {
                    epoch = first;
                    epochBound = true;
                }
            }
            stageQueued();
            pump(false);
            if (channel.hasCommittedFragment()) {
                long first = Long.MAX_VALUE, last = 0;
                for (Track value : tracks)
                    if (!value.incoming.isEmpty()) {
                        first = Math.min(first, value.incoming.getFirst().pts);
                        last = Math.max(last, value.incoming.getLast().pts);
                    }
                require(
                        first == Long.MAX_VALUE
                                || last - first < RecordingFragmentTimeline.MAX_SPAN_US);
            }
        } catch (Exception error) {
            if (!observeLimit(error)) {
                if (hardFailure == null) hardFailure = error;
                throw error;
            }
        }
    }

    // FragmentedMp4Muxer's public contract requires the caller to interleave
    // different tracks. Merge their original codec PTS before handing off views;
    // an absent next output is not a watermark for the other encoder.
    private void pump(boolean finalDrain) throws Exception {
        if (!epochBound) return;
        while (true) {
            Packet next = null;
            for (Track track : tracks) {
                Packet head = track.incoming.peekFirst();
                if (head == null && !finalDrain) return;
                if (head != null
                        && (next == null
                                || head.pts < next.pts
                                || (head.pts == next.pts && head.track.video))) next = head;
            }
            if (next == null) return;
            if (limited) next.charge.close();
            else deposit(next);
            next.track.incoming.removeFirst();
            if (finalDrain && !limited) endTrack(next.track);
        }
    }

    // Retain the already owned codec lookahead before the muxer may flush.
    // It is an existing charged AU, never an invented duration or extra copy.
    private void stageQueued() throws Exception {
        if (!epochBound || limited) return;
        for (Track track : tracks) for (Packet packet : track.incoming) {
            if (packet.admitted) continue;
            long stamp = Math.subtractExact(packet.pts, epoch);
            require(stamp >= 0);
            channel.admit(track.id, stamp, packet.bytes.remaining(), () -> {
                packet.charge.close();
                track.pending--;
            });
            track.pending++;
            packet.admitted = true;
        }
        peakCount = Math.max(peakCount, channel.pendingPackets());
        peakBytes = Math.max(peakBytes, channel.pendingBytes());
    }

    private void endTrack(Track track) throws Exception {
        if (track.eosSent || !track.incoming.isEmpty() || track.observed < 2) return;
        // Media3 Boxes.getLastSampleDurationVu derives a real previous delta
        // for three or more pending AUs. An unnecessary empty EOS may itself
        // flush all audio samples, then fail on the writer's empty deque.
        if (track.pending == 0 || track.pending >= 3) {
            track.eosSent = true;
            return;
        }
        long delta = Math.subtractExact(track.last, track.previous);
        require(delta > 0);
        long end = Math.addExact(Math.subtractExact(track.last, epoch), delta);
        muxer.writeSampleData(track.id - 1, ByteBuffer.allocate(0),
                new BufferInfo(end, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM));
        track.eosSent = true;
    }

    private void deposit(Packet packet) throws Exception {
        Track track = packet.track;
        long stamp = Math.subtractExact(packet.pts, epoch);
        require(packet.admitted && stamp >= 0);
        try {
            muxer.writeSampleData(
                    track.id - 1,
                    packet.bytes,
                    new BufferInfo(stamp, packet.bytes.remaining(), packet.flags));
            channel.checkResidentSpan();
        } catch (Exception error) {
            if (!observeLimit(error)) throw error;
        }
    }

    private boolean observeLimit(Throwable error) {
        if (channel == null || !channel.isOwnLimitFailure(error)) return false;
        if (!limited) {
            limited = true;
            normalCompletion = channel.isDurationLimitFailure(error) ? "durationLimit" : "byteLimit";
            onLimit.run();
        }
        return true;
    }

    @Override
    public synchronized void stop() throws Exception {
        if (closeAttempted) {
            if (hardFailure != null) throw hardFailure;
            return;
        }
        closeAttempted = true;
        if (muxer != null) {
            try {
                if (hardFailure == null && !limited && epochBound) {
                    stageQueued();
                    // A finished track's actual observed ending is supplied
                    // before the other track can flush its final fragment.
                    for (Track track : tracks) endTrack(track);
                    pump(true);
                    for (Track track : tracks) endTrack(track);
                }
            } catch (Exception error) {
                if (!observeLimit(error) && hardFailure == null) hardFailure = error;
            }
            // Even failed EOS/format work must retire the exact original muxer.
            try {
                muxer.close();
            } catch (Exception error) {
                if (!observeLimit(error) && hardFailure == null) hardFailure = error;
            } finally {
                muxerRetired = !channel.isOpen();
            }
        } else {
            if (channel != null) channel.close();
            muxerRetired = true;
        }
        require(muxerRetired);
        if (hardFailure == null && channel != null)
            try {
                prefix = channel.finishFormat();
            } catch (Exception error) {
                hardFailure = error;
            }
        if (hardFailure != null) throw hardFailure;
    }

    @Override
    public synchronized void release() throws Exception {
        if (released) return;
        if (!closeAttempted)
            try {
                stop();
            } catch (Exception error) {
                if (!muxerRetired) throw error;
            }
        require(muxerRetired);
        // This exact pure-Java muxer has returned from close and no writer can
        // retain a packet view. File ownership/force/close are still separate.
        muxer = null;
        for (Track track : tracks) {
            for (Packet packet : track.incoming) packet.charge.close();
            track.incoming.clear();
        }
        if (channel != null) channel.releaseAdmittedPackets();
        released = true;
    }

    public synchronized boolean validPrefix() {
        return released && hardFailure == null && prefix != null && prefix.present;
    }

    /** Existing capacity floor, or exactly the unencoded final partial AAC frame. */
    static boolean acceptsAacCapacity(long admitted, long capacity, boolean contiguous) {
        if (admitted <= 0 || capacity <= 0) return false;
        if (capacity >= admitted) return true;
        long tail = admitted % androidx.media3.extractor.AacUtil.AAC_LC_AUDIO_SAMPLE_COUNT;
        return tail != 0 && capacity == admitted - tail && contiguous;
    }

    /** Necessary capacity check only; codec padding can still hide lost PCM. */
    public synchronized void validateInputSummary(
            com.cloudwebrtc.webrtc.record.RecordingAvTimeline.InputSummary input) throws IOException {
        require(validPrefix() && !limited && input != null && input.audioFrames > 0
                && input.sampleRate > 0 && (input.channels == 1 || input.channels == 2));
        boolean audio = false, video = false;
        for (Track track : tracks) {
            if (track.video) {
                require(withVideo && track.observed >= input.videoFrames && input.videoFrames > 0);
                video = true;
            } else {
                require(track.format.sampleRate == input.sampleRate
                        && track.format.channelCount == input.channels);
                // Validated AAC-LC ASC with frameLengthFlag == 0 above.
                long capacity = Math.multiplyExact((long) track.observed,
                        androidx.media3.extractor.AacUtil.AAC_LC_AUDIO_SAMPLE_COUNT);
                if (!acceptsAacCapacity(input.audioFrames, capacity, track.audioContiguous))
                    throw new IOException("Encoded AAC capacity disagrees with admitted PCM: input="
                            + input.audioFrames + ",capacity=" + capacity);
                audio = true;
            }
        }
        require(audio && video == withVideo && (withVideo || input.videoFrames == 0));
    }

    public synchronized boolean byteLimited() {
        return limited && "byteLimit".equals(normalCompletion);
    }

    public synchronized String completion() { return normalCompletion; }

    public synchronized int peakPackets() {
        return peakCount;
    }

    public synchronized int peakBytes() {
        return peakBytes;
    }
}

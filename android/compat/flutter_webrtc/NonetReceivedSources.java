package com.cloudwebrtc.webrtc;

import com.cloudwebrtc.webrtc.record.OriginalReceivedSource;

import io.flutter.plugin.common.BinaryMessenger;

import org.webrtc.AudioTrack;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.RtpReceiver;
import org.webrtc.VideoTrack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/** Engine-scoped bridge. Registration itself grants no recording. */
public final class NonetReceivedSources {
    private static final Map<BinaryMessenger, Engine> engines = new IdentityHashMap<>();
    // Detached/uncertain original engines remain owned until every PC has
    // positively drained; a lost channel reply cannot discard this barrier.
    private static final Map<Object, Engine> owners = new IdentityHashMap<>();

    static final class Engine {
        final BinaryMessenger messenger;
        final Object owner;
        final Map<String, Peer> peers = new HashMap<>();
        final Map<Peer, Boolean> connections = new IdentityHashMap<>();
        boolean retired, detached;

        Engine(BinaryMessenger messenger, Object owner) {
            this.messenger = messenger;
            this.owner = owner;
        }

        Peer attach(String id, Object observer, PeerConnection connection) {
            Peer created = new Peer(this, observer, connection, id), existing;
            boolean unavailable;
            synchronized (engines) {
                synchronized (this) {
                    existing = peers.get(id);
                    unavailable = retired || existing != null;
                    connections.put(created, Boolean.TRUE);
                    if (!unavailable) peers.put(id, created);
                }
                owners.put(owner, this);
            }
            if (existing != null) existing.source.retire();
            if (unavailable) created.source.retire();
            return created;
        }

        void retire() {
            ArrayList<Peer> snapshot;
            synchronized (this) {
                retired = true;
                snapshot = new ArrayList<>(connections.keySet());
            }
            for (Peer peer : snapshot) peer.source.retire();
        }

        synchronized Peer find(String id) {
            return retired ? null : peers.get(id);
        }

        void released(Peer peer) {
            synchronized (engines) {
                synchronized (this) {
                    connections.remove(peer);
                    if (peers.get(peer.id) == peer) peers.remove(peer.id);
                    if (detached && connections.isEmpty() && owners.get(owner) == this)
                        owners.remove(owner);
                }
            }
        }
    }

    static final class Peer {
        final Engine engine;
        final Object observer;
        final PeerConnection connection;
        final String id;
        final OriginalReceivedSource<RtpReceiver, MediaStreamTrack, MediaStream> source;
        String streamId;
        private boolean disposing, ended;
        private Throwable disposeFailure;
        private final ArrayList<OriginalReceivedSource.Completion> completions = new ArrayList<>();
        private static final Executor releaseWorker =
                action -> {
                    Thread worker = new Thread(action, "NoNetReceivedPeerRelease");
                    worker.setDaemon(true);
                    worker.start();
                };

        Peer(Engine engine, Object observer, PeerConnection connection, String id) {
            this.engine = engine;
            this.observer = observer;
            this.connection = connection;
            this.id = id;
            source = new OriginalReceivedSource<>(engine, observer, connection);
        }

        void publish(RtpReceiver receiver, MediaStream[] streams) {
            try {
                if (receiver == null
                        || streams == null
                        || streams.length != 1
                        || streams[0] == null) {
                    source.retire();
                    return;
                }
                MediaStreamTrack track = receiver.track();
                if (track == null) {
                    source.retire();
                    return;
                }
                boolean video = track instanceof VideoTrack;
                if (!video && !(track instanceof AudioTrack)) {
                    source.retire();
                    return;
                }
                MediaStream stream = streams[0];
                String incoming = stream.getId();
                boolean sameStream;
                synchronized (this) {
                    if (streamId == null) streamId = incoming;
                    sameStream = streamId.equals(incoming);
                }
                if (!sameStream) {
                    source.retire();
                    return;
                }
                source.publish(
                        engine,
                        observer,
                        connection,
                        new OriginalReceivedSource.Entry<>(
                                receiver,
                                track,
                                stream,
                                receiver.id(),
                                track.id(),
                                incoming,
                                video));
            } catch (RuntimeException error) {
                source.retire();
            }
        }

        void dispose(
                OriginalReceivedSource.Cleanup originalCleanup,
                OriginalReceivedSource.Completion completion) {
            boolean start, terminalReady;
            Throwable terminal;
            synchronized (this) {
                if (!ended) {
                    if (completion != null) completions.add(completion);
                    terminal = null;
                } else terminal = disposeFailure;
                terminalReady = ended;
                start = !disposing && !ended;
                disposing = true;
            }
            if (terminalReady) {
                if (completion != null) completion.ended(terminal);
                return;
            }
            if (start)
                source.disposeAfterDrain(
                        releaseWorker,
                        originalCleanup,
                        error -> {
                            ArrayList<OriginalReceivedSource.Completion> pending;
                            synchronized (Peer.this) {
                                ended = true;
                                disposeFailure = error;
                                pending = new ArrayList<>(completions);
                                completions.clear();
                            }
                            if (error == null) engine.released(Peer.this);
                            for (OriginalReceivedSource.Completion callback : pending) {
                                try {
                                    callback.ended(error);
                                } catch (RuntimeException ignored) {
                                    /* Native release is separate from reply delivery. */
                                }
                            }
                        });
        }
    }

    public static final class Borrowed {
        private OriginalReceivedSource<RtpReceiver, MediaStreamTrack, MediaStream>.Lease lease;

        private Borrowed() {}

        public AudioTrack audio() {
            return (AudioTrack) lease.audio.track;
        }

        public VideoTrack video() {
            return lease.video == null ? null : (VideoTrack) lease.video.track;
        }

        public boolean current() {
            return lease.current();
        }

        public void released() {
            lease.release();
        }
    }

    static Engine register(BinaryMessenger messenger, Object handler) {
        Engine created, existing;
        synchronized (engines) {
            created = owners.get(handler);
            if (created != null) {
                if (created.messenger != messenger)
                    throw new IllegalStateException("Foreign original engine");
                return created;
            }
            created = new Engine(messenger, handler);
            existing = engines.get(messenger);
            if (existing == null) engines.put(messenger, created);
            else created.retired = true;
            owners.put(handler, created);
        }
        if (existing != null) existing.retire();
        return created;
    }

    static Engine forOwner(BinaryMessenger messenger, Object handler) {
        synchronized (engines) {
            Engine engine = owners.get(handler);
            return engine != null && engine.messenger == messenger ? engine : null;
        }
    }

    static void retire(BinaryMessenger messenger, Object handler) {
        Engine original;
        ArrayList<Peer> snapshot;
        synchronized (engines) {
            original = owners.get(handler);
            if (original == null || original.messenger != messenger) return;
            if (engines.get(messenger) == original) engines.remove(messenger);
            synchronized (original) {
                original.retired = true;
                original.detached = true;
                snapshot = new ArrayList<>(original.connections.keySet());
                if (snapshot.isEmpty()) owners.remove(handler);
            }
        }
        for (Peer peer : snapshot) peer.source.retire();
    }

    public static Borrowed borrow(
            BinaryMessenger messenger,
            String peerId,
            String audioReceiver,
            String audioTrack,
            String videoReceiver,
            String videoTrack,
            OriginalReceivedSource.Retirement retirement) {
        Engine engine;
        synchronized (engines) {
            engine = engines.get(messenger);
        }
        if (engine == null) throw new IllegalStateException("Selected native engine unavailable");
        Borrowed borrowed = new Borrowed();
        synchronized (engine) {
            Peer peer = engine.find(peerId);
            if (peer == null) throw new IllegalStateException("Selected native peer unavailable");
            synchronized (peer) {
                if (peer.disposing)
                    throw new IllegalStateException("Selected native peer retiring");
                borrowed.lease =
                        peer.source.borrow(
                                engine,
                                peer.observer,
                                peer.connection,
                                audioReceiver,
                                audioTrack,
                                peer.streamId,
                                videoReceiver,
                                videoTrack,
                                retirement);
            }
        }
        return borrowed;
    }
}

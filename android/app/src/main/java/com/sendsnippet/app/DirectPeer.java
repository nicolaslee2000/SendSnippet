package com.sendsnippet.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class DirectPeer implements AutoCloseable {
    private static final long TIMEOUT = 45_000;
    private static final String NO_ROUTE = "Could not connect directly. Keep both devices online and try the same Wi-Fi or another network.";
    private static final String ENDED = "The direct connection ended before the transfer finished.";
    private static PeerConnectionFactory factory;
    private final PeerConnection connection;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final List<JSONObject> local = new ArrayList<>();
    private final ArrayBlockingQueue<Frame> received = new ArrayBlockingQueue<>(512);
    private final Object buffer = new Object();
    private volatile DataChannel channel;
    private volatile String failure;
    private boolean remoteSet;

    record Frame(byte[] data, boolean binary) {}

    static synchronized PeerConnectionFactory factory(Context context) {
        if (factory == null) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
                    .builder(context.getApplicationContext()).createInitializationOptions());
            factory = PeerConnectionFactory.builder().createPeerConnectionFactory();
        }
        return factory;
    }

    DirectPeer(Context context, boolean sender) throws IOException {
        List<PeerConnection.IceServer> servers = BuildConfig.LOCAL_EMULATOR ? Collections.emptyList() :
                Arrays.asList(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                        PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer());
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(servers);
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        connection = factory(context).createPeerConnection(config, new PeerConnection.Observer() {
            @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                if (state == PeerConnection.IceConnectionState.FAILED) failure = NO_ROUTE;
            }
            @Override public void onIceConnectionReceivingChange(boolean receiving) {}
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {}
            @Override public void onIceCandidate(IceCandidate candidate) {
                if (candidate.sdp.contains(" typ relay")) return;
                synchronized (local) {
                    local.add(TransferData.json("candidate", candidate.sdp,
                            "sdpMid", candidate.sdpMid, "sdpMLineIndex", candidate.sdpMLineIndex));
                }
            }
            @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
            @Override public void onAddStream(MediaStream stream) {}
            @Override public void onRemoveStream(MediaStream stream) {}
            @Override public void onDataChannel(DataChannel data) { attach(data); }
            @Override public void onRenegotiationNeeded() {}
        });
        if (connection == null) throw new IOException("Could not start a direct transfer.");
        if (sender) attach(connection.createDataChannel("sendsnippet-v1", new DataChannel.Init()));
    }

    private void attach(DataChannel data) {
        channel = data;
        data.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long previous) {
                synchronized (buffer) { buffer.notifyAll(); }
            }
            @Override public void onStateChange() {
                if (data.state() == DataChannel.State.CLOSED) failure = ENDED;
            }
            @Override public void onMessage(DataChannel.Buffer frame) {
                if (frame.data.remaining() > 262_144) {
                    failure = "Invalid transfer message size.";
                    return;
                }
                byte[] bytes = new byte[frame.data.remaining()];
                frame.data.get(bytes);
                if (!received.offer(new Frame(bytes, frame.binary))) failure = "The receiver could not keep up.";
            }
        });
    }

    private static final class Sdp extends CompletableFuture<String> implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription result) { complete(result.description); }
        @Override public void onSetSuccess() { complete(""); }
        @Override public void onCreateFailure(String error) { completeExceptionally(new IOException("Could not create a direct connection.")); }
        @Override public void onSetFailure(String error) { completeExceptionally(new IOException("Could not negotiate a direct connection.")); }
    }

    String offer() throws Exception { return describe(SessionDescription.Type.OFFER); }
    String answer() throws Exception { return describe(SessionDescription.Type.ANSWER); }
    private String describe(SessionDescription.Type type) throws Exception {
        Sdp create = new Sdp();
        if (type == SessionDescription.Type.OFFER) connection.createOffer(create, new MediaConstraints());
        else connection.createAnswer(create, new MediaConstraints());
        String sdp = create.get(10, TimeUnit.SECONDS);
        Sdp set = new Sdp();
        connection.setLocalDescription(set, new SessionDescription(type, sdp));
        set.get(10, TimeUnit.SECONDS);
        return sdp;
    }
    void remote(SessionDescription.Type type, String sdp) throws Exception {
        Sdp set = new Sdp();
        connection.setRemoteDescription(set, new SessionDescription(type, sdp));
        set.get(10, TimeUnit.SECONDS);
        remoteSet = true;
    }

    void connect(String id, String key, boolean sender, String answer, long expiresAt) throws Exception {
        String side = sender ? "sender" : "receiver";
        int seen = 0, polls = 0, errors = 0;
        long deadline = sender ? expiresAt : System.currentTimeMillis() + TIMEOUT;
        while (!open()) {
            check();
            if (System.currentTimeMillis() > deadline) {
                throw new IOException(remoteSet ? NO_ROUTE : "This pairing session expired.");
            }
            List<JSONObject> batch;
            synchronized (local) { batch = new ArrayList<>(local); local.clear(); }
            JSONObject request = TransferData.json("id", id, "key", key, "side", side,
                    "seen", seen, "candidates", new JSONArray(batch));
            if (answer != null) request.put("answer", answer);
            JSONObject update;
            try {
                update = TransferApi.request("directExchange", request);
                errors = 0;
            } catch (IOException error) {
                if ((error instanceof TransferApi.Failure && ((TransferApi.Failure) error).status < 500) || ++errors > 4) {
                    if (open()) return;
                    throw error;
                }
                synchronized (local) { local.addAll(0, batch); }
                Thread.sleep(700);
                continue;
            }
            answer = null;
            if (sender && !remoteSet && !update.isNull("answer")) {
                remote(SessionDescription.Type.ANSWER, update.getString("answer"));
                deadline = System.currentTimeMillis() + TIMEOUT;
            }
            if (remoteSet) {
                JSONArray remote = update.getJSONArray("candidates");
                for (int i = 0; i < remote.length(); i++) {
                    JSONObject item = remote.getJSONObject(i);
                    connection.addIceCandidate(new IceCandidate(item.getString("sdpMid"),
                            item.getInt("sdpMLineIndex"), item.getString("candidate")));
                }
                seen = update.getInt("seen");
            }
            if (!open()) Thread.sleep(++polls < 16 || remoteSet ? 250 : 1600);
        }
    }

    record Lan(String local, String remote) {}

    Lan lan() throws Exception {
        CompletableFuture<Lan> result = new CompletableFuture<>();
        connection.getStats(reports -> {
            var values = reports.getStatsMap();
            for (var entry : values.values()) {
                Object selected = entry.getMembers().get("selectedCandidatePairId");
                if (!(selected instanceof String pairId)) continue;
                var pair = values.get(pairId);
                if (pair == null) continue;
                var localCandidate = values.get(pair.getMembers().get("localCandidateId"));
                var remoteCandidate = values.get(pair.getMembers().get("remoteCandidateId"));
                if (localCandidate == null || remoteCandidate == null) continue;
                String localType = String.valueOf(localCandidate.getMembers().get("candidateType"));
                String remoteType = String.valueOf(remoteCandidate.getMembers().get("candidateType"));
                if ("relay".equals(localType) || "relay".equals(remoteType)) continue;
                Object address = localCandidate.getMembers().getOrDefault("address", localCandidate.getMembers().get("ip"));
                Object remote = remoteCandidate.getMembers().getOrDefault("address", remoteCandidate.getMembers().get("ip"));
                if (address instanceof String && remote instanceof String) {
                    result.complete(new Lan((String) address, (String) remote));
                    return;
                }
            }
            result.complete(null);
        });
        return result.get(2, TimeUnit.SECONDS);
    }

    private boolean open() { return channel != null && channel.state() == DataChannel.State.OPEN; }
    void check() throws IOException {
        if (closed.get() || Thread.currentThread().isInterrupted()) throw new IOException("Transfer stopped.");
        if (failure != null) throw new IOException(failure);
    }
    Frame take() throws Exception {
        long until = System.currentTimeMillis() + TIMEOUT;
        do {
            Frame frame = received.poll(250, TimeUnit.MILLISECONDS);
            if (frame != null) return frame;
            check();
        } while (System.currentTimeMillis() < until);
        throw new IOException(ENDED);
    }

    JSONObject control(String expected) throws Exception {
        Frame frame = take();
        if (frame.binary()) throw new IOException("Invalid transfer message.");
        JSONObject message = new JSONObject(new String(frame.data(), StandardCharsets.UTF_8));
        if (expected != null && !expected.equals(message.optString("op"))) throw new IOException("Unexpected transfer message.");
        return message;
    }

    void send(JSONObject message) throws IOException {
        send(message.toString().getBytes(StandardCharsets.UTF_8), false);
    }
    void send(byte[] data, boolean binary) throws IOException {
        check();
        if (!channel.send(new DataChannel.Buffer(ByteBuffer.wrap(data), binary))) {
            throw new IOException("Unable to send data over the direct connection.");
        }
    }
    void waitForBuffer() throws Exception {
        long until = System.currentTimeMillis() + TIMEOUT;
        synchronized (buffer) {
            while (channel.bufferedAmount() >= 4 * 1024 * 1024) {
                check();
                if (System.currentTimeMillis() >= until) throw new IOException(ENDED);
                buffer.wait(250);
            }
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        DataChannel current = channel;
        if (current != null) current.unregisterObserver();
        // Keep the JNI wrappers alive while the worker may be waking from an observer callback.
        connection.close();
        connection.dispose();
        if (current != null) current.dispose();
    }
}

package com.sendsnippet.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.SessionDescription;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import javax.net.ssl.SSLSocket;

final class DirectTransfer {
    private static final long FILE_LIMIT = 10 * TransferData.GIB;
    private static final long TRANSFER_LIMIT = 20 * TransferData.GIB;
    private static final int MIB = 1024 * 1024;
    private static final int CHUNK = 64 * 1024;
    private final Context context;
    private final Events events;
    private volatile SSLSocket socket;
    private volatile boolean stopped;

    interface Events {
        void pairing(JSONObject room);
        void progress(long bytes, long total, String name);
        void receiving(JSONObject item);
        boolean paused();
    }

    DirectTransfer(Context context, Events events) {
        this.context = context;
        this.events = events;
    }

    void stop() {
        stopped = true;
        closeSocket();
    }

    private void check() throws IOException {
        if (stopped || Thread.currentThread().isInterrupted()) throw new IOException("Transfer stopped.");
    }

    JSONObject send(JSONObject draft, List<TransferData.FileItem> files) throws Exception {
        String id = draft.getString("id");
        String owner = draft.getString("owner");
        String text = draft.getString("text");
        byte[] snippet = text.getBytes(StandardCharsets.UTF_8);
        JSONArray manifest = new JSONArray();
        long total = 0;
        for (int i = 0; i < files.size(); i++) {
            TransferData.FileItem file = files.get(i);
            total += file.bytes;
            manifest.put(TransferData.json("id", String.valueOf(i), "name", file.name, "size", file.bytes));
        }

        try (DirectPeer peer = new DirectPeer(context, true)) {
            JSONObject room = TransferApi.request("directStart", TransferData.json("id", id, "owner", owner,
                    "offer", peer.offer(), "lifetime", draft.getInt("lifetime")));
            room.put("files", manifest);
            room.put("text", text);
            events.pairing(room);
            peer.connect(id, owner, true, null, room.getLong("expiresAt"));
            events.progress(0, total, "Connected");
            peer.send(TransferData.json("op", "manifest", "version", 1, "files", manifest, "textBytes", snippet.length,
                    "lanAddresses", total >= MIB ? DirectTcp.localAddresses() : new JSONArray()));
            for (int offset = 0; offset < snippet.length; offset += 16384) {
                peer.send(Arrays.copyOfRange(snippet, offset, Math.min(offset + 16384, snippet.length)), true);
            }
            JSONObject ready = peer.control("ready");
            boolean tcp = total >= MIB && offerFastLane(peer, ready.optJSONArray("lanAddresses"));
            if (tcp) {
                android.util.Log.i("SendSnippet", "Sending over direct local TLS/TCP");
                events.progress(0, total, "Connected over local TCP");
            }
            long completed = 0;
            for (int i = 0; i < files.size(); i++) {
                check();
                TransferData.FileItem file = files.get(i);
                peer.send(TransferData.json("op", "file", "index", i));
                peer.control("fileReady");
                if (file.bytes > 0) {
                    try (InputStream input = context.getContentResolver().openInputStream(file.uri)) {
                        if (input == null) throw new IOException("Could not read " + file.name + ".");
                        if (tcp) sendTcp(peer, input, file, completed, total);
                        else sendRtc(peer, input, file, completed, total);
                    }
                }
                while (!"saved".equals(peer.control(null).getString("op"))) check();
                completed += file.bytes;
                events.progress(completed, total, file.name);
            }
            peer.send(TransferData.json("op", "end"));
            peer.control("done");
            return room;
        } finally {
            closeSocket();
            // The sender can cancel while creating the room, so close by its known owner credentials.
            try {
                boolean interrupted = Thread.interrupted();
                try { TransferApi.request("directClose", TransferData.json("id", id, "owner", owner)); }
                finally { if (interrupted) Thread.currentThread().interrupt(); }
            } catch (Exception ignored) { /* Firestore expiry also removes abandoned rooms. */ }
        }
    }

    JSONObject receive(JSONObject credential) throws Exception {
        String key = TransferData.randomKey(32);
        credential.put("key", key);
        JSONObject room = TransferApi.request("directJoin", credential);
        try (DirectPeer peer = new DirectPeer(context, false)) {
            peer.remote(SessionDescription.Type.OFFER, room.getString("offer"));
            peer.connect(room.getString("id"), key, false, peer.answer(), room.getLong("expiresAt"));
            JSONObject header = peer.control("manifest");
            if (header.getInt("version") != 1) throw new IOException("Update SendSnippet to receive this transfer.");
            int textSize = header.getInt("textBytes");
            if (textSize < 0 || textSize > TransferData.MAX_TEXT) throw new IOException("Invalid text size.");
            byte[] snippet = new byte[textSize];
            for (int offset = 0; offset < textSize;) {
                byte[] block = expectBytes(peer, textSize - offset, 16384);
                System.arraycopy(block, 0, snippet, offset, block.length);
                offset += block.length;
            }
            JSONArray files = validatedFiles(header.getJSONArray("files"));
            if (files.length() == 0 && snippet.length == 0) throw new IOException("The transfer was empty.");
            long total = 0;
            for (int i = 0; i < files.length(); i++) total += files.getJSONObject(i).getLong("size");
            JSONObject item = TransferData.json("id", room.getString("id"), "expiresAt", room.getLong("expiresAt"),
                    "text", new String(snippet, StandardCharsets.UTF_8), "files", files);
            events.receiving(new JSONObject(item.toString()));
            peer.send(TransferData.json("op", "ready", "lanAddresses",
                    total >= MIB ? DirectTcp.localAddresses() : new JSONArray()));
            JSONObject next = peer.control(null);
            boolean tcp = "tcp".equals(next.optString("op")) && joinFastLane(peer, next, header.optJSONArray("lanAddresses"));
            if (tcp) android.util.Log.i("SendSnippet", "Receiving over direct local TLS/TCP");
            if ("tcp".equals(next.optString("op"))) next = peer.control(null);
            long completed = 0;
            for (int i = 0; i < files.length(); i++) {
                check();
                if (i > 0) next = peer.control("file");
                if (!"file".equals(next.optString("op")) || next.getInt("index") != i) {
                    throw new IOException("Unexpected file in transfer.");
                }
                JSONObject file = files.getJSONObject(i);
                long size = file.getLong("size");
                String name = file.getString("name");
                try (DirectFiles destination = new DirectFiles(context, name)) {
                    OutputStream output = destination.output;
                    peer.send(TransferData.json("op", "fileReady"));
                    if (tcp) receiveTcp(peer, output, size, completed, total, name);
                    else receiveRtc(peer, output, size, completed, total, name);
                    output.flush();
                    file.put("uri", destination.finish());
                }
                completed += size;
                events.receiving(new JSONObject(item.toString()));
                events.progress(completed, total, name);
                peer.send(TransferData.json("op", "saved"));
            }
            if (files.length() > 0) next = peer.control("end");
            if (!"end".equals(next.optString("op"))) throw new IOException("The transfer did not finish.");
            peer.send(TransferData.json("op", "done"));
            Thread.sleep(500);
            return item;
        } finally { closeSocket(); }
    }

    private boolean offerFastLane(DirectPeer peer, JSONArray remote) throws Exception {
        DirectTcp.Listener listener;
        try {
            InetAddress address = DirectTcp.chooseAddress(remote, null);
            if (address == null) return false;
            listener = new DirectTcp.Listener(address);
        } catch (Exception error) {
            android.util.Log.d("SendSnippet", "Could not open LAN socket: " + (BuildConfig.DEBUG ? error.getMessage() : error.getClass().getSimpleName()));
            return false;
        }
        try (listener) {
            peer.send(listener.offer());
            try { socket = listener.accept(); }
            catch (Exception error) {
                android.util.Log.d("SendSnippet", "LAN server handshake ended: " + (BuildConfig.DEBUG ? error.getMessage() : error.getClass().getSimpleName()));
                closeSocket();
            }
            peer.send(TransferData.json("op", "lane", "tcp", socket != null));
            return socket != null;
        }
    }

    private boolean joinFastLane(DirectPeer peer, JSONObject offer, JSONArray remote) throws Exception {
        try {
            socket = DirectTcp.connect(offer, remote);
        } catch (Exception error) {
            android.util.Log.d("SendSnippet", "LAN client handshake ended: " + (BuildConfig.DEBUG ? error.getMessage() : error.getClass().getSimpleName()));
            closeSocket();
        }
        boolean accepted = peer.control("lane").optBoolean("tcp");
        if (accepted && socket == null) throw new IOException("Could not establish the local data connection.");
        if (!accepted) closeSocket();
        return accepted;
    }

    private void sendTcp(DirectPeer peer, InputStream input, TransferData.FileItem file, long before, long total) throws Exception {
        OutputStream output = socket.getOutputStream();
        byte[] block = new byte[256 * 1024];
        long position = 0, next = MIB;
        while (position < file.bytes) {
            waitForResume(peer, false);
            int length = read(input, block, file.bytes - position);
            output.write(block, 0, length);
            position += length;
            if (position >= next) {
                events.progress(before + position, total, file.name);
                next = position + MIB;
            }
        }
        output.flush();
    }

    private void sendRtc(DirectPeer peer, InputStream input, TransferData.FileItem file, long before, long total) throws Exception {
        byte[] block = new byte[CHUNK];
        long position = 0, confirmed = 0;
        while (position < file.bytes) {
            waitForResume(peer, true);
            if (position - confirmed >= 12L * MIB) {
                long bytes = peer.control("ack").getLong("bytes");
                if (bytes <= confirmed || bytes > position) throw new IOException("Invalid file acknowledgement.");
                confirmed = bytes;
                events.progress(before + confirmed, total, file.name);
            }
            peer.waitForBuffer();
            int length = read(input, block, file.bytes - position);
            peer.send(length == block.length ? block : Arrays.copyOf(block, length), true);
            position += length;
        }
    }

    private void waitForResume(DirectPeer peer, boolean rtc) throws Exception {
        long next = 0;
        while (events.paused()) {
            check();
            peer.check();
            if (rtc && System.currentTimeMillis() >= next) {
                peer.send(TransferData.json("op", "hold"));
                next = System.currentTimeMillis() + 10_000;
            }
            Thread.sleep(150);
        }
        check();
    }

    private void receiveTcp(DirectPeer peer, OutputStream output, long size, long before, long total, String name) throws Exception {
        InputStream input = socket.getInputStream();
        socket.setSoTimeout(1500);
        byte[] buffer = new byte[256 * 1024];
        long bytes = 0, next = MIB;
        while (bytes < size) {
            check();
            peer.check();
            int count;
            try { count = read(input, buffer, size - bytes); }
            catch (SocketTimeoutException waiting) { continue; }
            output.write(buffer, 0, count);
            bytes += count;
            if (bytes >= next) {
                events.progress(before + bytes, total, name);
                next = bytes + MIB;
            }
        }
    }

    private void receiveRtc(DirectPeer peer, OutputStream output, long size, long before, long total, String name) throws Exception {
        long bytes = 0, ack = 0;
        while (bytes < size) {
            check();
            byte[] block = expectBytes(peer, size - bytes, 256 * 1024);
            output.write(block);
            bytes += block.length;
            if (bytes - ack >= MIB && bytes < size) {
                ack = bytes;
                peer.send(TransferData.json("op", "ack", "bytes", bytes));
                events.progress(before + bytes, total, name);
            }
        }
    }

    private static byte[] expectBytes(DirectPeer peer, long remaining, int limit) throws Exception {
        for (;;) {
            DirectPeer.Frame frame = peer.take();
            byte[] bytes = frame.data();
            if (!frame.binary() && "hold".equals(new JSONObject(new String(bytes, StandardCharsets.UTF_8)).optString("op"))) continue;
            if (!frame.binary() || bytes.length == 0 || bytes.length > limit || bytes.length > remaining) {
                throw new IOException("Invalid file data received.");
            }
            return bytes;
        }
    }

    private static int read(InputStream input, byte[] block, long remaining) throws IOException {
        int count = input.read(block, 0, (int) Math.min(block.length, remaining));
        if (count < 0) throw new EOFException("The file ended before its declared size.");
        return count;
    }

    private static JSONArray validatedFiles(JSONArray files) throws Exception {
        if (files.length() > 20) throw new IOException("Too many files in the transfer.");
        long total = 0;
        JSONArray result = new JSONArray();
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.getJSONObject(i);
            long size = file.getLong("size");
            if (size < 0 || size > FILE_LIMIT || !String.valueOf(i).equals(file.getString("id"))) {
                throw new IOException("Invalid file in the transfer.");
            }
            total += size;
            String name = file.getString("name").replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}\\u202a-\\u202e\\u2066-\\u2069]", "_").trim();
            while (name.getBytes(StandardCharsets.UTF_8).length > 180) {
                name = name.substring(0, name.offsetByCodePoints(name.length(), -1));
            }
            if (name.isEmpty() || ".".equals(name) || "..".equals(name)) name = "file-" + (i + 1);
            result.put(TransferData.json("id", String.valueOf(i), "name", name, "size", size));
        }
        if (total > TRANSFER_LIMIT) throw new IOException("This transfer exceeds 20 GiB.");
        return result;
    }

    private void closeSocket() {
        SSLSocket active = socket;
        if (active == null) return;
        try { active.close(); } catch (IOException ignored) {}
    }
}

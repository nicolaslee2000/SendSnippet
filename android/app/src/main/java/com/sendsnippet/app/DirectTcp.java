package com.sendsnippet.app;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.json.JSONArray;

import javax.net.ssl.KeyManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class DirectTcp {
    private static final String ALIAS = "sendsnippet-lan-tls";
    private static final int CONNECT_TIMEOUT = 3500;
    private static final int TRANSFER_TIMEOUT = 45_000;
    private static SSLContext serverContext;
    private static String pin;

    static InetAddress privateAddress(String text) throws IOException {
        if (text == null || !text.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) return null;
        InetAddress address = InetAddress.getByName(text);
        return address.isSiteLocalAddress() ? address : null;
    }

    private static List<InterfaceAddress> localRoutes() throws IOException {
        List<InterfaceAddress> routes = new ArrayList<>();
        for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!network.isUp() || network.isLoopback()) continue;
            for (InterfaceAddress entry : network.getInterfaceAddresses()) {
                if (privateAddress(entry.getAddress().getHostAddress()) != null &&
                        entry.getNetworkPrefixLength() >= 8) routes.add(entry);
            }
        }
        return routes;
    }

    static JSONArray localAddresses() {
        JSONArray addresses = new JSONArray();
        try {
            for (InterfaceAddress route : localRoutes()) addresses.put(route.getAddress().getHostAddress());
        } catch (IOException ignored) {}
        return addresses;
    }

    static InetAddress chooseAddress(JSONArray remote, String required) throws IOException {
        if (remote == null) return null;
        List<InterfaceAddress> routes = localRoutes();
        List<String> own = new ArrayList<>();
        for (InterfaceAddress route : routes) own.add(route.getAddress().getHostAddress());
        List<String> peer = new ArrayList<>();
        for (int i = 0; i < Math.min(remote.length(), 32); i++) peer.add(remote.optString(i));
        for (InterfaceAddress route : routes) {
            // Duplicate addresses can occur with multiple interfaces or isolated virtual Ethernet.
            if (peer.contains(route.getAddress().getHostAddress())) continue;
            int mask = -1 << (32 - route.getNetworkPrefixLength());
            int local = ipv4(route.getAddress());
            for (String candidate : peer) {
                if (own.contains(candidate) || (required != null && !required.equals(candidate))) continue;
                InetAddress address = privateAddress(candidate);
                if (address != null && (local & mask) == (ipv4(address) & mask)) return route.getAddress();
            }
        }
        return null;
    }

    private static int ipv4(InetAddress address) {
        return java.nio.ByteBuffer.wrap(address.getAddress()).getInt();
    }

    private static synchronized SSLContext serverContext() throws Exception {
        if (serverContext != null) return serverContext;
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = generator.generateKeyPair();
        var name = new X500Name("CN=SendSnippet LAN");
        long now = System.currentTimeMillis();
        var content = new JcaX509v3CertificateBuilder(name, new BigInteger(128, new SecureRandom()).add(BigInteger.ONE),
                new Date(now - 60_000), new Date(now + 30L * 86_400_000), name, pair.getPublic())
                .build(new JcaContentSignerBuilder("SHA256withECDSA").build(pair.getPrivate()));
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(content);
        PrivateKey key = pair.getPrivate();
        pin = android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()),
                android.util.Base64.NO_WRAP);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{new LanIdentity(certificate, key)}, null, null);
        serverContext = context;
        return context;
    }

    private static final class LanIdentity extends X509ExtendedKeyManager {
        private final X509Certificate certificate;
        private final PrivateKey key;

        LanIdentity(X509Certificate certificate, PrivateKey key) {
            this.certificate = certificate;
            this.key = key;
        }

        @Override public String[] getClientAliases(String type, Principal[] issuers) { return null; }
        @Override public String chooseClientAlias(String[] types, Principal[] issuers, Socket socket) { return null; }
        @Override public String[] getServerAliases(String type, Principal[] issuers) {
            return type != null && type.startsWith("EC") ? new String[]{ALIAS} : null;
        }
        @Override public String chooseServerAlias(String type, Principal[] issuers, Socket socket) {
            return getServerAliases(type, issuers) == null ? null : ALIAS;
        }
        @Override public String chooseEngineServerAlias(String type, Principal[] issuers, javax.net.ssl.SSLEngine engine) {
            return chooseServerAlias(type, issuers, null);
        }
        @Override public X509Certificate[] getCertificateChain(String alias) {
            return ALIAS.equals(alias) ? new X509Certificate[]{certificate} : null;
        }
        @Override public PrivateKey getPrivateKey(String alias) { return ALIAS.equals(alias) ? key : null; }
    }

    static final class Listener implements AutoCloseable {
        private final SSLServerSocket server;
        private final String key = TransferData.randomKey(32);
        Listener(InetAddress address) throws Exception {
            server = (SSLServerSocket) serverContext().getServerSocketFactory().createServerSocket(0, 1, address);
            server.setSoTimeout(CONNECT_TIMEOUT);
        }

        JSONObject offer() {
            return TransferData.json("op", "tcp", "host", server.getInetAddress().getHostAddress(),
                    "port", server.getLocalPort(), "pin", pin, "key", key);
        }

        SSLSocket accept() throws Exception {
            SSLSocket socket = (SSLSocket) server.accept();
            try {
                socket.setSoTimeout(CONNECT_TIMEOUT);
                socket.setSendBufferSize(1024 * 1024);
                socket.startHandshake();
                String received = new DataInputStream(socket.getInputStream()).readUTF();
                if (!MessageDigest.isEqual(received.getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8))) {
                    throw new IOException("Could not authenticate the local connection.");
                }
                socket.setSoTimeout(TRANSFER_TIMEOUT);
                return socket;
            } catch (Exception failure) {
                socket.close();
                throw failure;
            }
        }

        @Override public void close() throws IOException { server.close(); }
    }

    static SSLSocket connect(JSONObject offer, JSONArray remote) throws Exception {
        String host = offer.getString("host");
        InetAddress address = privateAddress(host);
        int port = offer.getInt("port");
        InetAddress local = chooseAddress(remote, host);
        if (address == null || local == null || port < 1 || port > 65535) return null;
        byte[] expected = android.util.Base64.decode(offer.getString("pin"), android.util.Base64.DEFAULT);
        X509TrustManager trust = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Client certificates are not used.");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                try {
                    byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    if (MessageDigest.isEqual(expected, actual)) return;
                } catch (Exception error) { throw new CertificateException(error); }
                throw new CertificateException("The local transfer certificate did not match.");
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{trust}, null);
        SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket();
        try {
            socket.setSoTimeout(CONNECT_TIMEOUT);
            socket.setReceiveBufferSize(1024 * 1024);
            socket.bind(new InetSocketAddress(local, 0));
            socket.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT);
            socket.startHandshake();
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            output.writeUTF(offer.getString("key"));
            output.flush();
            socket.setSoTimeout(TRANSFER_TIMEOUT);
            return socket;
        } catch (Exception failure) {
            socket.close();
            throw failure;
        }
    }

    private DirectTcp() {}
}

package com.sendsnippet.app;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import javax.net.ssl.KeyManagerFactory;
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

    private static synchronized SSLContext serverContext() throws Exception {
        if (serverContext != null) return serverContext;
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        if (!keys.containsAlias(ALIAS)) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .build());
            generator.generateKeyPair();
        }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, null);
        byte[] certificate = keys.getCertificate(ALIAS).getEncoded();
        pin = android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(certificate),
                android.util.Base64.NO_WRAP);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        serverContext = context;
        return context;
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

    static SSLSocket connect(JSONObject offer, String remote) throws Exception {
        String host = offer.getString("host");
        InetAddress address = privateAddress(host);
        int port = offer.getInt("port");
        if (address == null || !host.equals(remote) || port < 1 || port > 65535) return null;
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

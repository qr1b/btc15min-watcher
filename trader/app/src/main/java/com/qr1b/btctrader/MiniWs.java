package com.qr1b.btctrader;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Minimal WebSocket client (TLS, text frames, ping/pong) for the live price feeds. */
final class MiniWs {
    private final SecureRandom rnd = new SecureRandom();
    private SSLSocket sock;
    private InputStream in;
    private OutputStream out;
    volatile boolean open;

    void connect(String host, String path) throws IOException { connect(host, path, null); }

    void connect(String host, String path, String[][] headers) throws IOException {
        SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
        sock = (SSLSocket) f.createSocket(host, 443);
        sock.setSoTimeout(30000);
        sock.startHandshake();
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, sock.getSession())) { close(); throw new IOException("certificate does not match " + host); }
        in = sock.getInputStream();
        out = sock.getOutputStream();
        byte[] k = new byte[16];
        rnd.nextBytes(k);
        String req = "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            + "Sec-WebSocket-Key: " + Base64.encodeToString(k, Base64.NO_WRAP) + "\r\nSec-WebSocket-Version: 13\r\nOrigin: https://polymarket.com\r\n";
        if (headers != null) for (String[] h : headers) req += h[0] + ": " + h[1] + "\r\n";
        req += "\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        StringBuilder head = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            head.append((char) c);
            if (head.length() > 8192) break;
            int n = head.length();
            if (n >= 4 && head.charAt(n - 4) == '\r' && head.charAt(n - 3) == '\n' && head.charAt(n - 2) == '\r' && head.charAt(n - 1) == '\n') break;
        }
        String status = head.toString().split("\r\n", 2)[0];
        if (!status.contains(" 101")) { close(); throw new IOException("feed refused: " + status); }
        open = true;
    }

    synchronized void send(String text) throws IOException { frame(0x1, text.getBytes(StandardCharsets.UTF_8)); }

    private synchronized void frame(int op, byte[] p) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0x80 | op);
        if (p.length < 126) b.write(0x80 | p.length);
        else if (p.length < 65536) { b.write(0x80 | 126); b.write(p.length >> 8); b.write(p.length & 0xff); }
        else { b.write(0x80 | 127); for (int i = 7; i >= 0; i--) b.write((int) ((long) p.length >> (8 * i)) & 0xff); }
        byte[] m = new byte[4];
        rnd.nextBytes(m);
        b.write(m, 0, 4);
        for (int i = 0; i < p.length; i++) b.write(p[i] ^ m[i & 3]);
        out.write(b.toByteArray());
        out.flush();
    }

    /** Next text message, or null when the connection closes. Answers pings itself. */
    String read() throws IOException {
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        while (true) {
            int b0 = in.read(), b1 = in.read();
            if (b0 < 0 || b1 < 0) { open = false; return null; }
            int op = b0 & 0x0f;
            boolean fin = (b0 & 0x80) != 0, masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7f;
            if (len == 126) len = (in.read() << 8) | in.read();
            else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | in.read(); }
            byte[] mask = new byte[4];
            if (masked) readFully(mask);
            if (len > 16 * 1024 * 1024) throw new IOException("frame too large");
            byte[] p = new byte[(int) len];
            readFully(p);
            if (masked) for (int i = 0; i < p.length; i++) p[i] ^= mask[i & 3];
            if (op == 0x8) { open = false; return null; }
            if (op == 0x9) { frame(0xA, p); continue; }
            if (op == 0xA) continue;
            msg.write(p, 0, p.length);
            if (fin) return msg.toString("UTF-8");
        }
    }

    private void readFully(byte[] b) throws IOException {
        int o = 0;
        while (o < b.length) { int n = in.read(b, o, b.length - o); if (n < 0) throw new IOException("closed"); o += n; }
    }

    void close() {
        open = false;
        try { if (sock != null) sock.close(); } catch (IOException ignored) { }
    }
}

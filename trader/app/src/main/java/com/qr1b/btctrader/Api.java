package com.qr1b.btctrader;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/**
 * Polymarket US API client.
 * Public market data: https://gateway.polymarket.us (no key).
 * Trading and account: https://api.polymarket.us, signed with the user's Ed25519 key:
 * X-PM-Access-Key, X-PM-Timestamp (ms) and X-PM-Signature = base64(Ed25519(timestamp + METHOD + path)),
 * where path excludes the query string (as in Polymarket's official SDK).
 */
final class Api {
    static String GATEWAY = "https://gateway.polymarket.us";
    static String API = "https://api.polymarket.us";
    static String GAMMA = "https://gamma-api.polymarket.com";
    static final String API_HOST = "api.polymarket.us";

    static {
        // No pooled keep-alive connections: Android's HTTP stack can silently resend a request
        // (an order!) when a reused connection turns out to be stale. A fresh connection each time is safer.
        System.setProperty("http.keepAlive", "false");
    }

    /** Phone clock minus Polymarket's clock, learned from the trading API's Date header (0 when within 3 s). */
    static volatile long clockOffset = 0;

    /** Time on Polymarket's clock: window timing and request signatures use this, not the raw phone clock. */
    static long now() { return System.currentTimeMillis() + clockOffset; }

    /** An HTTP error with the server's status and message. */
    static final class HttpError extends IOException {
        final int code;
        HttpError(int code, String msg) { super("HTTP " + code + (msg == null || msg.isEmpty() ? "" : ": " + msg)); this.code = code; }
    }

    private Api() { }

    /** Decode a base64 Ed25519 secret (32-byte seed, or 64-byte seed+public key). */
    static byte[] seed(String secretB64) {
        byte[] b = Base64.getDecoder().decode(secretB64.trim());
        if (b.length == 64) { byte[] s = new byte[32]; System.arraycopy(b, 0, s, 0, 32); return s; }
        if (b.length != 32) throw new IllegalArgumentException("secret key should be 32 or 64 bytes, got " + b.length);
        return b;
    }

    static String sign(byte[] seed, String message) {
        Ed25519Signer s = new Ed25519Signer();
        s.init(true, new Ed25519PrivateKeyParameters(seed, 0));
        byte[] m = message.getBytes(StandardCharsets.UTF_8);
        s.update(m, 0, m.length);
        return Base64.getEncoder().encodeToString(s.generateSignature());
    }

    /** Auth headers for a request; path is the request path without the query string. */
    static String[][] authHeaders(String keyId, byte[] seed, String method, String path) {
        String ts = Long.toString(now());
        return new String[][]{
            {"X-PM-Access-Key", keyId},
            {"X-PM-Timestamp", ts},
            {"X-PM-Signature", sign(seed, ts + method + path)},
        };
    }

    static String pub(String pathAndQuery) throws IOException { return send("GET", GATEWAY + pathAndQuery, null, null); }

    static String get(String url) throws IOException { return send("GET", url, null, null); }

    /** Signed request to the trading API. Never retried here: a lost reply to an order must not place a second one. */
    static String auth(Keys.Creds k, String method, String pathAndQuery, JSONObject body) throws IOException {
        if (k == null) throw new IOException("no API key saved");
        int q = pathAndQuery.indexOf('?');
        String path = q < 0 ? pathAndQuery : pathAndQuery.substring(0, q);
        return send(method, API + pathAndQuery, body == null ? null : body.toString(), authHeaders(k.id, k.seed, method, path));
    }

    private static String send(String method, String url, String body, String[][] headers) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(12000);
        c.setRequestMethod(method);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", "btc15m-trader/1");
        c.setRequestProperty("poly-correlation-id", UUID.randomUUID().toString());
        c.setRequestProperty("Connection", "close"); // never reuse a connection (a reused stale one can resend an order)
        if (headers != null) for (String[] h : headers) c.setRequestProperty(h[0], h[1]);
        try {
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
            }
            long sentAt = System.currentTimeMillis();
            int code = c.getResponseCode();
            if (headers != null) learnClock(c.getHeaderFieldDate("Date", 0), sentAt);
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : readAll(in);
            if (code >= 400) {
                String msg = text;
                try { JSONObject j = new JSONObject(text); msg = j.optString("message", j.optString("error", text)); } catch (Exception ignored) { }
                if (msg.length() > 300) msg = msg.substring(0, 300);
                throw new HttpError(code, msg);
            }
            return text;
        } finally {
            c.disconnect();
        }
    }

    /** Date has 1 s resolution: only correct the clock when the phone is more than 3 s off. */
    private static void learnClock(long serverMs, long sentAt) {
        if (serverMs <= 0) return;
        long local = (sentAt + System.currentTimeMillis()) / 2, diff = serverMs + 500 - local;
        clockOffset = Math.abs(diff) > 3000 && Math.abs(diff) < 24 * 3600 * 1000L ? diff : 0;
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }

    /** {"value": "0.55", "currency": "USD"} → 0.55 (also accepts a bare number or string). */
    static double amt(Object o) {
        if (o instanceof JSONObject) return parse(((JSONObject) o).optString("value", ""));
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (o instanceof String) return parse((String) o);
        return Double.NaN;
    }

    private static double parse(String s) { try { return Double.parseDouble(s); } catch (Exception e) { return Double.NaN; } }

    static JSONObject usd(double v) throws org.json.JSONException {
        return new JSONObject().put("value", String.format(java.util.Locale.US, "%.2f", v)).put("currency", "USD");
    }
}

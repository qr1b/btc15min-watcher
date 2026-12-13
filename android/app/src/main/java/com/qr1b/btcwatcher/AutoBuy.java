package com.qr1b.btcwatcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Paper auto-buy that runs in the app process (inside WatchService), so it works with the
 * screen off. During the chosen time window it follows Polymarket's live order-book feed and
 * checks the rule on every update, falling back to polling if the feed drops. Fills walk the
 * real book with the taker fee. The page collects the trades from "pending".
 */
public final class AutoBuy {
    static final String PREFS = "autobuy";
    private static final long WINDOW_MS = 15 * 60 * 1000L;

    private static Thread loop;
    private static volatile boolean running;
    private static volatile Context appCtx;

    // current window's market and live books
    private static long tokW = 0;
    private static String upTok, dnTok;
    private static final Map<String, TreeMap<Double, Double>> bids = new java.util.HashMap<>(), asks = new java.util.HashMap<>();
    private static final Map<String, Double> lastTrade = new java.util.HashMap<>();
    private static volatile long feedAt = 0, statAt = 0, noteAt = 0, openedAt = 0;
    private static volatile String src = "";
    private static MiniWs ws;
    private static Thread reader;
    private static volatile boolean buying = false;
    // cushion check: the window's price to beat and Bitcoin on the settlement scale
    // Bitcoin comes from Polymarket's Chainlink BTC/USD feed, the same price the markets settle on
    private static volatile double ptbV = 0, clPx = 0;
    private static volatile long ptbTry = 0, clAt = 0, clOpenedAt = 0, waitLogW = 0;
    private static volatile long clockOff = 0; // server time minus device time, from HTTP Date headers
    private static volatile okhttp3.WebSocket clWs;
    private static volatile boolean clOpen = false;
    private static volatile int clGen = 0; // which connection is current
    private static okhttp3.OkHttpClient okc;
    private static final String CL_SUB = "{\"action\":\"subscribe\",\"subscriptions\":[{\"topic\":\"crypto_prices_chainlink\",\"type\":\"*\",\"filters\":\"{\\\"symbol\\\":\\\"btc/usd\\\"}\"}]}";
    // what the checker saw in your time range this window, for the end-of-window summary
    private static volatile long sumW = 0, sumLoggedW = 0, oddLogAt = 0;
    private static volatile double sumLo = 999, sumHi = -1;
    private static volatile boolean sumInRange = false;

    private AutoBuy() { }

    static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static JSONObject cfg(Context c) {
        try { return new JSONObject(prefs(c).getString("cfg", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    static boolean armed(Context c) { return cfg(c).optBoolean("on", false); }

    /** Start or stop the background service to match the saved rule. */
    static void sync(Context c) {
        Context app = c.getApplicationContext();
        if (armed(app)) { if (!WatchService.running()) WatchService.start(app); }
        else if (WatchService.running()) WatchService.stop(app);
    }

    static boolean isRunning() { return WatchService.running() && loop != null; }

    static synchronized void startLoop(Context app) {
        appCtx = app;
        if (loop != null) return;
        running = true;
        loop = new Thread(() -> run(app), "autobuy");
        loop.start();
    }

    static synchronized void stopLoop() {
        running = false;
        if (loop != null) loop.interrupt();
        loop = null;
        closeFeed(); closeChainlink();
    }

    // ---------- log the page can show ----------
    static synchronized void log(Context c, String msg) {
        SharedPreferences p = prefs(c);
        try {
            JSONArray a = new JSONArray(p.getString("log", "[]"));
            if (a.length() > 0 && a.getString(a.length() - 1).endsWith("  " + msg)) return;
            a.put(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + msg);
            JSONArray b = new JSONArray();
            for (int i = Math.max(0, a.length() - 40); i < a.length(); i++) b.put(a.get(i));
            p.edit().putString("log", b.toString()).apply();
        } catch (Exception ignored) { }
    }

    // ---------- main loop: window timing, feed upkeep, polling fallback ----------
    private static void run(Context app) {
        while (running) {
            long wait = 1000;
            try { wait = step(app); }
            catch (InterruptedException e) { return; }
            catch (Exception e) {
                prefs(app).edit().putString("err", String.valueOf(e.getMessage())).apply();
                log(app, "problem: " + e.getMessage());
                wait = 3000;
            }
            try { Thread.sleep(Math.max(200, wait)); } catch (InterruptedException e) { return; }
        }
    }

    private static String fmt(double v) { return v == Math.rint(v) ? String.valueOf((long) v) : String.format(Locale.US, "%.1f", v); }

    private static String mmss(double s) { long t = Math.max(0, Math.round(s)); return String.format(Locale.US, "%d:%02d", t / 60, t % 60); }

    private static long step(Context app) throws Exception {
        JSONObject c = cfg(app);
        if (!c.optBoolean("on", false)) { closeFeed(); closeChainlink(); return 5000; }
        long now = System.currentTimeMillis(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        double left = (start + WINDOW_MS - now) / 1000.0;
        int hi = c.optInt("min", 3), lo = Math.max(0, Math.min(c.optInt("lo", 0), hi - 1));
        double from = hi * 60.0, to = Math.max(3, lo * 60.0);
        boolean done = prefs(app).getLong("done", 0) == w;
        String rule = c.optString("txt", "your rule");
        if (done || left < to) {
            if (!done && sumW == w && sumLoggedW != w) {
                sumLoggedW = w;
                String when = new SimpleDateFormat("HH:mm", Locale.US).format(new Date(start));
                if (sumHi < 0) log(app, "window " + when + ": no buy, no odds were read in your time range");
                else if (!sumInRange) log(app, String.format(Locale.US, "window %s: no buy, the %s's odds were %.0f%%–%.0f%% in your time range, never inside %s–%s%%",
                    when, "lead".equals(c.optString("side", "lead")) ? "leader" : c.optString("side"), sumLo, sumHi, fmt(c.optDouble("pct", 85)), fmt(c.optDouble("max", 99))));
                else log(app, "window " + when + ": no buy, the odds were in range but the cushion check never passed (see above)");
            }
            closeFeed(); closeChainlink();
            if (now - noteAt > 20000) { noteAt = now; WatchService.show("Paper auto-buy armed", (done ? "Done this window" : "Window passed") + " · next window in " + mmss(left)); }
            return Math.min(20000, (long) (left * 1000) + 1500);
        }
        if (left > from + 20) {
            closeFeed(); closeChainlink();
            if (now - noteAt > 20000) { noteAt = now; WatchService.show("Paper auto-buy armed", rule + " · starts in " + mmss(left - from)); }
            return Math.min(20000, (long) ((left - from - 20) * 1000) + 200);
        }
        // from 20 s before the time window: market tokens and the live feed
        if (tokW != w || upTok == null) { loadTokens(w); sumW = w; sumLo = 999; sumHi = -1; sumInRange = false; log(app, "window " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(start)) + ": market found"); }
        if (ws == null || (!ws.open && now - openedAt > 8000)) { openedAt = now; openFeed(app); }
        if (c.optDouble("gap", 0) > 0) {
            if (ptbV <= 0 && now - ptbTry > 10000) { ptbTry = now; try { loadPtb(w); } catch (Exception e) { } }
            ensureChainlink(app);
        }
        if (now - feedAt > 4000) { // feed quiet: poll the book instead
            pollBooks();
            if (!"polled".equals(src)) { src = "polled"; log(app, "live feed quiet, polling the order book"); }
            evaluate(app);
            return 1000;
        }
        return 1000;
    }

    // ---------- live feed ----------
    private static void openFeed(Context app) {
        closeFeed();
        final MiniWs s = new MiniWs();
        ws = s;
        final String u = upTok, d = dnTok;
        reader = new Thread(() -> {
            try {
                s.connect("ws-subscriptions-clob.polymarket.com", "/ws/market");
                s.send("{\"assets_ids\":[\"" + u + "\",\"" + d + "\"],\"type\":\"market\"}");
                log(app, "live feed connected");
                Thread ping = new Thread(() -> { while (s.open) { try { Thread.sleep(10000); s.send("PING"); } catch (Exception e) { return; } } });
                ping.start();
                String m;
                while ((m = s.read()) != null) {
                    if (m.isEmpty() || (m.charAt(0) != '{' && m.charAt(0) != '[')) continue;
                    if (apply(m)) { feedAt = System.currentTimeMillis(); if (!"live".equals(src)) src = "live"; evaluate(app); }
                }
                if (ws == s) log(app, "live feed closed");
            } catch (Exception e) {
                if (ws == s) log(app, "live feed error: " + e.getMessage());
            } finally { s.close(); }
        }, "autobuy-feed");
        reader.start();
    }

    // ---------- Chainlink BTC/USD (Polymarket's live data feed) ----------
    private static void ensureChainlink(Context app) {
        long now = System.currentTimeMillis();
        if (clWs != null && (clOpen || now - clOpenedAt < 8000)) return;
        if (clWs != null) clWs.cancel();
        clOpenedAt = now; clOpen = false;
        if (okc == null) okc = new okhttp3.OkHttpClient.Builder().pingInterval(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build();
        okhttp3.Request req = new okhttp3.Request.Builder().url("wss://ws-live-data.polymarket.com/").header("Origin", "https://polymarket.com").build();
        final boolean[] noted = {false};
        final int gen = ++clGen;
        clWs = okc.newWebSocket(req, new okhttp3.WebSocketListener() {
            @Override public void onOpen(okhttp3.WebSocket ws, okhttp3.Response resp) {
                if (clGen != gen) { ws.cancel(); return; }
                clOpen = true;
                ws.send(CL_SUB);
                log(app, "Chainlink Bitcoin price connected");
                final long openedAt = System.currentTimeMillis();
                new Thread(() -> {
                    boolean resent = false;
                    while (clGen == gen && clOpen) {
                        try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                        ws.send("PING"); // Polymarket's live data feed expects a PING every few seconds
                        if (!resent && clAt < openedAt && System.currentTimeMillis() - openedAt > 12000) {
                            resent = true; ws.send(CL_SUB);
                            log(app, "no Chainlink price yet, asked again");
                        }
                    }
                }, "autobuy-chainlink-ping").start();
            }
            @Override public void onMessage(okhttp3.WebSocket ws, String m) {
                if (clGen != gen || m.isEmpty()) return;
                try {
                    if (m.charAt(0) != '{') return; // PONG
                    JSONObject j = new JSONObject(m), pl = j.optJSONObject("payload");
                    if (!"crypto_prices_chainlink".equals(j.optString("topic")) || pl == null) {
                        if (!noted[0]) { noted[0] = true; log(app, "Chainlink feed said: " + (m.length() > 140 ? m.substring(0, 140) + "…" : m)); }
                        return;
                    }
                    if (!pl.optString("symbol", "btc").toLowerCase(Locale.US).contains("btc")) return;
                    double p = pl.optDouble("value", pl.optDouble("price", 0));
                    long ts = pl.optLong("timestamp", 0);
                    if (!(p > 0)) {
                        // the first reply can be a batch of recent prices: use the newest one
                        JSONArray d = pl.optJSONArray("data");
                        if (d == null || d.length() == 0) return;
                        JSONObject last = d.optJSONObject(d.length() - 1);
                        if (last == null) return;
                        p = last.optDouble("value", last.optDouble("price", 0)); ts = last.optLong("timestamp", 0);
                        if (!(p > 0)) return;
                    }
                    if (ts > 0 && ts < 100000000000L) ts *= 1000; // seconds → ms
                    if (ts > 0 && Math.abs(System.currentTimeMillis() + clockOff - ts) > 15000) return; // a replayed old price
                    if (clAt < clOpenedAt) log(app, String.format(Locale.US, "Chainlink Bitcoin price: $%,.2f", p));
                    clPx = p; clAt = System.currentTimeMillis();
                } catch (Exception ignored) { }
            }
            @Override public void onClosed(okhttp3.WebSocket ws, int code, String reason) {
                if (clGen == gen) { clOpen = false; log(app, "Chainlink Bitcoin price closed (" + code + (reason.isEmpty() ? "" : ", " + reason) + ")"); }
            }
            @Override public void onFailure(okhttp3.WebSocket ws, Throwable t, okhttp3.Response resp) {
                if (clGen == gen) { clOpen = false; log(app, "Chainlink Bitcoin price error: " + t.getMessage() + (resp != null ? " (HTTP " + resp.code() + ")" : "")); }
            }
        });
    }

    private static void closeChainlink() {
        okhttp3.WebSocket s = clWs; clWs = null; clGen++; clOpen = false; clPx = 0;
        if (s != null) s.cancel();
    }

    private static void closeFeed() {
        MiniWs s = ws; ws = null;
        if (s != null) s.close();
    }

    private static synchronized boolean apply(String text) throws Exception {
        boolean changed = false;
        Object root = text.charAt(0) == '[' ? new JSONArray(text) : new JSONObject(text);
        JSONArray list = root instanceof JSONArray ? (JSONArray) root : new JSONArray().put(root);
        for (int i = 0; i < list.length(); i++) {
            JSONObject m = list.optJSONObject(i); if (m == null) continue;
            String ev = m.optString("event_type", "");
            if ("book".equals(ev)) {
                String id = m.optString("asset_id");
                bids.put(id, levels(m.optJSONArray("bids")));
                asks.put(id, levels(m.optJSONArray("asks")));
                double lt = m.optDouble("last_trade_price", -1); if (lt > 0) lastTrade.put(id, lt);
                changed = true;
            } else if ("price_change".equals(ev)) {
                JSONArray ch = m.optJSONArray("price_changes");
                if (ch == null) { ch = m.optJSONArray("changes"); }
                if (ch == null) continue;
                for (int k = 0; k < ch.length(); k++) {
                    JSONObject x = ch.getJSONObject(k);
                    String id = x.optString("asset_id", m.optString("asset_id"));
                    TreeMap<Double, Double> side = x.optString("side").toUpperCase(Locale.US).startsWith("B") ? bids.get(id) : asks.get(id);
                    if (side == null) continue;
                    double px = x.optDouble("price", 0), sz = x.optDouble("size", 0);
                    if (sz > 0) side.put(px, sz); else side.remove(px);
                    changed = true;
                }
            } else if ("last_trade_price".equals(ev)) {
                lastTrade.put(m.optString("asset_id"), m.optDouble("price", -1));
                changed = true;
            }
        }
        return changed;
    }

    private static TreeMap<Double, Double> levels(JSONArray a) {
        TreeMap<Double, Double> t = new TreeMap<>();
        if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONObject l = a.optJSONObject(i); if (l == null) continue;
            double px = l.optDouble("price", 0), sz = l.optDouble("size", 0);
            if (px > 0 && sz > 0) t.put(px, sz);
        }
        return t;
    }

    private static void pollBooks() throws Exception {
        for (String id : new String[]{upTok, dnTok}) {
            JSONObject b = new JSONObject(get("https://clob.polymarket.com/book?token_id=" + id));
            synchronized (AutoBuy.class) {
                bids.put(id, levels(b.optJSONArray("bids")));
                asks.put(id, levels(b.optJSONArray("asks")));
                double lt = b.optDouble("last_trade_price", -1); if (lt > 0) lastTrade.put(id, lt);
            }
        }
    }

    /** Same midpoint rule as the app: (best bid + best ask) / 2, or the last trade when the spread is over 10¢. */
    private static synchronized double mid(String id) {
        TreeMap<Double, Double> a = asks.get(id), b = bids.get(id);
        Double ask = a == null || a.isEmpty() ? null : a.firstKey(), bid = b == null || b.isEmpty() ? null : b.lastKey();
        Double lt = lastTrade.get(id);
        if (ask != null && bid != null && ask - bid <= 0.1 + 1e-9) return (ask + bid) / 2;
        if (lt != null && lt > 0) return lt;
        if (ask != null && bid != null) return (ask + bid) / 2;
        return -1;
    }

    // ---------- the rule, checked on every live update ----------
    private static void evaluate(Context app) {
        if (buying || upTok == null) return;
        JSONObject c = cfg(app);
        if (!c.optBoolean("on", false)) return;
        long now = System.currentTimeMillis(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        if (start / 1000 != tokW) return;
        double left = (start + WINDOW_MS - now) / 1000.0;
        int hi = c.optInt("min", 3), lo = Math.max(0, Math.min(c.optInt("lo", 0), hi - 1));
        double up = mid(upTok), dn = mid(dnTok);
        if (now - statAt > 1000) {
            statAt = now;
            prefs(app).edit().putLong("lastAt", now).putFloat("lastUp", (float) up).putFloat("lastDn", (float) dn).putString("src", src).remove("err").apply();
            if (now - noteAt > 3000 && up > 0) { noteAt = now; WatchService.show("Paper auto-buy watching · " + (("live".equals(src)) ? "live odds" : "polling"),
                String.format(Locale.US, "Up %.0f%% · Down %.0f%% · %s left · %s", up * 100, dn * 100, mmss(left), c.optString("txt", ""))); }
        }
        if (!(up > 0) || !(dn > 0)) return;
        if (left > hi * 60 || left < Math.max(3, lo * 60)) return;
        if (prefs(app).getLong("done", 0) == w) return;
        if ((up + dn < 0.85 || up + dn > 1.15) && now - oddLogAt > 30000) {
            oddLogAt = now;
            log(app, String.format(Locale.US, "odds look off (Up %.1f%% + Down %.1f%% don't add up to about 100%%), re-reading the order book", up * 100, dn * 100));
            try { pollBooks(); } catch (Exception ignored) { }
            return;
        }
        String rule = c.optString("side", "lead");
        String side = "lead".equals(rule) ? (up >= dn ? "Up" : "Down") : rule;
        double pm = ("Up".equals(side) ? up : dn) * 100;
        if (sumW != w) { sumW = w; sumLo = 999; sumHi = -1; sumInRange = false; }
        sumLo = Math.min(sumLo, pm); sumHi = Math.max(sumHi, pm);
        if (pm < c.optDouble("pct", 85) || pm > c.optDouble("max", 99)) return;
        sumInRange = true;
        double gap = c.optDouble("gap", 0), ahead = Double.NaN;
        if (gap > 0) {
            // only Polymarket's official price to beat and a live Chainlink price: never an estimate
            double beat = ptbV > 0 ? ptbV : c.optLong("ptbW", 0) == w && c.optInt("ptbOff", 0) == 1 ? c.optDouble("ptb", 0) : 0;
            if (!(beat > 0) || now - clAt > 5000 || !(clPx > 0)) {
                if (waitLogW != -w) { waitLogW = -w; log(app, !(beat > 0) ? "odds in range, waiting for Polymarket's official price to beat" : "odds in range, waiting for the Chainlink Bitcoin price"); }
                return;
            }
            double px = clPx;
            ahead = "Up".equals(side) ? px - beat : beat - px;
            if (ahead < gap) {
                if (waitLogW != w) { waitLogW = w; log(app, String.format(Locale.US, "odds in range but %s is only $%.0f past the price to beat (needs $%.0f), still checking", side, ahead, gap)); }
                return;
            }
        }
        buying = true;
        prefs(app).edit().putLong("done", w).apply();
        log(app, String.format(Locale.US, "rule met: %s at %.1f%% with %s left (%s odds)", side, pm, mmss(left), src)
            + (Double.isNaN(ahead) ? "" : String.format(Locale.US, ", $%.0f past the price to beat", ahead)));
        final String fs = side; final double fpm = pm;
        new Thread(() -> { try { fill(app, c, fs, fpm, w, start); } catch (Exception e) { log(app, "fill failed: " + e.getMessage()); } finally { buying = false; } }, "autobuy-fill").start();
    }

    private static void fill(Context app, JSONObject c, String side, double pm, long w, long start) throws Exception {
        SharedPreferences p = prefs(app);
        double stake = c.optDouble("stake", 10), bal = c.optDouble("balance", 0) - pendingStake(p);
        if (stake > bal + 1e-9) { log(app, "skipped: not enough paper balance"); notify(app, "Auto-buy skipped", "Not enough paper balance."); return; }
        Thread.sleep(1000 + (long) (Math.random() * 1000)); // a real order takes a moment to land
        String tok = "Up".equals(side) ? upTok : dnTok;
        if (System.currentTimeMillis() - feedAt > 3000) pollBooks();
        List<double[]> book = new ArrayList<>();
        synchronized (AutoBuy.class) { TreeMap<Double, Double> a = asks.get(tok); if (a != null) for (Map.Entry<Double, Double> e : a.entrySet()) book.add(new double[]{e.getKey(), e.getValue()}); }
        double fee = c.optDouble("fee", 0.07), rem = stake, sh = 0, pxs = 0; int levels = 0;
        for (double[] l : book) {
            double cost = l[0] + fee * l[0] * (1 - l[0]), use = Math.min(rem, l[1] * cost);
            if (use <= 0) continue;
            double q = use / cost; sh += q; pxs += q * l[0]; rem -= use; levels++;
            if (rem <= 1e-6) break;
        }
        if (sh <= 0) { log(app, "missed: no asks for " + side); notify(app, "Auto-buy missed", "No asks to buy " + side + " from."); return; }
        double spent = stake - Math.max(0, rem), px = pxs / sh;
        long leftNow = Math.max(0, Math.round((start + WINDOW_MS - System.currentTimeMillis()) / 1000.0));
        JSONObject t = new JSONObject();
        t.put("id", "n" + Long.toString(System.currentTimeMillis(), 36));
        t.put("w", w); t.put("side", side); t.put("ask", px); t.put("top", book.get(0)[0]);
        t.put("c", spent / sh); t.put("stake", spent); t.put("sh", sh); t.put("t", System.currentTimeMillis() / 1000.0);
        t.put("left", leftNow); t.put("ai", JSONObject.NULL); t.put("res", JSONObject.NULL); t.put("closed", false); t.put("out", 0);
        t.put("auto", false); t.put("rule", c.optString("txt", "auto-buy rule")); t.put("lim", JSONObject.NULL); t.put("lv", levels);
        t.put("tp", c.optDouble("tp", 0) > 0 ? c.optDouble("tp") : JSONObject.NULL);
        t.put("sl", c.optDouble("sl", 0) > 0 ? c.optDouble("sl") : JSONObject.NULL);
        t.put("slUsd", c.optDouble("slUsd", 0) > 0 ? c.optDouble("slUsd") : JSONObject.NULL);
        t.put("native", true);
        synchronized (AutoBuy.class) {
            JSONArray pend = new JSONArray(p.getString("pending", "[]"));
            pend.put(t);
            p.edit().putString("pending", pend.toString()).apply();
        }
        String body = String.format(Locale.US, "Paper bought $%.2f at %.1f¢ with %s left · pays $%.2f if %s wins", spent, px * 100, mmss(leftNow), sh, side);
        log(app, "bought: " + body);
        notify(app, "Auto-buy: " + side + " at " + Math.round(pm) + "%", body);
    }

    private static double pendingStake(SharedPreferences p) {
        try { JSONArray a = new JSONArray(p.getString("pending", "[]")); double s = 0; for (int i = 0; i < a.length(); i++) s += a.getJSONObject(i).optDouble("stake", 0); return s; }
        catch (Exception e) { return 0; }
    }

    /** Hand over (and clear) trades made here. */
    static synchronized String take(Context c) {
        SharedPreferences p = prefs(c);
        String s = p.getString("pending", "[]");
        p.edit().putString("pending", "[]").apply();
        return s;
    }

    private static void loadTokens(long w) throws Exception {
        JSONArray ev = new JSONArray(get("https://gamma-api.polymarket.com/events?slug=btc-updown-15m-" + w));
        if (ev.length() == 0) throw new Exception("market not listed yet");
        JSONObject m = ev.getJSONObject(0).getJSONArray("markets").getJSONObject(0);
        JSONArray outs = new JSONArray(m.getString("outcomes")), toks = new JSONArray(m.getString("clobTokenIds"));
        String u = null, d = null;
        for (int i = 0; i < outs.length(); i++) {
            if (outs.getString(i).toLowerCase(Locale.US).contains("up")) u = toks.getString(i); else d = toks.getString(i);
        }
        if (u == null || d == null) throw new Exception("market tokens missing");
        synchronized (AutoBuy.class) { bids.clear(); asks.clear(); lastTrade.clear(); }
        closeFeed();
        upTok = u; dnTok = d; tokW = w; feedAt = 0; ptbV = 0; ptbTry = System.currentTimeMillis();
        ptbV = ptbOf(ev.getJSONObject(0));
    }

    /** Polymarket's official price to beat for the window (set shortly after it opens). */
    private static void loadPtb(long w) throws Exception {
        JSONArray ev = new JSONArray(get("https://gamma-api.polymarket.com/events?slug=btc-updown-15m-" + w));
        if (ev.length() > 0 && tokW == w) ptbV = ptbOf(ev.getJSONObject(0));
    }

    private static double ptbOf(JSONObject ev) {
        Object md = ev.opt("eventMetadata");
        try { if (md instanceof String) md = new JSONObject((String) md); } catch (Exception e) { return 0; }
        if (!(md instanceof JSONObject)) return 0;
        double v = ((JSONObject) md).optDouble("priceToBeat", 0);
        return v > 0 ? v : 0;
    }

    private static void notify(Context app, String title, String body) {
        NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel("autobuy", "Paper auto-buy", NotificationManager.IMPORTANCE_HIGH));
        Intent open = new Intent(app, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Notification n = new Notification.Builder(app, "autobuy")
            .setSmallIcon(R.drawable.ic_stat_watch)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(new Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(app, 7, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
            .build();
        try { nm.notify((int) (System.currentTimeMillis() % 100000) + 5000, n); } catch (SecurityException ignored) { }
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        c.setRequestProperty("Accept", "application/json");
        long t0 = System.currentTimeMillis();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
            long d = c.getDate(); // server clock, to tell a current Chainlink price from a replayed one
            if (d > 0) clockOff = d + 500 - (t0 + System.currentTimeMillis()) / 2;
            StringBuilder sb = new StringBuilder();
            String s;
            while ((s = r.readLine()) != null) sb.append(s);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }
}

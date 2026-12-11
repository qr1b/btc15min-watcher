package com.qr1b.btctrader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The auto-trader. While armed (inside TraderService, so it keeps going with the screen off):
 * finds each 15-minute Bitcoin Up or Down market on Polymarket US, follows its live best bid/ask,
 * and the first moment your rule matches (side, odds range, time left, cushion) it places one
 * real limit order (immediate-or-cancel, capped price) for your stake. A daily loss limit
 * stops new orders for the rest of the day. Order placement is never retried blindly: if the
 * reply is lost, it stops for that window and tells you to check Polymarket.
 */
final class Engine {
    static final String PREFS = "engine";
    private static final long WINDOW_MS = 15 * 60 * 1000L;
    private static final int MAX_ATTEMPTS = 3;

    private static Thread loop;
    private static volatile boolean running;

    // this window's market
    private static long mW = 0, mTry = 0;
    private static String upSlug, dnSlug, mTitle = "", mNote = "";
    private static boolean single, longIsUp = true;
    private static final Map<String, double[]> books = new HashMap<>(); // slug -> {bid, ask, last}
    private static volatile long feedAt = 0, pollAt = 0, openedAt = 0;
    private static volatile String src = "";
    private static MiniWs oddsWs;

    // Bitcoin on the settlement scale (Chainlink, via Polymarket's live data feed)
    private static MiniWs clWs;
    private static volatile long clOpenedAt = 0;
    private static volatile double clPx = 0;
    private static volatile long clAt = 0;
    private static final Map<Long, Double> clStart = new HashMap<>();
    private static volatile long ptbW = 0, ptbTry = 0;
    private static volatile double ptbV = 0;
    private static volatile String ptbSrc = "";
    private static final java.util.ArrayDeque<double[]> clHist = new java.util.ArrayDeque<>(); // {receivedMs, price}
    private static volatile long jumpLogAt = 0;

    // per-window order state
    private static volatile long attemptsW = 0, retryAt = 0, waitLogW = 0, capLogW = 0, lossLogDay = 0, balLogW = 0;
    private static volatile int attempts = 0;
    private static volatile boolean busy = false, selling = false;
    private static volatile String exitId = "";
    private static volatile int exitTries = 0;
    private static volatile long exitRetryAt = 0, exitLogAt = 0;

    // account
    private static volatile double balance = Double.NaN;
    private static volatile long balAt = 0, settleAt = 0, noteAt = 0, statAt = 0;

    // live numbers for the screen
    private static volatile double lUp = Double.NaN, lDn = Double.NaN, lUpAsk = Double.NaN, lDnAsk = Double.NaN;
    private static volatile long lAt = 0;

    private Engine() { }

    static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static JSONObject cfg(Context c) {
        try { return new JSONObject(prefs(c).getString("cfg", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    static boolean armed(Context c) { JSONObject x = cfg(c); return x.optBoolean("on", false) && (Keys.has(c) || x.optBoolean("watch", false)); }

    /** Seconds at the end of the window it won't buy in (at least 3). */
    static int noLast(JSONObject c) { return Math.max(3, Math.min(900, c.optInt("noLast", 20))); }

    static void sync(Context c) {
        Context app = c.getApplicationContext();
        if (armed(app)) { if (!TraderService.running()) TraderService.start(app); }
        else if (TraderService.running()) TraderService.stop(app);
    }

    static synchronized void startLoop(Context app) {
        if (loop != null) return;
        running = true;
        loop = new Thread(() -> run(app), "trader");
        loop.start();
    }

    static synchronized void stopLoop() {
        running = false;
        if (loop != null) loop.interrupt();
        loop = null;
        closeOdds();
        MiniWs s = clWs; clWs = null; if (s != null) s.close();
    }

    // ---------- log ----------
    static synchronized void log(Context c, String msg) {
        SharedPreferences p = prefs(c);
        try {
            JSONArray a = new JSONArray(p.getString("log", "[]"));
            if (a.length() > 0 && a.getString(a.length() - 1).endsWith("  " + msg)) return;
            a.put(new SimpleDateFormat("MMM d HH:mm:ss", Locale.US).format(new Date()) + "  " + msg);
            JSONArray b = new JSONArray();
            for (int i = Math.max(0, a.length() - 80); i < a.length(); i++) b.put(a.get(i));
            p.edit().putString("log", b.toString()).apply();
        } catch (Exception ignored) { }
    }

    private static String mmss(double s) { long t = Math.max(0, Math.round(s)); return String.format(Locale.US, "%d:%02d", t / 60, t % 60); }
    private static String money(double v) { return String.format(Locale.US, "$%.2f", v); }
    private static String cents(double p) { return String.format(Locale.US, "%.0f¢", p * 100); }

    // ---------- main loop ----------
    private static void run(Context app) {
        log(app, "auto-trader started");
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

    private static long step(Context app) throws Exception {
        JSONObject c = cfg(app);
        if (!c.optBoolean("on", false) || !(Keys.has(app) || c.optBoolean("watch", false))) { closeOdds(); return 5000; }
        long now = System.currentTimeMillis(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        double left = (start + WINDOW_MS - now) / 1000.0;
        ensureChainlink(app);
        if (now - settleAt > 20000) { settleAt = now; settleTrades(app); }
        if (now - balAt > 60000) refreshBalance(app);

        int hi = c.optInt("min", 3), lo = Math.max(0, Math.min(c.optInt("lo", 0), hi - 1));
        double from = hi * 60.0, to = Math.max(noLast(c), lo * 60.0);
        boolean done = prefs(app).getLong("done", 0) == w;
        String rule = c.optString("txt", "your rule");
        if (busy || selling) return 500; // an order is in flight: keep checking often
        boolean guard = hasExits(c) && openPos(app, w) != null && left > 2;
        if (!guard && (done || left < to)) {
            closeOdds();
            if (now - noteAt > 20000) { noteAt = now; TraderService.show("Auto-trader armed", (done ? "Done this window" : "Window passed") + " · next window in " + mmss(left)); }
            return Math.min(15000, (long) (left * 1000) + 1500);
        }
        if (!guard && left > from + 20) {
            closeOdds();
            if (now - noteAt > 20000) { noteAt = now; TraderService.show("Auto-trader armed", rule + " · starts in " + mmss(left - from)); }
            return Math.min(15000, (long) ((left - from - 20) * 1000) + 200);
        }
        // from 20 s before your time range: the market and its live prices
        if (mW != w || (upSlug == null && dnSlug == null)) {
            if (now - mTry < 5000) return 1000;
            mTry = now;
            findMarket(app, w);
        }
        if ((c.optDouble("gap", 0) > 0 || c.optBoolean("bsOn", false)) && ptbW != w && now - ptbTry > 10000) { ptbTry = now; loadPtb(app, w); }
        if (oddsWs == null || (!oddsWs.open && now - openedAt > 8000)) { openedAt = now; openOdds(app); }
        if (now - feedAt > 3000 && now - pollAt > 900) { // live feed quiet: poll best bid/ask instead
            pollAt = now;
            pollBbo();
            if (!"polled".equals(src)) { src = "polled"; log(app, "live prices quiet, polling instead"); }
            evaluate(app);
        }
        return 1000;
    }

    // ---------- finding the market ----------
    private static void findMarket(Context app, long w) throws Exception {
        JSONObject ev = null;
        String why = "";
        long end = w + 900;
        String[] urls = {
            "/v1/search?query=" + URLEncoder.encode("BTC Up or Down", "UTF-8") + "&status=active&limit=50",
            "/v1/search?query=" + URLEncoder.encode("Bitcoin Up or Down", "UTF-8") + "&status=active&limit=50",
            "/v1/events?active=true&closed=false&limit=100&endDateMin=" + iso(end - 120) + "&endDateMax=" + iso(end + 120),
            "/v1/search?query=bitcoin&status=active&limit=50",
        };
        for (String u : urls) {
            try {
                JSONObject r = new JSONObject(Api.pub(u));
                JSONArray evs = r.optJSONArray("events");
                if (evs == null) continue;
                for (int i = 0; i < evs.length() && ev == null; i++) {
                    JSONObject e = evs.optJSONObject(i);
                    if (e != null && isWindow(e, w)) ev = e;
                }
                if (ev != null) break;
            } catch (Exception e) { why = e.getMessage(); }
        }
        if (ev == null) throw new Exception("couldn't find this window's Bitcoin Up or Down market on Polymarket US" + (why.isEmpty() ? "" : " (" + why + ")"));
        JSONArray ms = ev.optJSONArray("markets");
        if (ms == null || ms.length() == 0) {
            JSONObject full = new JSONObject(Api.pub("/v1/events/slug/" + URLEncoder.encode(ev.optString("slug"), "UTF-8")));
            JSONObject e2 = full.optJSONObject("event");
            ms = e2 == null ? null : e2.optJSONArray("markets");
        }
        if (ms == null || ms.length() == 0) throw new Exception("market list missing for " + ev.optString("slug"));
        String up = null, dn = null, only = null, onlyOut = "";
        int open = 0;
        for (int i = 0; i < ms.length(); i++) {
            JSONObject m = ms.getJSONObject(i);
            if (m.optBoolean("closed", false)) continue;
            open++;
            String slug = m.optString("slug"), out = (m.optString("outcome") + " " + (m.optString("outcome").isEmpty() ? m.optString("title") : "")).toLowerCase(Locale.US);
            boolean isUp = out.matches(".*\\bup\\b.*") && !out.matches(".*\\bdown\\b.*");
            boolean isDn = out.matches(".*\\bdown\\b.*") && !out.matches(".*\\bup\\b.*");
            if (isUp) up = slug; else if (isDn) dn = slug;
            only = slug; onlyOut = m.optString("outcome");
        }
        String note;
        synchronized (Engine.class) {
            books.clear();
            if (up != null && dn != null) { upSlug = up; dnSlug = dn; single = false; note = "Up: " + up + " · Down: " + dn; }
            else if (open == 1 || up != null || dn != null) {
                single = true;
                if (up != null) { upSlug = up; longIsUp = true; note = "one market " + up + " (Yes/long = Up)"; }
                else if (dn != null) { upSlug = dn; longIsUp = false; note = "one market " + dn + " (Yes/long = Down)"; }
                else { upSlug = only; longIsUp = true; note = "one market " + only + " (outcome \"" + onlyOut + "\", taking Yes/long = Up)"; }
                dnSlug = null;
            } else throw new Exception("couldn't tell which market is Up in " + ev.optString("slug"));
            mW = w; mTitle = ev.optString("title"); mNote = note; feedAt = 0;
        }
        closeOdds();
        prefs(app).edit().putString("mkt", new JSONObject().put("w", w).put("title", mTitle).put("event", ev.optString("slug")).put("legs", note).toString()).apply();
        log(app, "market: " + mTitle + " · " + note);
    }

    private static boolean isWindow(JSONObject e, long w) {
        String t = (e.optString("title") + " " + e.optString("slug")).toLowerCase(Locale.US);
        if (!(t.contains("bitcoin") || t.contains("btc"))) return false;
        if (!(t.contains("up") || t.contains("down"))) return false;
        if (e.optBoolean("closed", false)) return false;
        long st = parseTime(e.optString("startTime", e.optString("startDate", ""))), en = parseTime(e.optString("endTime", e.optString("endDate", "")));
        if (en > 0 && Math.abs(en - (w + 900)) > 90) return false;
        if (st > 0) return Math.abs(st - w) <= 90;
        return en > 0 && (t.contains("15") || t.contains("fifteen"));
    }

    private static long parseTime(String s) {
        if (s == null || s.isEmpty()) return 0;
        try { return Instant.parse(s).getEpochSecond(); } catch (Exception e) { }
        try { return Instant.parse(s.replace(" ", "T") + (s.endsWith("Z") ? "" : "Z")).getEpochSecond(); } catch (Exception e) { return 0; }
    }

    private static String iso(long t) { return Instant.ofEpochSecond(t).toString(); }

    // ---------- live prices ----------
    private static void openOdds(Context app) {
        closeOdds();
        Keys.Creds k = Keys.load(app);
        if (k == null) return;
        final String a = upSlug, b = dnSlug;
        if (a == null) return;
        final MiniWs s = new MiniWs();
        oddsWs = s;
        new Thread(() -> {
            try {
                s.connect(Api.API_HOST, "/v1/ws/markets", Api.authHeaders(k.id, k.seed, "GET", "/v1/ws/markets"));
                JSONArray slugs = new JSONArray().put(a); if (b != null) slugs.put(b);
                s.send(new JSONObject().put("subscribe", new JSONObject().put("requestId", "odds").put("subscriptionType", "SUBSCRIPTION_TYPE_MARKET_DATA_LITE").put("marketSlugs", slugs)).toString());
                log(app, "live prices connected");
                String m;
                while ((m = s.read()) != null) {
                    if (m.isEmpty() || m.charAt(0) != '{') continue;
                    JSONObject j = new JSONObject(m);
                    if (j.has("error")) { log(app, "live prices error: " + j.opt("error")); continue; }
                    JSONObject d = j.optJSONObject("marketDataLite");
                    if (d == null) { JSONObject full = j.optJSONObject("marketData"); if (full != null) d = full; }
                    if (d == null) continue;
                    if (applyQuote(d)) { feedAt = System.currentTimeMillis(); if (!"live".equals(src)) src = "live"; evaluate(app); }
                }
                if (oddsWs == s) log(app, "live prices closed");
            } catch (Exception e) {
                if (oddsWs == s) log(app, "live prices: " + e.getMessage());
            } finally { s.close(); }
        }, "trader-odds").start();
    }

    private static void closeOdds() { MiniWs s = oddsWs; oddsWs = null; if (s != null) s.close(); }

    /** Accepts marketDataLite {marketSlug, bestBid, bestAsk, lastTradePx} or a full book {marketSlug, bids, offers, stats}. */
    private static synchronized boolean applyQuote(JSONObject d) {
        String slug = d.optString("marketSlug");
        if (slug.isEmpty() || !(slug.equals(upSlug) || slug.equals(dnSlug))) return false;
        double[] q = books.get(slug); if (q == null) { q = new double[]{Double.NaN, Double.NaN, Double.NaN}; books.put(slug, q); }
        if (d.has("bestBid") || d.has("bestAsk")) {
            q[0] = d.isNull("bestBid") ? Double.NaN : Api.amt(d.opt("bestBid"));
            q[1] = d.isNull("bestAsk") ? Double.NaN : Api.amt(d.opt("bestAsk"));
        } else if (d.has("bids") || d.has("offers")) {
            JSONArray bids = d.optJSONArray("bids"), offers = d.optJSONArray("offers");
            q[0] = best(bids, true); q[1] = best(offers, false);
        }
        double lt = d.has("lastTradePx") ? Api.amt(d.opt("lastTradePx")) : Double.NaN;
        if (Double.isNaN(lt) && d.optJSONObject("stats") != null) lt = Api.amt(d.optJSONObject("stats").opt("lastTradePx"));
        if (!Double.isNaN(lt) && lt > 0) q[2] = lt;
        return true;
    }

    private static double best(JSONArray lv, boolean bid) {
        double b = Double.NaN;
        if (lv != null) for (int i = 0; i < lv.length(); i++) {
            JSONObject l = lv.optJSONObject(i); if (l == null) continue;
            double px = Api.amt(l.opt("px"));
            if (Double.isNaN(px)) continue;
            if (Double.isNaN(b) || (bid ? px > b : px < b)) b = px;
        }
        return b;
    }

    private static void pollBbo() {
        for (String slug : new String[]{upSlug, dnSlug}) {
            if (slug == null) continue;
            try {
                JSONObject r = new JSONObject(Api.pub("/v1/markets/" + URLEncoder.encode(slug, "UTF-8") + "/bbo"));
                JSONObject d = r.optJSONObject("marketData");
                if (d != null) { if (!d.has("marketSlug")) d.put("marketSlug", slug); applyQuote(d); }
            } catch (Exception ignored) { }
        }
    }

    /** Midpoint like Polymarket shows: (bid + ask) / 2, or the last trade when the spread is over 10¢. */
    private static double mid(double[] q) {
        if (q == null) return Double.NaN;
        double b = q[0], a = q[1], lt = q[2];
        if (!Double.isNaN(a) && !Double.isNaN(b) && a - b <= 0.1 + 1e-9) return (a + b) / 2;
        if (!Double.isNaN(lt) && lt > 0) return lt;
        if (!Double.isNaN(a) && !Double.isNaN(b)) return (a + b) / 2;
        return Double.NaN;
    }

    /** {upMid, dnMid, upAsk, dnAsk, upBid, dnBid} in side terms (0..1). */
    private static synchronized double[] odds() {
        if (single) {
            double[] q = books.get(upSlug);
            if (q == null) return null;
            double m = mid(q), bid = q[0], ask = q[1];
            double up = longIsUp ? m : 1 - m;
            double upAsk = longIsUp ? ask : 1 - bid, dnAsk = longIsUp ? 1 - bid : ask;
            double upBid = longIsUp ? bid : 1 - ask, dnBid = longIsUp ? 1 - ask : bid;
            return new double[]{up, 1 - up, upAsk, dnAsk, upBid, dnBid};
        }
        double[] u = books.get(upSlug), d = books.get(dnSlug);
        if (u == null || d == null) return null;
        return new double[]{mid(u), mid(d), u[1], d[1], u[0], d[0]};
    }

    // ---------- Chainlink price (for the cushion) ----------
    private static void ensureChainlink(Context app) {
        long now = System.currentTimeMillis();
        if (clWs != null && (clWs.open || now - clOpenedAt < 8000)) return;
        clOpenedAt = now;
        final MiniWs s = new MiniWs();
        clWs = s;
        new Thread(() -> {
            try {
                s.connect("ws-live-data.polymarket.com", "/");
                s.send("{\"action\":\"subscribe\",\"subscriptions\":[{\"topic\":\"crypto_prices_chainlink\",\"type\":\"*\",\"filters\":\"{\\\"symbol\\\":\\\"btc/usd\\\"}\"}]}");
                Thread ping = new Thread(() -> { while (s.open) { try { Thread.sleep(5000); s.send("PING"); } catch (Exception e) { return; } } });
                ping.start();
                String m;
                while ((m = s.read()) != null) {
                    if (m.isEmpty() || m.charAt(0) != '{') continue;
                    JSONObject j = new JSONObject(m), pl = j.optJSONObject("payload");
                    if (!"crypto_prices_chainlink".equals(j.optString("topic")) || pl == null) continue;
                    if (!pl.optString("symbol", "btc").toLowerCase(Locale.US).contains("btc")) continue;
                    double p = pl.optDouble("value", pl.optDouble("price", 0));
                    if (!(p > 0)) continue;
                    long ts = pl.optLong("timestamp", System.currentTimeMillis());
                    clPx = p; clAt = System.currentTimeMillis();
                    synchronized (clHist) { clHist.addLast(new double[]{clAt, p}); while (!clHist.isEmpty() && clAt - clHist.peekFirst()[0] > 10 * 60 * 1000) clHist.removeFirst(); }
                    long w = ts / WINDOW_MS * WINDOW_MS / 1000;
                    if (ts - w * 1000 <= 3000) synchronized (clStart) { if (!clStart.containsKey(w)) { clStart.put(w, p); if (clStart.size() > 8) clStart.remove(java.util.Collections.min(clStart.keySet())); } }
                }
            } catch (Exception e) {
                if (clWs == s) log(app, "Bitcoin price feed: " + e.getMessage());
            } finally { s.close(); }
        }, "trader-chainlink").start();
    }

    /** Polymarket's official price to beat (same Chainlink window start), or the start price we saw ourselves. */
    private static void loadPtb(Context app, long w) {
        try {
            JSONArray ev = new JSONArray(Api.get("https://gamma-api.polymarket.com/events?slug=btc-updown-15m-" + w));
            if (ev.length() > 0) {
                Object md = ev.getJSONObject(0).opt("eventMetadata");
                if (md instanceof String) md = new JSONObject((String) md);
                double v = md instanceof JSONObject ? ((JSONObject) md).optDouble("priceToBeat", 0) : 0;
                if (v > 0) { ptbV = v; ptbW = w; ptbSrc = "official"; return; }
            }
        } catch (Exception ignored) { }
        Double own; synchronized (clStart) { own = clStart.get(w); }
        if (own != null) { ptbV = own; ptbW = w; ptbSrc = "chainlink"; }
    }

    /** How far Bitcoin ranged (high minus low) over the last sec seconds, or NaN without enough history. */
    static double moveIn(int sec) {
        long now = System.currentTimeMillis(), from = now - sec * 1000L;
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY, last = 0;
        boolean covered = false;
        synchronized (clHist) {
            double[] before = null;
            for (double[] h : clHist) {
                if (h[0] < from) { before = h; continue; }
                hi = Math.max(hi, h[1]); lo = Math.min(lo, h[1]); last = h[0];
            }
            if (before != null) { covered = true; hi = Math.max(hi, before[1]); lo = Math.min(lo, before[1]); last = Math.max(last, before[0]); }
        }
        // needs a price from before the period (so the whole period is seen) and a fresh one
        if (!covered || now - last > 5000 || hi < lo) return Double.NaN;
        return hi - lo;
    }

    // ---------- the rule ----------
    private static void evaluate(Context app) {
        JSONObject c = cfg(app);
        if (!c.optBoolean("on", false)) return;
        long now = System.currentTimeMillis(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        if (w != mW) return;
        double left = (start + WINDOW_MS - now) / 1000.0;
        double[] o = odds();
        if (o == null) return;
        lUp = o[0]; lDn = o[1]; lUpAsk = o[2]; lDnAsk = o[3]; lAt = now;
        if (hasExits(c)) checkExit(app, c, o, w, left);
        if (now - statAt > 3000 && !Double.isNaN(o[0])) {
            statAt = now;
            TraderService.show("Auto-trader watching · " + ("live".equals(src) ? "live prices" : "polling"),
                String.format(Locale.US, "Up %.0f%% · Down %.0f%% · %s left · %s", o[0] * 100, o[1] * 100, mmss(left), c.optString("txt", "")));
        }
        if (Double.isNaN(o[0]) || Double.isNaN(o[1])) return;
        int hi = c.optInt("min", 3), lo = Math.max(0, Math.min(c.optInt("lo", 0), hi - 1));
        if (left > hi * 60 || left < Math.max(noLast(c), lo * 60)) return;
        SharedPreferences p = prefs(app);
        if (busy || p.getLong("done", 0) == w) return;
        if (attemptsW != w) { attemptsW = w; attempts = 0; retryAt = 0; }
        if (now < retryAt) return;
        String rule = c.optString("side", "lead");
        String side = "lead".equals(rule) ? (o[0] >= o[1] ? "Up" : "Down") : rule;
        double pm = ("Up".equals(side) ? o[0] : o[1]) * 100, ask = "Up".equals(side) ? o[2] : o[3];
        if (pm < c.optDouble("pct", 85) || pm > c.optDouble("max", 99)) return;
        // cushion: Bitcoin at least $X past the price to beat on this side
        double gap = c.optDouble("gap", 0), ahead = Double.NaN;
        if (gap > 0) {
            if (ptbW != w || !(ptbV > 0) || now - clAt > 5000 || !(clPx > 0)) {
                if (waitLogW != -w) { waitLogW = -w; log(app, "odds in range, waiting for the price to beat / Bitcoin price"); }
                return;
            }
            ahead = "Up".equals(side) ? clPx - ptbV : ptbV - clPx;
            if (ahead < gap) {
                if (waitLogW != w) { waitLogW = w; log(app, String.format(Locale.US, "odds in range but %s is only $%.0f past the price to beat (needs $%.0f), still checking", side, ahead, gap)); }
                return;
            }
        }
        if (c.optBoolean("jumpOn", false)) {
            int sec = Math.max(10, Math.min(600, c.optInt("jumpSec", 60)));
            double amt = c.optDouble("jumpAmt", 50), mv = moveIn(sec);
            if (Double.isNaN(mv)) {
                if (now - jumpLogAt > 15000) { jumpLogAt = now; log(app, "odds in range, waiting for " + sec + " s of Bitcoin price history (big-jump filter)"); }
                return;
            }
            if (mv > amt) {
                if (now - jumpLogAt > 15000) { jumpLogAt = now; log(app, String.format(Locale.US, "odds in range but Bitcoin moved $%.0f in the last %d s (limit $%.0f), waiting for it to calm down", mv, sec, amt)); }
                return;
            }
        }
        double cap = Math.min(0.99, c.optDouble("max", 99) / 100 + 0.02);
        if (Double.isNaN(ask) || ask <= 0 || ask > cap) {
            if (capLogW != w) { capLogW = w; log(app, String.format(Locale.US, "%s odds in range but the ask (%s) is above your cap (%s), still checking", side, Double.isNaN(ask) ? "none" : cents(ask), cents(cap))); }
            return;
        }
        double stake = c.optDouble("stake", 5);
        // daily loss limit
        double limit = c.optDouble("loss", 0);
        if (limit > 0) {
            double lost = lossToday(app);
            if (lost + stake > limit + 1e-9) {
                long day = dayKey(now);
                if (lossLogDay != day) { lossLogDay = day; log(app, String.format(Locale.US, "daily loss limit: %s lost or at risk today, limit %s, no more orders today", money(lost), money(limit))); notify(app, "Auto-trader paused for today", "Daily loss limit reached (" + money(limit) + ")."); }
                return;
            }
        }
        if (!c.optBoolean("watch", false) && !Double.isNaN(balance) && balance < stake) {
            if (balLogW != w) { balLogW = w; log(app, "not enough buying power (" + money(balance) + ") for a " + money(stake) + " order"); }
            refreshBalanceAsync(app);
            return;
        }
        busy = true;
        attempts++;
        log(app, String.format(Locale.US, "rule met: %s at %.1f%% with %s left (%s prices)%s", side, pm, mmss(left), src,
            Double.isNaN(ahead) ? "" : String.format(Locale.US, ", $%.0f past the price to beat", ahead)));
        final String fs = side; final double fask = ask, fcap = cap, fpm = pm;
        new Thread(() -> {
            try { place(app, c, fs, fask, fcap, fpm, w, start); }
            catch (Exception e) { log(app, "order problem: " + e.getMessage()); }
            finally { busy = false; }
        }, "trader-order").start();
    }

    /** Order body: limit, immediate-or-cancel. Price is always the Yes/long price (Polymarket US rule). */
    static JSONObject orderBody(String slug, boolean buyLong, double limitSidePx, int qty) throws Exception {
        double longPx = buyLong ? Math.floor(limitSidePx * 100 + 1e-6) / 100 : Math.ceil((1 - limitSidePx) * 100 - 1e-6) / 100;
        return new JSONObject()
            .put("marketSlug", slug)
            .put("intent", buyLong ? "ORDER_INTENT_BUY_LONG" : "ORDER_INTENT_BUY_SHORT")
            .put("type", "ORDER_TYPE_LIMIT")
            .put("price", Api.usd(longPx))
            .put("quantity", qty)
            .put("tif", "TIME_IN_FORCE_IMMEDIATE_OR_CANCEL")
            .put("manualOrderIndicator", "MANUAL_ORDER_INDICATOR_AUTOMATIC")
            .put("synchronousExecution", true);
    }

    /** Which market and direction buys a side. */
    private static synchronized Object[] leg(String side) {
        if (single) return new Object[]{upSlug, "Up".equals(side) == longIsUp};
        return new Object[]{"Up".equals(side) ? upSlug : dnSlug, true};
    }

    private static void place(Context app, JSONObject c, String side, double ask, double cap, double pm, long w, long start) throws Exception {
        SharedPreferences p = prefs(app);
        double stake = c.optDouble("stake", 5);
        double limit = Math.min(cap, Math.floor((ask + 0.02) * 100 + 1e-6) / 100);
        int qty = (int) Math.floor(stake / limit + 1e-9);
        if (qty < 1) { log(app, "stake " + money(stake) + " is less than one contract at " + cents(limit)); p.edit().putLong("done", w).apply(); return; }
        Object[] lg = leg(side);
        String slug = (String) lg[0]; boolean buyLong = (Boolean) lg[1];
        if (c.optBoolean("watch", false)) { // watch-only: record what it would have bought at the ask, place nothing
            Thread.sleep(1000);
            long leftNow = Math.max(0, Math.round((start + WINDOW_MS - System.currentTimeMillis()) / 1000.0));
            int sq = (int) Math.floor(stake / ask + 1e-9);
            JSONObject t = new JSONObject()
                .put("id", "w" + System.currentTimeMillis()).put("sim", true)
                .put("w", w).put("side", side).put("slug", slug).put("long", buyLong)
                .put("qty", sq).put("px", ask).put("cost", sq * ask).put("fee", 0)
                .put("t", System.currentTimeMillis()).put("left", leftNow).put("odds", pm)
                .put("rule", c.optString("txt", "")).put("res", JSONObject.NULL).put("payout", JSONObject.NULL);
            addTrade(p, t);
            p.edit().putLong("done", w).apply();
            String msg = String.format(Locale.US, "WATCH-ONLY: would buy %d %s at %s for %s with %s left (no order placed)", sq, side, cents(ask), money(sq * ask), mmss(leftNow));
            log(app, msg);
            notify(app, "Watch-only: would buy " + side + " at " + Math.round(pm) + "%", msg);
            return;
        }
        Keys.Creds k = Keys.load(app);
        if (k == null) { log(app, "no API key, can't trade"); return; }
        JSONObject body = orderBody(slug, buyLong, limit, qty);
        String reply;
        try {
            reply = Api.auth(k, "POST", "/v1/orders", body);
        } catch (Api.HttpError e) {
            log(app, "order rejected: " + e.getMessage());
            if (e.code == 401 || e.code == 403) { p.edit().putLong("done", w).apply(); notify(app, "Auto-trader: key rejected", "Polymarket refused the API key. Check it in the app."); return; }
            if (attempts >= MAX_ATTEMPTS) { p.edit().putLong("done", w).apply(); log(app, "gave up on this window after " + attempts + " tries"); }
            else retryAt = System.currentTimeMillis() + 2000;
            if (attempts == 1) notify(app, "Auto-trader: order rejected", e.getMessage());
            return;
        } catch (Exception e) {
            // reply lost: the order may or may not exist. Never send another one this window.
            p.edit().putLong("done", w).apply();
            log(app, "order sent but no reply (" + e.getMessage() + "); not retrying this window, check Polymarket");
            notify(app, "Auto-trader: check your Polymarket orders", "An order for " + side + " was sent but the reply was lost. It won't retry this window.");
            return;
        }
        try {
            afterBuy(app, c, p, reply, side, slug, buyLong, limit, pm, w, start);
        } catch (Exception e) {
            // the order went through but its reply couldn't be read: never send another one this window
            p.edit().putLong("done", w).apply();
            log(app, "order placed but its reply couldn't be read (" + e.getMessage() + "); stopping for this window, check Polymarket");
            notify(app, "Auto-trader: check your Polymarket orders", "An order for " + side + " went through but its details couldn't be read.");
        }
    }

    private static void afterBuy(Context app, JSONObject c, SharedPreferences p, String reply, String side, String slug, boolean buyLong, double limit, double pm, long w, long start) throws Exception {
        JSONObject r = new JSONObject(reply);
        JSONArray ex = r.optJSONArray("executions");
        double filled = 0, longNotional = 0, fees = 0;
        String rejected = "";
        if (ex != null) for (int i = 0; i < ex.length(); i++) {
            JSONObject e = ex.getJSONObject(i);
            String type = e.optString("type");
            double sh = parseNum(e.opt("lastShares"));
            if (type.contains("REJECTED")) rejected = e.optString("orderRejectReason", e.optString("text", "rejected"));
            if (sh > 0 && (type.contains("FILL") || type.isEmpty())) {
                double px = Api.amt(e.opt("lastPx"));
                filled += sh; longNotional += sh * px;
                double f = Api.amt(e.opt("commissionNotionalCollected")); if (!Double.isNaN(f)) fees += f;
            }
        }
        if (filled <= 0) {
            log(app, "order not filled" + (rejected.isEmpty() ? " (no offers at or under " + cents(limit) + ")" : ": " + rejected));
            if (attempts >= MAX_ATTEMPTS) { p.edit().putLong("done", w).apply(); log(app, "gave up on this window after " + attempts + " tries"); }
            else retryAt = System.currentTimeMillis() + 2000;
            return;
        }
        double longAvg = longNotional / filled, sidePx = buyLong ? longAvg : 1 - longAvg;
        // A fill can't be worse than the limit. If the reported price only fits the limit when read
        // from the other side, the exchange quoted it in side terms: read it that way.
        if (Double.isNaN(sidePx) || sidePx > limit + 0.005) {
            double other = 1 - sidePx;
            if (!Double.isNaN(other) && other <= limit + 0.005) sidePx = other;
            else { log(app, "fill price looked wrong (" + longAvg + "), recording it at your limit " + cents(limit)); sidePx = limit; }
        }
        double cost = filled * sidePx;
        long leftNow = Math.max(0, Math.round((start + WINDOW_MS - System.currentTimeMillis()) / 1000.0));
        JSONObject t = new JSONObject()
            .put("id", r.optString("id", "o" + System.currentTimeMillis()))
            .put("w", w).put("side", side).put("slug", slug).put("long", buyLong)
            .put("qty", filled).put("px", sidePx).put("cost", cost).put("fee", fees)
            .put("t", System.currentTimeMillis()).put("left", leftNow).put("odds", pm)
            .put("rule", c.optString("txt", "")).put("res", JSONObject.NULL).put("payout", JSONObject.NULL);
        addTrade(p, t);
        p.edit().putLong("done", w).apply();
        String msg = String.format(Locale.US, "Bought %.0f %s at %s for %s%s with %s left · pays $%.2f if %s wins",
            filled, side, cents(sidePx), money(cost), fees > 0 ? " + " + money(fees) + " fee" : "", mmss(leftNow), filled, side);
        log(app, msg);
        notify(app, "Auto-trader bought " + side + " at " + Math.round(pm) + "%", msg);
        refreshBalanceAsync(app);
    }

    private static synchronized void addTrade(SharedPreferences p, JSONObject t) throws Exception {
        JSONArray a = new JSONArray(p.getString("trades", "[]"));
        a.put(t);
        JSONArray b = new JSONArray();
        for (int i = Math.max(0, a.length() - 300); i < a.length(); i++) b.put(a.get(i));
        p.edit().putString("trades", b.toString()).apply();
    }

    private static double parseNum(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (o instanceof JSONObject) return Api.amt(o);
        try { return Double.parseDouble(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    // ---------- auto-sell: stop loss, Bitcoin stop, take profit ----------
    static boolean hasExits(JSONObject c) {
        return c.optDouble("sl", 0) > 0 || c.optDouble("tp", 0) > 0 || c.optBoolean("bsOn", false);
    }

    /** This window's trade that still holds contracts and hasn't given up selling. */
    static JSONObject openPos(Context app, long w) {
        try {
            JSONArray a = new JSONArray(prefs(app).getString("trades", "[]"));
            for (int i = a.length() - 1; i >= 0; i--) {
                JSONObject t = a.getJSONObject(i);
                if (t.optLong("w") != w) continue;
                if (t.isNull("res") && !t.optBoolean("exitDone", false) && t.optDouble("qty") - t.optDouble("sold", 0) >= 1) return t;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private interface Edit { void apply(JSONObject t) throws Exception; }

    private static synchronized void editTrade(Context app, String id, Edit e) {
        SharedPreferences p = prefs(app);
        try {
            JSONArray a = new JSONArray(p.getString("trades", "[]"));
            for (int i = 0; i < a.length(); i++) if (id.equals(a.getJSONObject(i).optString("id"))) { e.apply(a.getJSONObject(i)); break; }
            p.edit().putString("trades", a.toString()).apply();
        } catch (Exception ignored) { }
    }

    static JSONObject sellBody(String slug, boolean isLong, double minSidePx, int qty) throws Exception {
        double longPx = isLong ? Math.floor(minSidePx * 100 + 1e-6) / 100 : Math.ceil((1 - minSidePx) * 100 - 1e-6) / 100;
        longPx = Math.max(0.01, Math.min(0.99, longPx));
        return new JSONObject()
            .put("marketSlug", slug)
            .put("intent", isLong ? "ORDER_INTENT_SELL_LONG" : "ORDER_INTENT_SELL_SHORT")
            .put("type", "ORDER_TYPE_LIMIT")
            .put("price", Api.usd(longPx))
            .put("quantity", qty)
            .put("tif", "TIME_IN_FORCE_IMMEDIATE_OR_CANCEL")
            .put("manualOrderIndicator", "MANUAL_ORDER_INDICATOR_AUTOMATIC")
            .put("synchronousExecution", true);
    }

    private static void checkExit(Context app, JSONObject c, double[] o, long w, double left) {
        if (selling || o.length < 6) return;
        JSONObject t = openPos(app, w);
        if (t == null) return;
        long now = System.currentTimeMillis();
        String id = t.optString("id"), side = t.optString("side");
        if (!id.equals(exitId)) { exitId = id; exitTries = 0; exitRetryAt = 0; }
        if (now < exitRetryAt) return;
        boolean up = "Up".equals(side);
        double mid = up ? o[0] : o[1], bid = up ? o[4] : o[5];
        double tp = c.optDouble("tp", 0) / 100, sl = c.optDouble("sl", 0) / 100;
        String why = null; boolean stop = true;
        if (tp > 0 && !Double.isNaN(bid) && bid >= tp - 1e-9) { why = "take profit: " + side + " bid " + cents(bid); stop = false; }
        else if (sl > 0 && !Double.isNaN(mid) && mid <= sl + 1e-9) why = "stop loss: " + side + " fell to " + cents(mid);
        else if (c.optBoolean("bsOn", false) && ptbW == w && ptbV > 0 && now - clAt < 5000 && clPx > 0) {
            double ahead = up ? clPx - ptbV : ptbV - clPx, need = c.optDouble("bs", 0);
            if (ahead < need) why = ahead >= 0 ? String.format(Locale.US, "Bitcoin stop: only $%.0f past the price to beat", ahead) : String.format(Locale.US, "Bitcoin stop: $%.0f on the wrong side of the price to beat", -ahead);
        }
        if (why == null) return;
        if (Double.isNaN(bid) || bid < 0.01) {
            if (now - exitLogAt > 10000) { exitLogAt = now; log(app, why + ", but nobody is bidding for " + side + " right now, still trying"); }
            return;
        }
        // stops take the bid with up to 3¢ of slippage; take profit sells at your target or better
        double limit = stop ? Math.max(0.01, bid - 0.03) : tp;
        int qty = (int) Math.floor(t.optDouble("qty") - t.optDouble("sold", 0) + 1e-9);
        if (qty < 1) return;
        selling = true;
        exitTries++;
        log(app, why + String.format(Locale.US, ", selling %d with %s left", qty, mmss(left)));
        final String fwhy = why; final double flimit = limit;
        new Thread(() -> {
            try { if (t.optBoolean("sim", false)) simSell(app, t, qty, bid, fwhy); else sell(app, t, qty, flimit, fwhy); }
            catch (Exception e) { log(app, "sell problem: " + e.getMessage()); exitRetryAt = System.currentTimeMillis() + 1500; }
            finally { selling = false; }
        }, "trader-sell").start();
    }

    private static void simSell(Context app, JSONObject t, int qty, double bid, String why) {
        String id = t.optString("id"), side = t.optString("side");
        final double[] tot = {0};
        editTrade(app, id, x -> {
            double proceeds = qty * bid;
            x.put("sold", (double) qty).put("proceeds", proceeds).put("sellPx", bid).put("exitWhy", why).put("payout", proceeds).put("res", "sold");
            tot[0] = proceeds - x.optDouble("cost");
        });
        String msg = String.format(Locale.US, "WATCH-ONLY: would sell %d %s at %s (%s) · result %s%s", qty, side, cents(bid), why, tot[0] >= 0 ? "+" : "−", money(Math.abs(tot[0])));
        log(app, msg);
        notify(app, "Watch-only: would sell " + side, msg);
    }

    private static void sell(Context app, JSONObject t, int qty, double limit, String why) throws Exception {
        Keys.Creds k = Keys.load(app);
        if (k == null) return;
        String id = t.optString("id"), side = t.optString("side");
        boolean isLong = t.optBoolean("long", true);
        JSONObject body = sellBody(t.getString("slug"), isLong, limit, qty);
        String reply;
        try {
            reply = Api.auth(k, "POST", "/v1/orders", body);
        } catch (Api.HttpError e) {
            log(app, "sell rejected: " + e.getMessage());
            if (exitTries >= 5) { editTrade(app, id, x -> x.put("exitDone", true)); notify(app, "Auto-sell failed", side + ": " + e.getMessage() + ". Check Polymarket."); }
            else exitRetryAt = System.currentTimeMillis() + 1500;
            return;
        } catch (Exception e) {
            editTrade(app, id, x -> x.put("exitDone", true));
            log(app, "sell sent but no reply (" + e.getMessage() + "); not retrying, check Polymarket");
            notify(app, "Auto-trader: check your Polymarket position", "A sell for " + side + " was sent but the reply was lost.");
            return;
        }
        try {
            afterSell(app, t, reply, limit, why);
        } catch (Exception e) {
            editTrade(app, id, x -> x.put("exitDone", true));
            log(app, "sell went through but its reply couldn't be read (" + e.getMessage() + "); not retrying, check Polymarket");
            notify(app, "Auto-trader: check your Polymarket position", "A sell for " + side + " went through but its details couldn't be read.");
        }
    }

    private static void afterSell(Context app, JSONObject t, String reply, double limit, String why) throws Exception {
        String id = t.optString("id"), side = t.optString("side");
        boolean isLong = t.optBoolean("long", true);
        JSONObject r = new JSONObject(reply);
        JSONArray ex = r.optJSONArray("executions");
        double got = 0, longNotional = 0, fees = 0;
        if (ex != null) for (int i = 0; i < ex.length(); i++) {
            JSONObject e = ex.getJSONObject(i);
            double sh = parseNum(e.opt("lastShares"));
            if (sh > 0 && (e.optString("type").contains("FILL") || e.optString("type").isEmpty())) {
                got += sh; longNotional += sh * Api.amt(e.opt("lastPx"));
                double f = Api.amt(e.opt("commissionNotionalCollected")); if (!Double.isNaN(f)) fees += f;
            }
        }
        if (got <= 0) {
            log(app, "sell not filled (no bids at or above " + cents(limit) + ")");
            if (exitTries >= 5) { editTrade(app, id, x -> x.put("exitDone", true)); log(app, "gave up selling after " + exitTries + " tries"); notify(app, "Auto-sell couldn't fill", side + ": no buyers near the price. Check Polymarket."); }
            else exitRetryAt = System.currentTimeMillis() + 1500;
            return;
        }
        double longAvg = longNotional / got, px = isLong ? longAvg : 1 - longAvg;
        if (Double.isNaN(px) || px < limit - 0.005) { double other = 1 - px; px = !Double.isNaN(other) && other >= limit - 0.005 ? other : limit; }
        final double fgot = got, fpx = px, ffees = fees;
        final boolean[] all = {false};
        final double[] tot = {0};
        editTrade(app, id, x -> {
            double sold = x.optDouble("sold", 0) + fgot, proceeds = x.optDouble("proceeds", 0) + fgot * fpx;
            x.put("sold", sold).put("proceeds", proceeds).put("fee", x.optDouble("fee", 0) + ffees).put("sellPx", fpx).put("exitWhy", why);
            if (x.optDouble("qty") - sold < 1) { x.put("payout", proceeds).put("res", "sold"); all[0] = true; }
            tot[0] = proceeds - x.optDouble("cost") - x.optDouble("fee", 0);
        });
        String msg = String.format(Locale.US, "Sold %.0f %s at %s (%s)%s", got, side, cents(px), why, all[0] ? String.format(Locale.US, " · result %s%s", tot[0] >= 0 ? "+" : "−", money(Math.abs(tot[0]))) : ", rest still held");
        log(app, msg);
        notify(app, "Auto-sold " + side, msg);
        refreshBalanceAsync(app);
    }

    // ---------- results and the daily loss limit ----------
    static long dayKey(long ms) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(ms);
        return cal.get(java.util.Calendar.YEAR) * 1000L + cal.get(java.util.Calendar.DAY_OF_YEAR);
    }

    /** Money lost today, counting trades not settled yet as lost (so the limit is never overshot). */
    static double lossToday(Context app) {
        long day = dayKey(System.currentTimeMillis());
        double spent = 0, back = 0;
        try {
            JSONArray a = new JSONArray(prefs(app).getString("trades", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject t = a.getJSONObject(i);
                if (dayKey(t.optLong("t")) != day || t.optBoolean("sim", false)) continue;
                spent += t.optDouble("cost", 0) + t.optDouble("fee", 0);
                back += t.isNull("payout") ? t.optDouble("proceeds", 0) : t.optDouble("payout", 0);
            }
        } catch (Exception ignored) { }
        return Math.max(0, spent - back);
    }

    private static void settleTrades(Context app) {
        SharedPreferences p = prefs(app);
        try {
            JSONArray a = new JSONArray(p.getString("trades", "[]"));
            boolean changed = false;
            long now = System.currentTimeMillis() / 1000;
            for (int i = 0; i < a.length(); i++) {
                JSONObject t = a.getJSONObject(i);
                if (!t.isNull("res") || now < t.optLong("w") + 900 + 20 || now > t.optLong("w") + 6 * 3600) continue;
                try {
                    JSONObject s = new JSONObject(Api.pub("/v1/markets/" + URLEncoder.encode(t.getString("slug"), "UTF-8") + "/settlement"));
                    if (!s.has("settlement") || s.isNull("settlement")) continue;
                    double v = s.getDouble("settlement"); if (v > 1) v /= 100;
                    double sideVal = t.optBoolean("long", true) ? v : 1 - v;
                    double payout = t.optDouble("proceeds", 0) + Math.max(0, t.optDouble("qty") - t.optDouble("sold", 0)) * sideVal;
                    t.put("payout", payout).put("res", sideVal >= 0.5 ? "won" : "lost");
                    changed = true;
                    log(app, String.format(Locale.US, "%s %s: %s (paid %s on %s)", new SimpleDateFormat("HH:mm", Locale.US).format(new Date(t.optLong("w") * 1000)), t.optString("side"), sideVal >= 0.5 ? "won" : "lost", money(payout), money(t.optDouble("cost"))));
                } catch (Exception ignored) { }
            }
            if (changed) synchronized (Engine.class) {
                // merge results into the latest list (another trade may have been added meanwhile)
                JSONArray cur = new JSONArray(p.getString("trades", "[]"));
                Map<String, JSONObject> byId = new HashMap<>();
                for (int i = 0; i < a.length(); i++) byId.put(a.getJSONObject(i).optString("id"), a.getJSONObject(i));
                for (int i = 0; i < cur.length(); i++) { JSONObject x = byId.get(cur.getJSONObject(i).optString("id")); if (x != null && !x.isNull("res")) cur.put(i, x); }
                p.edit().putString("trades", cur.toString()).apply();
            }
        } catch (Exception ignored) { }
    }

    // ---------- account ----------
    static void refreshBalance(Context app) {
        balAt = System.currentTimeMillis();
        Keys.Creds k = Keys.load(app);
        if (k == null) return;
        try {
            JSONObject r = new JSONObject(Api.auth(k, "GET", "/v1/account/balances", null));
            JSONArray b = r.optJSONArray("balances");
            if (b != null && b.length() > 0) {
                JSONObject x = b.getJSONObject(0);
                balance = x.has("buyingPower") ? x.optDouble("buyingPower") : x.optDouble("currentBalance");
                prefs(app).edit().putFloat("bal", (float) balance).putLong("balAt", balAt).remove("authErr").apply();
            }
        } catch (Api.HttpError e) {
            if (e.code == 401 || e.code == 403) prefs(app).edit().putString("authErr", e.getMessage()).apply();
        } catch (Exception ignored) { }
    }

    private static void refreshBalanceAsync(Context app) { new Thread(() -> refreshBalance(app), "trader-bal").start(); }

    /** Check the key, the market and a preview order without placing anything. Result is logged and returned. */
    static String test(Context app) {
        StringBuilder out = new StringBuilder();
        Keys.Creds k = Keys.load(app);
        if (k == null) return "No API key saved.";
        try {
            JSONObject r = new JSONObject(Api.auth(k, "GET", "/v1/account/balances", null));
            JSONArray b = r.optJSONArray("balances");
            JSONObject x = b != null && b.length() > 0 ? b.getJSONObject(0) : new JSONObject();
            balance = x.has("buyingPower") ? x.optDouble("buyingPower") : x.optDouble("currentBalance", Double.NaN);
            balAt = System.currentTimeMillis();
            prefs(app).edit().putFloat("bal", (float) balance).putLong("balAt", balAt).remove("authErr").apply();
            out.append("✓ API key works. Buying power ").append(Double.isNaN(balance) ? "unknown" : money(balance)).append(".\n");
        } catch (Exception e) {
            out.append("✗ API key check failed: ").append(e.getMessage()).append("\n");
            log(app, "test: key check failed: " + e.getMessage());
            return out.toString();
        }
        long now = System.currentTimeMillis(), w = now / WINDOW_MS * WINDOW_MS / 1000;
        try {
            findMarket(app, w);
            out.append("✓ Found this window's market: ").append(mTitle).append(" (").append(mNote).append(").\n");
        } catch (Exception e) {
            out.append("✗ ").append(e.getMessage()).append("\n");
            return out.toString();
        }
        try {
            pollBbo();
            double[] o = odds();
            if (o == null || Double.isNaN(o[2])) throw new Exception("no prices yet");
            out.append(String.format(Locale.US, "✓ Prices: Up %.0f%% (ask %s) · Down %.0f%% (ask %s).\n", o[0] * 100, cents(o[2]), o[1] * 100, Double.isNaN(o[3]) ? "none" : cents(o[3])));
            Object[] lg = leg("Up");
            double lim = Math.min(0.99, Math.floor((o[2] + 0.02) * 100) / 100);
            JSONObject req = orderBody((String) lg[0], (Boolean) lg[1], lim, 1);
            JSONObject pr = new JSONObject(Api.auth(k, "POST", "/v1/order/preview", new JSONObject().put("request", req)));
            JSONObject ord = pr.optJSONObject("order");
            out.append("✓ Order preview accepted (nothing was placed)");
            if (ord != null) out.append(": ").append(ord.optString("intent", "")).append(" ").append(ord.optString("quantity", "")).append(" at ").append(ord.has("price") ? cents(Api.amt(ord.opt("price"))) : "?");
            out.append(".\n");
        } catch (Exception e) {
            out.append("✗ Order preview: ").append(e.getMessage()).append("\n");
        }
        log(app, "test: " + out.toString().trim().replace("\n", " | "));
        return out.toString();
    }

    /** Kill switch: disarm and cancel any open orders. */
    static String stopAll(Context app) {
        try {
            JSONObject c = cfg(app); c.put("on", false);
            prefs(app).edit().putString("cfg", c.toString()).apply();
        } catch (Exception ignored) { }
        sync(app);
        String res = "Auto-trader off.";
        Keys.Creds k = Keys.load(app);
        if (k != null) {
            try {
                JSONObject r = new JSONObject(Api.auth(k, "POST", "/v1/orders/open/cancel", new JSONObject()));
                JSONArray ids = r.optJSONArray("canceledOrderIds");
                res += " Cancelled " + (ids == null ? 0 : ids.length()) + " open order(s).";
            } catch (Exception e) { res += " Couldn't cancel open orders: " + e.getMessage(); }
        }
        log(app, "STOP: " + res);
        return res;
    }

    // ---------- screen ----------
    static JSONObject live(Context app) throws Exception {
        long now = System.currentTimeMillis(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        SharedPreferences p = prefs(app);
        JSONObject j = new JSONObject();
        j.put("w", w).put("left", (start + WINDOW_MS - now) / 1000.0);
        if (now - lAt < 15000) j.put("up", lUp).put("dn", lDn).put("upAsk", lUpAsk).put("dnAsk", lDnAsk).put("at", lAt).put("src", src);
        if (now - clAt < 15000) j.put("btc", clPx);
        if (ptbW == w && ptbV > 0) j.put("ptb", ptbV).put("ptbSrc", ptbSrc);
        j.put("running", TraderService.running());
        j.put("done", p.getLong("done", 0) == w);
        j.put("bal", p.contains("bal") ? p.getFloat("bal", 0) : JSONObject.NULL).put("balAt", p.getLong("balAt", 0));
        j.put("authErr", p.getString("authErr", ""));
        j.put("lossToday", lossToday(app));
        j.put("mkt", new JSONObject(p.getString("mkt", "{}")));
        j.put("err", p.getString("err", ""));
        return j;
    }

    static void notify(Context app, String title, String body) {
        NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel("trades", "Trades", NotificationManager.IMPORTANCE_HIGH));
        Intent open = new Intent(app, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Notification n = new Notification.Builder(app, "trades")
            .setSmallIcon(R.drawable.ic_stat_trade)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(new Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(app, 7, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
            .build();
        try { nm.notify((int) (System.currentTimeMillis() % 100000) + 5000, n); } catch (SecurityException ignored) { }
    }
}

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
    private static volatile int gen = 0;
    /** Held while deciding to buy or sell, so the live feed and the poller can't both place an order. */
    private static final Object DECIDE = new Object();

    // this window's market
    private static long mW = 0, mTry = 0;
    private static String upSlug, dnSlug, mTitle = "", mNote = "";
    private static boolean single, longIsUp = true;
    private static final Map<String, double[]> books = new HashMap<>(); // slug -> {bid, ask, last, updatedMs}
    private static final long STALE_MS = 5000;
    private static volatile long feedAt = 0, pollAt = 0, openedAt = 0;
    private static volatile String src = "";
    private static MiniWs oddsWs;

    // Bitcoin on the settlement scale (Chainlink, via Polymarket's live data feed)
    private static MiniWs clWs;
    private static volatile long clOpenedAt = 0;
    private static volatile double clPx = 0;
    private static volatile long clAt = 0;
    private static final Map<Long, Double> clStart = new HashMap<>();
    private static volatile long ptbW = 0;
    private static volatile double ptbV = 0;
    private static volatile String ptbSrc = "";
    private static final java.util.ArrayDeque<double[]> clHist = new java.util.ArrayDeque<>(); // {receivedMs, price}
    private static volatile long jumpLogAt = 0;

    // the same window on Polymarket's main (international) site: a check that Up really is Up here
    private static volatile long intlW = 0, intlAt = 0, gammaAt = 0, sideLogW = 0;
    private static volatile double intlUp = Double.NaN;
    private static volatile boolean mapGuess = false; // true when the Up side was assumed, not read from the market

    // per-window order state
    private static volatile long attemptsW = 0, retryAt = 0, waitLogW = 0, capLogW = 0, spreadLogW = 0, keyNoteW = 0, lossLogDay = 0, balLogW = 0;
    private static volatile int attempts = 0;
    private static volatile boolean busy = false, selling = false;
    private static volatile String exitId = "";
    private static volatile int exitTries = 0, exitRejects = 0;
    private static volatile long exitRetryAt = 0, exitLogAt = 0, stopSeenAt = 0;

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
        final int my = ++gen;
        loop = new Thread(() -> run(app, my), "trader");
        loop.start();
    }

    static synchronized void stopLoop() {
        gen++;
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
    private static void run(Context app, int my) {
        log(app, "auto-trader started");
        recoverInflight(app);
        while (gen == my) {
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
        long now = Api.now(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        double left = (start + WINDOW_MS - now) / 1000.0;
        ensureChainlink(app);
        if (now - settleAt > 20000) { settleAt = now; settleNow(app); }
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
        if (now - gammaAt > (ptbW == w && intlW == w ? 20000 : 8000)) { gammaAt = now; loadGamma(app, w); }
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
            mapGuess = false;
            if (up != null && dn != null) { upSlug = up; dnSlug = dn; single = false; note = "Up: " + up + " · Down: " + dn; }
            else if (open == 1 || up != null || dn != null) {
                single = true;
                if (up != null) { upSlug = up; longIsUp = true; note = "one market " + up + " (Yes/long = Up)"; }
                else if (dn != null) { upSlug = dn; longIsUp = false; note = "one market " + dn + " (Yes/long = Down)"; }
                else { upSlug = only; longIsUp = true; note = "one market " + only + " (outcome \"" + onlyOut + "\", taking Yes/long = Up)"; }
                mapGuess = up == null && dn == null;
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
        if (st > 0 && Math.abs(st - w) > 90) return false;
        if (en > 0 && st > 0) return true;
        // only one of the times known: the title must also say 15 minutes (an hourly market can start or end at the same moment)
        return (en > 0 || st > 0) && (t.contains("15") || t.contains("fifteen"));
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
                    if (applyQuote(d)) { feedAt = Api.now(); if (!"live".equals(src)) src = "live"; evaluate(app); }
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
        double[] q = books.get(slug); if (q == null) { q = new double[]{Double.NaN, Double.NaN, Double.NaN, 0}; books.put(slug, q); }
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
        q[3] = Api.now();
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
                if (d == null && (r.has("bestBid") || r.has("bestAsk"))) d = r;
                if (d != null) { if (!d.has("marketSlug")) d.put("marketSlug", slug); applyQuote(d); }
            } catch (Exception ignored) { }
        }
    }

    /** Midpoint like Polymarket shows: (bid + ask) / 2, or the last trade when the spread is over 10¢. */
    private static double mid(double[] q) {
        if (q == null) return Double.NaN;
        double b = q[0], a = q[1], lt = q[2];
        if (!Double.isNaN(a) && !Double.isNaN(b) && a - b <= 0.1 + 1e-9) return (a + b) / 2;
        if (!Double.isNaN(lt) && lt > 0) {
            // an old last trade outside today's bid/ask isn't the price: keep it inside the book
            if (!Double.isNaN(b)) lt = Math.max(lt, b);
            if (!Double.isNaN(a)) lt = Math.min(lt, a);
            return lt;
        }
        if (!Double.isNaN(a) && !Double.isNaN(b)) return (a + b) / 2;
        return Double.NaN;
    }

    /** Age in ms of the oldest price this window's decision uses (Long.MAX_VALUE if missing). */
    private static synchronized long quoteAge() {
        long t = Long.MAX_VALUE;
        for (String slug : new String[]{upSlug, dnSlug}) {
            if (slug == null) continue;
            double[] q = books.get(slug);
            if (q == null || q[3] <= 0) return Long.MAX_VALUE;
            t = Math.min(t, (long) q[3]);
        }
        return t == Long.MAX_VALUE ? t : Api.now() - t;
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
        long now = Api.now();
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
                    long ts = pl.optLong("timestamp", Api.now());
                    if (ts > 0 && ts < 100000000000L) ts *= 1000; // seconds → ms
                    long w = ts / WINDOW_MS * WINDOW_MS / 1000;
                    if (ts - w * 1000 <= 3000) synchronized (clStart) { if (!clStart.containsKey(w)) { clStart.put(w, p); if (clStart.size() > 8) clStart.remove(java.util.Collections.min(clStart.keySet())); } }
                    if (Math.abs(Api.now() - ts) > 15000) continue; // a replayed old price, not the current one
                    clPx = p; clAt = Api.now();
                    synchronized (clHist) { clHist.addLast(new double[]{clAt, p}); while (!clHist.isEmpty() && clAt - clHist.peekFirst()[0] > 10 * 60 * 1000) clHist.removeFirst(); }
                }
            } catch (Exception e) {
                if (clWs == s) log(app, "Bitcoin price feed: " + e.getMessage());
            } finally { s.close(); }
        }, "trader-chainlink").start();
    }

    /**
     * From Polymarket's main site, the same 15-minute window: the official price to beat, and its Up odds
     * (used to check that what this app reads as Up on Polymarket US really is Up).
     */
    private static void loadGamma(Context app, long w) {
        try {
            JSONArray ev = new JSONArray(Api.get(Api.GAMMA + "/events?slug=btc-updown-15m-" + w));
            if (ev.length() > 0) {
                JSONObject e = ev.getJSONObject(0);
                Object md = e.opt("eventMetadata");
                if (md instanceof String) md = new JSONObject((String) md);
                double v = md instanceof JSONObject ? ((JSONObject) md).optDouble("priceToBeat", 0) : 0;
                if (v > 0) { ptbV = v; ptbW = w; ptbSrc = "official"; }
                JSONArray ms = e.optJSONArray("markets");
                JSONObject m = ms == null || ms.length() == 0 ? null : ms.getJSONObject(0);
                if (m != null) {
                    JSONArray outs = jarr(m.opt("outcomes")), pxs = jarr(m.opt("outcomePrices"));
                    for (int i = 0; outs != null && pxs != null && i < outs.length() && i < pxs.length(); i++) {
                        if (!"up".equalsIgnoreCase(outs.optString(i))) continue;
                        double up = Double.parseDouble(pxs.optString(i));
                        if (up >= 0 && up <= 1) { intlUp = up; intlAt = Api.now(); intlW = w; }
                    }
                }
            }
        } catch (Exception ignored) { }
        if (ptbW != w) { Double own; synchronized (clStart) { own = clStart.get(w); } if (own != null) { ptbV = own; ptbW = w; ptbSrc = "chainlink"; } }
    }

    private static JSONArray jarr(Object o) {
        if (o instanceof JSONArray) return (JSONArray) o;
        try { return o instanceof String ? new JSONArray((String) o) : null; } catch (Exception e) { return null; }
    }

    /** How far Bitcoin ranged (high minus low) over the last sec seconds, or NaN without enough history. */
    static double moveIn(int sec) {
        long now = Api.now(), from = now - sec * 1000L;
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
        // the live feed thread and the poller both call this: one decision at a time
        synchronized (DECIDE) { decide(app); }
    }

    private static void decide(Context app) {
        JSONObject c = cfg(app);
        if (!c.optBoolean("on", false)) return;
        long now = Api.now(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        if (w != mW) return;
        double left = (start + WINDOW_MS - now) / 1000.0;
        double[] o = odds();
        if (o == null) return;
        boolean fresh = quoteAge() <= STALE_MS;
        if (fresh) { lUp = o[0]; lDn = o[1]; lUpAsk = o[2]; lDnAsk = o[3]; lAt = now; }
        if (fresh && now - statAt > 3000 && !Double.isNaN(o[0])) {
            statAt = now;
            TraderService.show("Auto-trader watching · " + ("live".equals(src) ? "live prices" : "polling"),
                String.format(Locale.US, "Up %.0f%% · Down %.0f%% · %s left · %s", o[0] * 100, o[1] * 100, mmss(left), c.optString("txt", "")));
        }
        if (!fresh) return; // never buy or sell on old prices
        SharedPreferences p = prefs(app);
        if (busy || selling || p.contains("inflight")) return; // an order is being sent
        if (hasExits(c)) { checkExit(app, c, o, w, left); if (selling) return; }
        if (Double.isNaN(o[0]) || Double.isNaN(o[1])) return;
        int hi = c.optInt("min", 3), lo = Math.max(0, Math.min(c.optInt("lo", 0), hi - 1));
        if (left > hi * 60 || left < Math.max(noLast(c), lo * 60)) return;
        if (p.getLong("done", 0) == w) return;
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
        // Safety check on which market is Up: Polymarket's main site runs the same 15-minute market.
        // If its Up odds are far from what we read as Up here, the sides may be mixed up: don't trade.
        if (intlW == w && now - intlAt < 60000) {
            if (Math.abs(o[0] - intlUp) > 0.25) {
                if (sideLogW != w) {
                    sideLogW = w;
                    String m = String.format(Locale.US, "Up reads %.0f%% here but %.0f%% on Polymarket's main market: the Up/Down sides may be mixed up, not trading this window", o[0] * 100, intlUp * 100);
                    log(app, m); notify(app, "Auto-trader skipped a window", m);
                }
                return;
            }
        } else if (mapGuess) {
            if (sideLogW != -w) { sideLogW = -w; log(app, "odds in range, waiting to confirm which side is Up (checking against Polymarket's main market)"); }
            return;
        }
        // thin market: with buyers and sellers more than 10¢ apart the odds figure isn't reliable
        double sideBid = "Up".equals(side) ? o[4] : o[5];
        if (!Double.isNaN(ask) && (Double.isNaN(sideBid) || ask - sideBid > 0.10 + 1e-9)) {
            if (spreadLogW != w) { spreadLogW = w; log(app, String.format(Locale.US, "%s odds in range but the market is thin (bid %s, ask %s), waiting for a tighter market", side, Double.isNaN(sideBid) ? "none" : cents(sideBid), cents(ask))); }
            return;
        }
        double cap = Math.min(0.99, Math.min(c.optDouble("max", 99) / 100 + 0.02, pm / 100 + 0.03));
        if (Double.isNaN(ask) || ask <= 0 || ask > cap) {
            if (capLogW != w) { capLogW = w; log(app, String.format(Locale.US, "%s odds in range but the ask (%s) is above %s (your top %% + 2¢, or the odds + 3¢), still checking", side, Double.isNaN(ask) ? "none" : cents(ask), cents(cap))); }
            return;
        }
        double stake = c.optDouble("stake", 5);
        if (!(stake >= 1)) return;
        // daily loss limit (with room for fees)
        double limit = c.optDouble("loss", 0);
        boolean watch = c.optBoolean("watch", false);
        if (!watch && !(limit > 0)) {
            if (lossLogDay != -1) { lossLogDay = -1; log(app, "no daily loss limit set, not trading real money"); }
            return;
        }
        if (limit > 0) {
            double lost = lossToday(app);
            if (lost + stake * 1.02 + 0.05 > limit + 1e-9) {
                long day = dayKey(now);
                if (lossLogDay != day) { lossLogDay = day; log(app, String.format(Locale.US, "daily loss limit: %s lost or at risk today, limit %s, no more orders today", money(lost), money(limit))); notify(app, "Auto-trader paused for today", "Daily loss limit reached (" + money(limit) + ")."); }
                return;
            }
        }
        if (!watch && !Double.isNaN(balance) && balance < stake) {
            if (balLogW != w) { balLogW = w; log(app, "not enough buying power (" + money(balance) + ") for a " + money(stake) + " order"); }
            refreshBalanceAsync(app);
            return;
        }
        Object[] lg = leg(side);
        if (lg[0] == null) return;
        busy = true;
        attempts++;
        log(app, String.format(Locale.US, "rule met: %s at %.1f%% with %s left (%s prices)%s", side, pm, mmss(left), src,
            Double.isNaN(ahead) ? "" : String.format(Locale.US, ", $%.0f past the price to beat", ahead)));
        final String fs = side, slug = (String) lg[0]; final boolean buyLong = (Boolean) lg[1];
        final double fask = ask, fcap = cap, fpm = pm;
        new Thread(() -> {
            try { place(app, c, fs, slug, buyLong, fask, fcap, fpm, w, start); }
            catch (Exception e) { log(app, "order problem: " + e.getMessage()); }
            finally { busy = false; }
        }, "trader-order").start();
    }

    /** Order body: limit, immediate-or-cancel. Price is always the Yes/long price (Polymarket US rule). */
    static JSONObject orderBody(String slug, boolean buyLong, double limitSidePx, int qty) throws Exception {
        double longPx = buyLong ? Math.floor(limitSidePx * 100 + 1e-6) / 100 : Math.ceil((1 - limitSidePx) * 100 - 1e-6) / 100;
        longPx = Math.max(0.01, Math.min(0.99, longPx));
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

    // ---------- order bookkeeping that survives the app being killed ----------
    private static void markDone(SharedPreferences p, long w) { p.edit().putLong("done", w).commit(); }

    /** Written to disk before an order is sent and removed once its result is recorded. */
    private static void setInflight(SharedPreferences p, JSONObject f) { p.edit().putString("inflight", f.toString()).commit(); }

    private static void clearInflight(SharedPreferences p) { p.edit().remove("inflight").commit(); }

    /** If the app was killed while an order was being sent, don't send another: find out what happened. */
    private static void recoverInflight(Context app) {
        SharedPreferences p = prefs(app);
        String s = p.getString("inflight", null);
        if (s == null) return;
        try {
            JSONObject f = new JSONObject(s);
            if ("sell".equals(f.optString("kind"))) {
                editTrade(app, f.optString("id"), x -> x.put("exitDone", true));
                clearInflight(p);
                log(app, "the app stopped while a sell was being sent; auto-sell is off for that trade, check Polymarket");
                notify(app, "Auto-trader: check your Polymarket position", "The app stopped while a sell for " + f.optString("side") + " was being sent.");
            } else {
                boolean over = Api.now() > (f.optLong("w") + 900) * 1000L - 2000;
                unknownBuy(app, over ? null : Keys.load(app), p, f, "the app stopped while the order was being sent");
            }
        } catch (Exception e) { clearInflight(p); }
    }

    private static void place(Context app, JSONObject c, String side, String slug, boolean buyLong, double ask, double cap, double pm, long w, long start) throws Exception {
        SharedPreferences p = prefs(app);
        double stake = c.optDouble("stake", 5);
        double limit = Math.min(cap, Math.floor((ask + 0.02) * 100 + 1e-6) / 100);
        int qty = (int) Math.floor(stake / limit + 1e-9);
        if (qty < 1) { log(app, "stake " + money(stake) + " is less than one contract at " + cents(limit)); markDone(p, w); return; }
        if (c.optBoolean("watch", false)) { // watch-only: record what it would have bought at the ask, place nothing
            Thread.sleep(1000);
            long leftNow = Math.max(0, Math.round((start + WINDOW_MS - Api.now()) / 1000.0));
            int sq = (int) Math.floor(stake / ask + 1e-9);
            JSONObject t = new JSONObject()
                .put("id", "w" + Api.now()).put("sim", true)
                .put("w", w).put("side", side).put("slug", slug).put("long", buyLong)
                .put("qty", sq).put("px", ask).put("cost", sq * ask).put("fee", 0)
                .put("t", Api.now()).put("left", leftNow).put("odds", pm)
                .put("rule", c.optString("txt", "")).put("res", JSONObject.NULL).put("payout", JSONObject.NULL);
            addTrade(p, t);
            markDone(p, w);
            String msg = String.format(Locale.US, "WATCH-ONLY: would buy %d %s at %s for %s with %s left (no order placed)", sq, side, cents(ask), money(sq * ask), mmss(leftNow));
            log(app, msg);
            notify(app, "Watch-only: would buy " + side + " at " + Math.round(pm) + "%", msg);
            return;
        }
        Keys.Creds k = Keys.load(app);
        if (k == null) {
            log(app, "your saved API key can't be read on this phone, can't trade; save it again");
            markDone(p, w);
            if (keyNoteW != w) { keyNoteW = w; notify(app, "Auto-trader can't trade", "Your saved API key can't be read. Open the app and save the key again."); }
            return;
        }
        // last look before sending: STOP pressed or switched to watch-only since the decision
        JSONObject cur = cfg(app);
        if (!cur.optBoolean("on", false) || cur.optBoolean("watch", false)) { log(app, "order not sent: auto-trade was turned off"); return; }
        JSONObject body = orderBody(slug, buyLong, limit, qty);
        JSONObject f = new JSONObject().put("kind", "buy").put("w", w).put("start", start).put("side", side).put("slug", slug)
            .put("long", buyLong).put("limit", limit).put("stake", stake).put("odds", pm).put("rule", c.optString("txt", "")).put("t", Api.now());
        setInflight(p, f);
        String reply;
        try {
            reply = Api.auth(k, "POST", "/v1/orders", body);
        } catch (Api.HttpError e) {
            if (e.code >= 500 || e.code == 408) { unknownBuy(app, k, p, f, "server error " + e.getMessage()); return; }
            // a 4xx answer means the order was refused: nothing was bought
            clearInflight(p);
            log(app, "order rejected: " + e.getMessage());
            if (e.code == 401 || e.code == 403) { markDone(p, w); notify(app, "Auto-trader: key rejected", "Polymarket refused the API key. Check it in the app."); return; }
            if (attempts >= MAX_ATTEMPTS) { markDone(p, w); log(app, "gave up on this window after " + attempts + " tries"); }
            else retryAt = Api.now() + 2000;
            if (attempts == 1) notify(app, "Auto-trader: order rejected", e.getMessage());
            return;
        } catch (Exception e) {
            // reply lost: the order may or may not exist. Never send another one this window.
            unknownBuy(app, k, p, f, "no reply: " + e.getMessage());
            return;
        }
        try {
            afterBuy(app, k, p, f, reply);
        } catch (Exception e) {
            unknownBuy(app, k, p, f, "its result couldn't be read: " + e.getMessage());
        }
    }

    private static void afterBuy(Context app, Keys.Creds k, SharedPreferences p, JSONObject f, String reply) throws Exception {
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
                double fe = Api.amt(e.opt("commissionNotionalCollected")); if (!Double.isNaN(fe)) fees += fe;
            }
        }
        long w = f.getLong("w");
        double limit = f.getDouble("limit");
        String oid = r.optString("id", "");
        if (filled <= 0 && rejected.isEmpty()) {
            // No fill in the reply. Before ever trying again, ask Polymarket for the order itself:
            // if it is still working, cancel it; if it filled after all, record that.
            if (oid.isEmpty()) throw new Exception("no order id in the reply");
            JSONObject o = orderState(k, oid);
            if (!finished(o)) {
                try { Api.auth(k, "POST", "/v1/order/" + URLEncoder.encode(oid, "UTF-8") + "/cancel", new JSONObject().put("marketSlug", f.getString("slug"))); } catch (Exception ignored) { }
                o = orderState(k, oid);
                if (!finished(o)) throw new Exception("order " + oid + " still open after cancelling (" + o.optString("state") + ")");
            }
            double cum = parseNum(o.opt("cumQuantity"));
            if (cum > 0) {
                filled = cum;
                double avg = Api.amt(o.opt("avgPx"));
                longNotional = cum * (Double.isNaN(avg) ? (f.getBoolean("long") ? limit : 1 - limit) : avg);
                double fe = Api.amt(o.opt("commissionNotionalTotalCollected")); if (!Double.isNaN(fe)) fees = fe;
            }
        }
        if (filled <= 0) {
            clearInflight(p);
            log(app, "order not filled" + (rejected.isEmpty() ? " (no offers at or under " + cents(limit) + ")" : ": " + rejected));
            if (attempts >= MAX_ATTEMPTS) { markDone(p, w); log(app, "gave up on this window after " + attempts + " tries"); }
            else retryAt = Api.now() + 2000;
            return;
        }
        recordBuy(app, p, f, oid.isEmpty() ? "o" + Api.now() : oid, filled, longNotional / filled, fees, "");
    }

    private static JSONObject orderState(Keys.Creds k, String oid) throws Exception {
        JSONObject r = new JSONObject(Api.auth(k, "GET", "/v1/order/" + URLEncoder.encode(oid, "UTF-8"), null));
        JSONObject o = r.optJSONObject("order");
        if (o == null) throw new Exception("order " + oid + " not in the reply");
        return o;
    }

    private static boolean finished(JSONObject o) {
        String s = o.optString("state");
        return s.equals("ORDER_STATE_FILLED") || s.equals("ORDER_STATE_CANCELED") || s.equals("ORDER_STATE_EXPIRED") || s.equals("ORDER_STATE_REJECTED");
    }

    /** Save a filled buy (trade first, then "done", then clear the in-flight marker) and tell the user. */
    private static void recordBuy(Context app, SharedPreferences p, JSONObject f, String id, double filled, double longAvg, double fees, String note) throws Exception {
        String side = f.getString("side");
        boolean buyLong = f.getBoolean("long");
        double limit = f.getDouble("limit");
        long w = f.getLong("w"), start = f.optLong("start", w * 1000);
        double sidePx = buyLong ? longAvg : 1 - longAvg;
        // A fill can't be worse than the limit. If the reported price only fits the limit when read
        // from the other side, the exchange quoted it in side terms: read it that way.
        if (Double.isNaN(sidePx) || sidePx > limit + 0.005) {
            double other = 1 - sidePx;
            if (!Double.isNaN(other) && other > 0 && other <= limit + 0.005) sidePx = other;
            else { log(app, "fill price looked wrong (" + longAvg + "), recording it at your limit " + cents(limit)); sidePx = limit; }
        }
        double cost = filled * sidePx;
        long leftNow = Math.max(0, Math.round((start + WINDOW_MS - Api.now()) / 1000.0));
        JSONObject t = new JSONObject()
            .put("id", id)
            .put("w", w).put("side", side).put("slug", f.getString("slug")).put("long", buyLong)
            .put("qty", filled).put("px", sidePx).put("cost", cost).put("fee", fees)
            .put("t", Api.now()).put("left", leftNow).put("odds", f.optDouble("odds"))
            .put("rule", f.optString("rule", "")).put("res", JSONObject.NULL).put("payout", JSONObject.NULL);
        addTrade(p, t);
        markDone(p, w);
        clearInflight(p);
        String msg = String.format(Locale.US, "Bought %.0f %s at %s for %s%s with %s left · pays $%.2f if %s wins%s",
            filled, side, cents(sidePx), money(cost), fees > 0 ? " + " + money(fees) + " fee" : "", mmss(leftNow), filled, side, note);
        log(app, msg);
        notify(app, "Auto-trader bought " + side + " at " + Math.round(f.optDouble("odds")) + "%", msg);
        refreshBalanceAsync(app);
    }

    /**
     * The order's result is unknown (reply lost, server error, app killed mid-send). Never send another this
     * window; look at the account's position in that market to find out what was bought. If even that
     * can't be read, count the whole stake toward the daily loss limit.
     */
    private static void unknownBuy(Context app, Keys.Creds k, SharedPreferences p, JSONObject f, String why) {
        long w = f.optLong("w");
        String side = f.optString("side"), slug = f.optString("slug");
        markDone(p, w);
        log(app, "order for " + side + " sent but its result is unknown (" + why + "); not sending another this window, checking your position");
        double held = Double.NaN, cost = Double.NaN;
        for (int i = 0; i < 3 && Double.isNaN(held) && k != null; i++) {
            try {
                Thread.sleep(i == 0 ? 2000 : 1500);
                JSONObject pos = position(k, slug);
                held = pos == null ? 0 : Math.abs(parseNum(pos.opt("netPosition")));
                if (pos != null) cost = Math.abs(Api.amt(pos.opt("cost")));
            } catch (InterruptedException e) { break; } catch (Exception ignored) { }
        }
        try {
            if (!Double.isNaN(held) && held >= 1) {
                double limit = f.optDouble("limit", 0.99), longAvg;
                double sidePx = !Double.isNaN(cost) && cost > 0 ? cost / held : limit;
                if (!(sidePx > 0 && sidePx < 1)) sidePx = limit;
                longAvg = f.optBoolean("long", true) ? sidePx : 1 - sidePx;
                recordBuy(app, p, f, "r" + Api.now(), Math.floor(held + 1e-9), longAvg, 0, " (found in your positions)");
                return;
            }
            if (!Double.isNaN(held)) {
                log(app, "your " + side + " position is empty: the order didn't fill");
            } else {
                double stake = f.optDouble("stake", 0);
                addTrade(p, new JSONObject().put("id", "u" + Api.now()).put("unknown", true)
                    .put("w", w).put("side", side).put("slug", slug).put("long", f.optBoolean("long", true))
                    .put("qty", 0).put("px", f.optDouble("limit", 0)).put("cost", stake).put("fee", 0)
                    .put("t", f.optLong("t", Api.now())).put("odds", f.optDouble("odds", 0)).put("rule", f.optString("rule", ""))
                    .put("res", "unknown").put("payout", 0));
                log(app, "couldn't read your position; counting the full " + money(stake) + " stake toward today's loss limit. Check Polymarket");
                notify(app, "Auto-trader: check your Polymarket orders", "An order for " + side + " may or may not have gone through (" + why + "). Auto-sell can't watch it.");
            }
        } catch (Exception e) {
            log(app, "couldn't record the unknown order: " + e.getMessage());
        } finally {
            clearInflight(p);
        }
    }

    /** This account's position in one market, or null if it holds none. */
    private static JSONObject position(Keys.Creds k, String slug) throws Exception {
        JSONObject r = new JSONObject(Api.auth(k, "GET", "/v1/portfolio/positions?market=" + URLEncoder.encode(slug, "UTF-8"), null));
        Object ps = r.opt("positions");
        if (ps instanceof JSONObject) {
            JSONObject m = (JSONObject) ps;
            if (m.optJSONObject(slug) != null) return m.optJSONObject(slug);
            for (java.util.Iterator<String> it = m.keys(); it.hasNext(); ) {
                JSONObject x = m.optJSONObject(it.next());
                JSONObject md = x == null ? null : x.optJSONObject("marketMetadata");
                if (md != null && slug.equals(md.optString("slug"))) return x;
            }
            return null;
        }
        if (ps instanceof JSONArray) {
            JSONArray a = (JSONArray) ps;
            for (int i = 0; i < a.length(); i++) {
                JSONObject x = a.optJSONObject(i);
                JSONObject md = x == null ? null : x.optJSONObject("marketMetadata");
                if (x != null && (slug.equals(x.optString("marketSlug")) || (md != null && slug.equals(md.optString("slug"))))) return x;
            }
            return null;
        }
        if (ps == null || ps == JSONObject.NULL) return null;
        throw new Exception("positions reply not understood");
    }

    private static synchronized void addTrade(SharedPreferences p, JSONObject t) throws Exception {
        JSONArray a = new JSONArray(p.getString("trades", "[]"));
        a.put(t);
        JSONArray b = new JSONArray();
        for (int i = Math.max(0, a.length() - 300); i < a.length(); i++) b.put(a.get(i));
        p.edit().putString("trades", b.toString()).commit();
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
            p.edit().putString("trades", a.toString()).commit();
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

    /** A stop must hold this long before it sells, so one odd price tick doesn't dump the position. */
    private static final long STOP_CONFIRM_MS = 1500;

    private static void checkExit(Context app, JSONObject c, double[] o, long w, double left) {
        if (selling || o.length < 6) return;
        JSONObject t = openPos(app, w);
        if (t == null) { stopSeenAt = 0; return; }
        long now = Api.now();
        String id = t.optString("id"), side = t.optString("side");
        if (!id.equals(exitId)) { exitId = id; exitTries = 0; exitRejects = 0; exitRetryAt = 0; stopSeenAt = 0; }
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
        if (why == null) { stopSeenAt = 0; return; }
        if (stop) {
            if (stopSeenAt == 0) { stopSeenAt = now; return; }
            if (now - stopSeenAt < STOP_CONFIRM_MS) return;
        }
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
        if (exitTries == 1 || now - exitLogAt > 10000) { exitLogAt = now; log(app, why + String.format(Locale.US, ", selling %d with %s left", qty, mmss(left))); }
        final String fwhy = why; final double flimit = limit;
        new Thread(() -> {
            try { if (t.optBoolean("sim", false)) simSell(app, t, qty, bid, fwhy); else sell(app, t, qty, flimit, fwhy); }
            catch (Exception e) { log(app, "sell problem: " + e.getMessage()); exitRetryAt = Api.now() + 1500; }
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

    private static void sellUnknown(Context app, SharedPreferences p, String id, String side, String why) {
        editTrade(app, id, x -> x.put("exitDone", true));
        clearInflight(p);
        log(app, "sell for " + side + " sent but its result is unknown (" + why + "); not retrying, check Polymarket");
        notify(app, "Auto-trader: check your Polymarket position", "A sell for " + side + " was sent but its result is unknown. Auto-sell is off for this trade.");
    }

    private static void sell(Context app, JSONObject t, int qty, double limit, String why) throws Exception {
        Keys.Creds k = Keys.load(app);
        if (k == null) return;
        SharedPreferences p = prefs(app);
        String id = t.optString("id"), side = t.optString("side");
        boolean isLong = t.optBoolean("long", true);
        JSONObject body = sellBody(t.getString("slug"), isLong, limit, qty);
        setInflight(p, new JSONObject().put("kind", "sell").put("id", id).put("side", side).put("t", Api.now()));
        String reply;
        try {
            reply = Api.auth(k, "POST", "/v1/orders", body);
        } catch (Api.HttpError e) {
            if (e.code >= 500 || e.code == 408) { sellUnknown(app, p, id, side, "server error " + e.getMessage()); return; }
            clearInflight(p);
            log(app, "sell rejected: " + e.getMessage());
            if (++exitRejects >= 5) { editTrade(app, id, x -> x.put("exitDone", true)); notify(app, "Auto-sell failed", side + ": " + e.getMessage() + ". Check Polymarket."); }
            else exitRetryAt = Api.now() + 1500;
            return;
        } catch (Exception e) {
            sellUnknown(app, p, id, side, "no reply: " + e.getMessage());
            return;
        }
        try {
            afterSell(app, k, t, reply, limit, why);
        } catch (Exception e) {
            sellUnknown(app, p, id, side, "its result couldn't be read: " + e.getMessage());
        }
    }

    private static void afterSell(Context app, Keys.Creds k, JSONObject t, String reply, double limit, String why) throws Exception {
        SharedPreferences p = prefs(app);
        String id = t.optString("id"), side = t.optString("side");
        boolean isLong = t.optBoolean("long", true);
        JSONObject r = new JSONObject(reply);
        JSONArray ex = r.optJSONArray("executions");
        double got = 0, longNotional = 0, fees = 0;
        boolean rejected = false;
        if (ex != null) for (int i = 0; i < ex.length(); i++) {
            JSONObject e = ex.getJSONObject(i);
            double sh = parseNum(e.opt("lastShares"));
            if (e.optString("type").contains("REJECTED")) rejected = true;
            if (sh > 0 && (e.optString("type").contains("FILL") || e.optString("type").isEmpty())) {
                got += sh; longNotional += sh * Api.amt(e.opt("lastPx"));
                double f = Api.amt(e.opt("commissionNotionalCollected")); if (!Double.isNaN(f)) fees += f;
            }
        }
        String oid = r.optString("id", "");
        if (got <= 0 && !rejected) {
            // make sure the sell isn't still working (or filled after all) before sending another
            if (oid.isEmpty()) throw new Exception("no order id in the reply");
            JSONObject o = orderState(k, oid);
            if (!finished(o)) {
                try { Api.auth(k, "POST", "/v1/order/" + URLEncoder.encode(oid, "UTF-8") + "/cancel", new JSONObject().put("marketSlug", t.getString("slug"))); } catch (Exception ignored) { }
                o = orderState(k, oid);
                if (!finished(o)) throw new Exception("sell " + oid + " still open after cancelling");
            }
            double cum = parseNum(o.opt("cumQuantity"));
            if (cum > 0) {
                got = cum;
                double avg = Api.amt(o.opt("avgPx"));
                longNotional = cum * (Double.isNaN(avg) ? (isLong ? limit : 1 - limit) : avg);
                double fe = Api.amt(o.opt("commissionNotionalTotalCollected")); if (!Double.isNaN(fe)) fees = fe;
            }
        }
        clearInflight(p);
        if (got <= 0) {
            // nothing sold: keep trying while the stop still holds (selling is what limits the loss)
            if (exitTries == 1 || Api.now() - exitLogAt > 10000) { exitLogAt = Api.now(); log(app, "sell not filled (no bids at or above " + cents(limit) + "), trying again"); }
            exitRetryAt = Api.now() + 1500;
            if (exitTries == 5) notify(app, "Auto-sell is struggling to fill", side + ": no buyers near the price yet. Still trying.");
            return;
        }
        double longAvg = longNotional / got, px = isLong ? longAvg : 1 - longAvg;
        if (Double.isNaN(px) || px < limit - 0.005 || px > 1) { double other = 1 - px; px = !Double.isNaN(other) && other >= limit - 0.005 && other <= 1 ? other : limit; }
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
        long day = dayKey(Api.now());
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

    private static final Object SETTLE = new Object();

    /** Settle finished trades now (also called when the app is opened, armed or not). */
    static void settleNow(Context app) { synchronized (SETTLE) { settleTrades(app); } }

    /** Who won a window on Polymarket's main site ("Up"/"Down"), or null if it isn't final there or can't be read. */
    private static String intlWinner(long w, Map<Long, String> cache) {
        if (cache.containsKey(w)) return cache.get(w);
        String win = null;
        try {
            JSONArray ev = new JSONArray(Api.get(Api.GAMMA + "/events?slug=btc-updown-15m-" + w));
            JSONArray ms = ev.length() > 0 ? ev.getJSONObject(0).optJSONArray("markets") : null;
            JSONObject m = ms == null || ms.length() == 0 ? null : ms.getJSONObject(0);
            if (m != null && m.optBoolean("closed", false)) {
                JSONArray outs = jarr(m.opt("outcomes")), pxs = jarr(m.opt("outcomePrices"));
                for (int i = 0; outs != null && pxs != null && i < outs.length() && i < pxs.length(); i++)
                    if (Double.parseDouble(pxs.optString(i)) >= 0.99) win = "up".equalsIgnoreCase(outs.optString(i)) ? "Up" : "down".equalsIgnoreCase(outs.optString(i)) ? "Down" : null;
            }
        } catch (Exception ignored) { }
        cache.put(w, win);
        return win;
    }

    private static void settleTrades(Context app) {
        SharedPreferences p = prefs(app);
        try {
            JSONArray a = new JSONArray(p.getString("trades", "[]"));
            boolean changed = false;
            long now = Api.now() / 1000;
            Map<Long, String> intl = new HashMap<>();
            for (int i = 0; i < a.length(); i++) {
                JSONObject t = a.getJSONObject(i);
                if (!t.isNull("res") || now < t.optLong("w") + 900 + 20 || now > t.optLong("w") + 48 * 3600) continue;
                try {
                    JSONObject s = new JSONObject(Api.pub("/v1/markets/" + URLEncoder.encode(t.getString("slug"), "UTF-8") + "/settlement"));
                    if (!s.has("settlement") || s.isNull("settlement")) continue;
                    double v = s.getDouble("settlement"); if (v > 1) v /= 100;
                    if (v > 0.01 && v < 0.99) continue; // not a final result: keep counting it as at risk
                    double sideVal = t.optBoolean("long", true) ? v : 1 - v;
                    // A 0 can also mean "not settled yet". Only trust it when Polymarket's main site agrees on
                    // who won this window, or once it has had 30 minutes (2 hours if the two disagree).
                    String side = t.optString("side"), iw = intlWinner(t.optLong("w"), intl);
                    long since = now - (t.optLong("w") + 900);
                    if (iw == null && since < 1800) continue;
                    if (iw != null && iw.equals(side) != (sideVal >= 0.5) && since < 7200) continue;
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
                p.edit().putString("trades", cur.toString()).commit();
            }
        } catch (Exception ignored) { }
    }

    // ---------- account ----------
    static void refreshBalance(Context app) {
        balAt = Api.now();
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
            balAt = Api.now();
            prefs(app).edit().putFloat("bal", (float) balance).putLong("balAt", balAt).remove("authErr").apply();
            out.append("✓ API key works. Buying power ").append(Double.isNaN(balance) ? "unknown" : money(balance)).append(".\n");
        } catch (Exception e) {
            out.append("✗ API key check failed: ").append(e.getMessage()).append("\n");
            log(app, "test: key check failed: " + e.getMessage());
            return out.toString();
        }
        long now = Api.now(), w = now / WINDOW_MS * WINDOW_MS / 1000;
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
        String res = "Auto-trader off (auto-sell is off too).";
        Keys.Creds k = Keys.load(app);
        if (k != null) {
            try {
                JSONArray slugs = mySlugs(app);
                if (slugs.length() > 0) {
                    JSONObject r = new JSONObject(Api.auth(k, "POST", "/v1/orders/open/cancel", new JSONObject().put("slugs", slugs)));
                    JSONArray ids = r.optJSONArray("canceledOrderIds");
                    res += " Cancelled " + (ids == null ? 0 : ids.length()) + " open order(s) in its markets.";
                }
            } catch (Exception e) { res += " Couldn't cancel open orders: " + e.getMessage(); }
        }
        log(app, "STOP: " + res);
        return res;
    }

    /** Markets this app traded or is watching in the last hour (STOP cancels orders only in these). */
    private static JSONArray mySlugs(Context app) {
        java.util.LinkedHashSet<String> s = new java.util.LinkedHashSet<>();
        synchronized (Engine.class) { if (upSlug != null) s.add(upSlug); if (dnSlug != null) s.add(dnSlug); }
        try {
            JSONArray a = new JSONArray(prefs(app).getString("trades", "[]"));
            long since = Api.now() / 1000 - 3600;
            for (int i = 0; i < a.length(); i++) { JSONObject t = a.getJSONObject(i); if (t.optLong("w") >= since && !t.optString("slug").isEmpty()) s.add(t.optString("slug")); }
        } catch (Exception ignored) { }
        JSONArray r = new JSONArray();
        for (String x : s) r.put(x);
        return r;
    }

    // ---------- screen ----------
    static JSONObject live(Context app) throws Exception {
        long now = Api.now(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        SharedPreferences p = prefs(app);
        JSONObject j = new JSONObject();
        j.put("w", w).put("left", (start + WINDOW_MS - now) / 1000.0);
        if (now - lAt < 15000) j.put("up", lUp).put("dn", lDn).put("upAsk", lUpAsk).put("dnAsk", lDnAsk).put("at", lAt).put("src", src);
        if (now - clAt < 15000) j.put("btc", clPx);
        if (ptbW == w && ptbV > 0) j.put("ptb", ptbV).put("ptbSrc", ptbSrc);
        j.put("running", TraderService.running());
        j.put("done", p.getLong("done", 0) == w || p.contains("inflight"));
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
        try { nm.notify((int) (Api.now() % 100000) + 5000, n); } catch (SecurityException ignored) { }
    }
}

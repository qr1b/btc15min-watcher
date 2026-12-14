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
    private static volatile double ptbV = 0, cbPx = 0;
    private static volatile long ptbTry = 0, cbAt = 0, waitLogW = 0;
    // what the checker saw in your time range this window, for the end-of-window summary
    private static volatile long sumW = 0, sumLoggedW = 0, oddLogAt = 0;
    private static volatile double sumLo = 999, sumHi = -1;
    private static volatile boolean sumInRange = false;

    private AutoBuy() { }

    static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static JSONObject cfg(Context c) {
        try { return new JSONObject(prefs(c).getString("cfg", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    static boolean armed(Context c) { JSONObject k = cfg(c); return k.optBoolean("on", false) || exitPositions(c, k, curW()).size() > 0; }

    private static long curW() { long now = System.currentTimeMillis(); return now / WINDOW_MS * WINDOW_MS / 1000; }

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
        closeFeed();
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
        long now = System.currentTimeMillis(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        double left = (start + WINDOW_MS - now) / 1000.0;
        int nSell = exitPositions(app, c, w).size();
        boolean on = c.optBoolean("on", false);
        if (!on && nSell == 0) { closeFeed(); WatchService.stop(app); return 5000; } // nothing left to do
        if (!on || (nSell > 0 && !inBuyRange(app, c, w, left))) {
            // only auto-sell to do right now: watch the book for the whole window
            if (nSell > 0) {
                if (now - noteAt > 20000) { noteAt = now; WatchService.show("Paper auto-sell watching", nSell + (nSell == 1 ? " position" : " positions") + " · " + mmss(left) + " left"); }
                return watchBook(app, w, start, now);
            }
        }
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
            closeFeed();
            if (now - noteAt > 20000) { noteAt = now; WatchService.show("Paper auto-buy armed", (done ? "Done this window" : "Window passed") + " · next window in " + mmss(left)); }
            return Math.min(20000, (long) (left * 1000) + 1500);
        }
        if (left > from + 20) {
            closeFeed();
            if (now - noteAt > 20000) { noteAt = now; WatchService.show("Paper auto-buy armed", rule + " · starts in " + mmss(left - from)); }
            return Math.min(20000, (long) ((left - from - 20) * 1000) + 200);
        }
        // from 20 s before the time window: market tokens and the live feed
        if (tokW != w || upTok == null) { loadTokens(w); sumW = w; sumLo = 999; sumHi = -1; sumInRange = false; log(app, "window " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(start)) + ": market found"); }
        if (ws == null || (!ws.open && now - openedAt > 8000)) { openedAt = now; openFeed(app); }
        if (c.optDouble("gap", 0) > 0) {
            if (ptbV <= 0 && now - ptbTry > 10000) { ptbTry = now; try { loadPtb(w); } catch (Exception e) { } }
            try { cbPx = new JSONObject(get("https://api.exchange.coinbase.com/products/BTC-USD/ticker")).getDouble("price"); cbAt = System.currentTimeMillis(); }
            catch (Exception e) { }
        }
        if (now - feedAt > 4000) { // feed quiet: poll the book instead
            pollBooks();
            if (!"polled".equals(src)) { src = "polled"; log(app, "live feed quiet, polling the order book"); }
            evaluate(app);
            return 1000;
        }
        return 1000;
    }

    /** True from 20 s before the auto-buy time range until it ends (or the rule has bought this window). */
    private static boolean inBuyRange(Context app, JSONObject c, long w, double left) {
        int hi = c.optInt("min", 3), lo = Math.max(0, Math.min(c.optInt("lo", 0), hi - 1));
        return prefs(app).getLong("done", 0) != w && left >= Math.max(3, lo * 60.0) && left <= hi * 60.0 + 20;
    }

    /** Keep the window's book live (feed, or polling when the feed is quiet) so auto-sell can act. */
    private static long watchBook(Context app, long w, long start, long now) throws Exception {
        if (tokW != w || upTok == null) { loadTokens(w); log(app, "window " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(start)) + ": watching for auto-sell"); }
        if (ws == null || (!ws.open && now - openedAt > 8000)) { openedAt = now; openFeed(app); }
        if (now - feedAt > 4000) {
            pollBooks();
            if (!"polled".equals(src)) { src = "polled"; log(app, "live feed quiet, polling the order book"); }
            evaluate(app);
        }
        return 1000;
    }

    // ---------- auto-sell: profit target, stop and max loss on this window's open positions ----------
    private static final java.util.Set<String> sellingIds = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** Open positions in window w that have an exit set: the page's (cfg "pos") plus fills made here. */
    static List<JSONObject> exitPositions(Context c, JSONObject k, long w) {
        List<JSONObject> out = new ArrayList<>();
        if (!k.optBoolean("asOn", false)) return out;
        java.util.Set<String> seen = new java.util.HashSet<>(), sold = soldIds(c);
        JSONArray[] lists = {k.optJSONArray("pos"), null};
        try { lists[1] = new JSONArray(prefs(c).getString("own", "[]")); } catch (Exception e) { }
        for (JSONArray a : lists) if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONObject p = a.optJSONObject(i);
            if (p == null || p.optLong("w") != w || !seen.add(p.optString("id")) || sold.contains(p.optString("id"))) continue;
            double tp = p.optDouble("tp", 0) > 0 ? p.optDouble("tp") : k.optDouble("tp", 0);
            double sl = p.optDouble("sl", 0) > 0 ? p.optDouble("sl") : k.optDouble("sl", 0);
            double cap = p.optDouble("slUsd", 0) > 0 ? p.optDouble("slUsd") : k.optDouble("slUsd", 0);
            if (!(tp > 0 || sl > 0 || cap > 0) || !(p.optDouble("sh", 0) > 0)) continue;
            try { JSONObject q = new JSONObject(p.toString()); q.put("tp", tp); q.put("sl", sl); q.put("slUsd", cap); out.add(q); } catch (Exception e) { }
        }
        return out;
    }

    private static java.util.Set<String> soldIds(Context c) {
        java.util.Set<String> s = new java.util.HashSet<>();
        try { JSONArray a = new JSONArray(prefs(c).getString("soldIds", "[]")); for (int i = 0; i < a.length(); i++) s.add(a.getJSONObject(i).optString("id")); }
        catch (Exception e) { }
        return s;
    }

    /** What selling sh shares into the current bids would bring, after the fee; -1 when there are no bids. */
    private static synchronized double walkSell(String tok, double sh, double fee) {
        TreeMap<Double, Double> b = bids.get(tok);
        if (b == null || b.isEmpty()) return -1;
        double left = sh, v = 0;
        for (Map.Entry<Double, Double> e : b.descendingMap().entrySet()) {
            double px = e.getKey(), q = Math.min(left, e.getValue());
            v += q * (px - fee * px * (1 - px)); left -= q;
            if (left <= 1e-9) break;
        }
        return v; // shares beyond the visible bids are valued at nothing, as on the page
    }

    private static synchronized double bestBid(String tok) {
        TreeMap<Double, Double> b = bids.get(tok);
        return b == null || b.isEmpty() ? -1 : b.lastKey();
    }

    private static void checkExits(Context app, JSONObject c) {
        long now = System.currentTimeMillis(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        if (w != tokW || upTok == null || start + WINDOW_MS - now < 2000) return;
        double fee = c.optDouble("fee", 0.07);
        for (JSONObject p : exitPositions(app, c, w)) {
            String id = p.optString("id");
            if (sellingIds.contains(id)) continue;
            String tok = "Up".equals(p.optString("side")) ? upTok : dnTok;
            double bid = bestBid(tok), sh = p.optDouble("sh"), stake = p.optDouble("stake", 0);
            if (!(bid > 0)) continue;
            double tp = p.optDouble("tp", 0), sl = p.optDouble("sl", 0), cap = p.optDouble("slUsd", 0);
            String why = null;
            if (tp > 0 && bid >= tp) why = "Profit target hit";
            else if (sl > 0 && bid <= sl) why = "Stop hit";
            else if (cap > 0) { double v = walkSell(tok, sh, fee); if (v >= 0 && stake - v >= cap - 1e-9) why = String.format(Locale.US, "Max loss hit (down $%.2f)", stake - v); }
            if (why == null) continue;
            sellingIds.add(id);
            final String fwhy = why;
            new Thread(() -> {
                try { sellNow(app, p, tok, fee, fwhy, w); }
                catch (Exception e) { log(app, "auto-sell failed: " + e.getMessage()); }
                finally { sellingIds.remove(id); }
            }, "autobuy-sell").start();
        }
    }

    private static void sellNow(Context app, JSONObject p, String tok, double fee, String why, long w) throws Exception {
        Thread.sleep(1000 + (long) (Math.random() * 1000)); // a real order takes a moment to land
        if (curW() != w) { log(app, "auto-sell missed: the window closed first"); return; }
        boolean still = false; // not sold or closed on the page meanwhile
        for (JSONObject x : exitPositions(app, cfg(app), w)) if (x.optString("id").equals(p.optString("id"))) still = true;
        if (!still) return;
        if (System.currentTimeMillis() - feedAt > 3000) pollBooks();
        double v = walkSell(tok, p.optDouble("sh"), fee);
        if (v < 0) { log(app, "auto-sell missed: no bids, will try again"); return; }
        double stake = p.optDouble("stake", 0);
        JSONObject sale = new JSONObject();
        sale.put("id", p.optString("id")); sale.put("w", w); sale.put("out", v);
        sale.put("closeAt", System.currentTimeMillis() / 1000.0); sale.put("why", why);
        SharedPreferences sp = prefs(app);
        synchronized (AutoBuy.class) {
            JSONArray sales = new JSONArray(sp.getString("sales", "[]")); sales.put(sale);
            JSONArray ids = new JSONArray(), old = new JSONArray(sp.getString("soldIds", "[]"));
            for (int i = 0; i < old.length(); i++) if (old.getJSONObject(i).optLong("w") >= w - 3600) ids.put(old.get(i));
            ids.put(new JSONObject().put("id", p.optString("id")).put("w", w));
            sp.edit().putString("sales", sales.toString()).putString("soldIds", ids.toString()).apply();
        }
        double pnl = v - stake;
        String body = String.format(Locale.US, "Paper sold %s for $%.2f (%s$%.2f)", p.optString("side"), v, pnl >= 0 ? "+" : "−", Math.abs(pnl));
        log(app, why + ": " + body);
        notify(app, why, body);
    }

    /** Sales made here since the last call (JSON array text), cleared on read. */
    static synchronized String takeSales(Context c) {
        SharedPreferences p = prefs(c);
        String s = p.getString("sales", "[]");
        p.edit().putString("sales", "[]").apply();
        return s;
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
        if (upTok == null) return;
        JSONObject c = cfg(app);
        checkExits(app, c);
        if (buying || !c.optBoolean("on", false)) return;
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
            // Polymarket's official price to beat only, never an estimate. Bitcoin is Coinbase plus the measured
            // gap to Chainlink (Polymarket's public Chainlink feed now needs a login), usually within a few dollars.
            double beat = ptbV > 0 ? ptbV : c.optLong("ptbW", 0) == w && c.optInt("ptbOff", 0) == 1 ? c.optDouble("ptb", 0) : 0;
            if (!(beat > 0) || now - cbAt > 5000 || !(cbPx > 0)) {
                if (waitLogW != -w) { waitLogW = -w; log(app, !(beat > 0) ? "odds in range, waiting for Polymarket's official price to beat" : "odds in range, waiting for the Bitcoin price from Coinbase"); }
                return;
            }
            double px = cbPx + c.optDouble("basis", 0);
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
            JSONArray own = new JSONArray(), old = new JSONArray(p.getString("own", "[]"));
            for (int i = 0; i < old.length(); i++) if (old.getJSONObject(i).optLong("w") >= w) own.put(old.get(i));
            own.put(new JSONObject().put("id", t.get("id")).put("w", w).put("side", side).put("sh", sh).put("stake", spent)
                .put("tp", t.opt("tp")).put("sl", t.opt("sl")).put("slUsd", t.opt("slUsd")));
            p.edit().putString("pending", pend.toString()).putString("own", own.toString()).apply();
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
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
            StringBuilder sb = new StringBuilder();
            String s;
            while ((s = r.readLine()) != null) sb.append(s);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }
}

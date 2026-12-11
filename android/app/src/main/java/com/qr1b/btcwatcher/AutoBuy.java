package com.qr1b.btcwatcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Paper auto-buy that runs in the app process itself, so it keeps working with the screen off,
 * when Android pauses the web page. The page sends the rule (config) and later collects any
 * trades made here (pending). Fills walk Polymarket's real order book, with the taker fee.
 */
public final class AutoBuy {
    static final String PREFS = "autobuy";
    private static final long WINDOW_MS = 15 * 60 * 1000L;

    private static Thread thread;
    private static volatile boolean running;
    private static PowerManager.WakeLock lock;
    private static long tokW = 0;
    private static String upTok = null, dnTok = null;

    private AutoBuy() { }

    static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Start or stop the loop to match the saved rule. */
    static synchronized void sync(Context ctx) {
        final Context app = ctx.getApplicationContext();
        boolean on = false;
        try { on = new JSONObject(prefs(app).getString("cfg", "{}")).optBoolean("on", false); } catch (Exception ignored) { }
        if (on && thread == null) {
            running = true;
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "btcwatcher:autobuy");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
            thread = new Thread(() -> loop(app), "autobuy");
            thread.start();
        } else if (!on && thread != null) {
            running = false;
            thread.interrupt();
            thread = null;
            if (lock != null && lock.isHeld()) lock.release();
            lock = null;
        }
    }

    static boolean isRunning() { return thread != null; }

    private static void loop(Context app) {
        while (running) {
            long wait = 2000;
            try {
                wait = step(app);
                prefs(app).edit().remove("err").apply();
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                prefs(app).edit().putString("err", String.valueOf(e.getMessage())).putLong("errAt", System.currentTimeMillis()).apply();
                wait = 4000;
            }
            try { Thread.sleep(Math.max(500, wait)); } catch (InterruptedException e) { return; }
        }
    }

    /** One check; returns how long to wait before the next. */
    private static long step(Context app) throws Exception {
        SharedPreferences p = prefs(app);
        JSONObject cfg = new JSONObject(p.getString("cfg", "{}"));
        if (!cfg.optBoolean("on", false)) return 5000;
        long now = System.currentTimeMillis(), start = now / WINDOW_MS * WINDOW_MS, w = start / 1000;
        double left = (start + WINDOW_MS - now) / 1000.0;
        int min = cfg.optInt("min", 3);
        if (p.getLong("done", 0) == w) return Math.min(30000, (long) (left * 1000) + 1500);
        if (left > min * 60) return Math.min(30000, (long) ((left - min * 60) * 1000) + 300);
        int lo = Math.max(0, Math.min(cfg.optInt("lo", 0), min - 1));
        if (left < Math.max(3, lo * 60)) return Math.min(30000, (long) (left * 1000) + 1500);

        if (tokW != w || upTok == null) loadTokens(w);
        Quote up = quote(upTok), dn = quote(dnTok);
        p.edit().putLong("lastAt", now).putFloat("lastUp", (float) up.mid).putFloat("lastDn", (float) dn.mid).apply();
        if (!(up.mid > 0) || !(dn.mid > 0)) return 2000;

        String rule = cfg.optString("side", "lead");
        String side = "lead".equals(rule) ? (up.mid >= dn.mid ? "Up" : "Down") : rule;
        double pm = ("Up".equals(side) ? up.mid : dn.mid) * 100;
        if (pm < cfg.optDouble("pct", 85) || pm > cfg.optDouble("max", 99)) return 2000;

        // condition met: once per window, then fill 1-2 s later against the book at that moment
        p.edit().putLong("done", w).apply();
        double stake = cfg.optDouble("stake", 10), bal = cfg.optDouble("balance", 0) - pendingStake(p);
        if (stake > bal + 1e-9) { notify(app, "Auto-buy skipped", "Not enough paper balance."); return 5000; }
        Thread.sleep(1000 + (long) (Math.random() * 1000));
        Quote q = quote("Up".equals(side) ? upTok : dnTok);
        double fee = cfg.optDouble("fee", 0.07);
        double rem = stake, sh = 0, pxs = 0; int levels = 0;
        for (double[] l : q.asks) {
            double c = l[0] + fee * l[0] * (1 - l[0]), use = Math.min(rem, l[1] * c);
            if (use <= 0) continue;
            double qn = use / c; sh += qn; pxs += qn * l[0]; rem -= use; levels++;
            if (rem <= 1e-6) break;
        }
        if (sh <= 0) { notify(app, "Auto-buy missed", "No asks to buy " + side + " from."); return 5000; }
        double spent = stake - Math.max(0, rem), px = pxs / sh;
        long leftNow = Math.max(0, Math.round((start + WINDOW_MS - System.currentTimeMillis()) / 1000.0));
        JSONObject t = new JSONObject();
        t.put("id", "n" + Long.toString(System.currentTimeMillis(), 36));
        t.put("w", w); t.put("side", side); t.put("ask", px); t.put("top", q.asks.isEmpty() ? px : q.asks.get(0)[0]);
        t.put("c", spent / sh); t.put("stake", spent); t.put("sh", sh); t.put("t", System.currentTimeMillis() / 1000.0);
        t.put("left", leftNow); t.put("ai", JSONObject.NULL); t.put("res", JSONObject.NULL); t.put("closed", false); t.put("out", 0);
        t.put("auto", false); t.put("rule", cfg.optString("txt", "auto-buy rule")); t.put("lim", JSONObject.NULL); t.put("lv", levels);
        t.put("tp", cfg.optDouble("tp", 0) > 0 ? cfg.optDouble("tp") : JSONObject.NULL);
        t.put("sl", cfg.optDouble("sl", 0) > 0 ? cfg.optDouble("sl") : JSONObject.NULL);
        t.put("native", true);
        synchronized (AutoBuy.class) {
            JSONArray pend = new JSONArray(p.getString("pending", "[]"));
            pend.put(t);
            p.edit().putString("pending", pend.toString()).apply();
        }
        notify(app, "Auto-buy: " + side + " at " + Math.round(pm) + "%",
            String.format(Locale.US, "Paper bought $%.2f at %.1f¢ with %d:%02d left · pays $%.2f if %s wins", spent, px * 100, leftNow / 60, leftNow % 60, sh, side));
        return 5000;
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
        upTok = u; dnTok = d; tokW = w;
    }

    static final class Quote { double mid = -1; List<double[]> asks = new ArrayList<>(); }

    /** Same midpoint rule as the app: (best bid + best ask) / 2, or the last trade when the spread is over 10¢. */
    private static Quote quote(String token) throws Exception {
        JSONObject b = new JSONObject(get("https://clob.polymarket.com/book?token_id=" + token));
        Quote q = new Quote();
        double ask = 2, bid = -1;
        JSONArray as = b.optJSONArray("asks"), bs = b.optJSONArray("bids");
        if (as != null) for (int i = 0; i < as.length(); i++) {
            JSONObject l = as.getJSONObject(i); double px = l.optDouble("price", 0), sz = l.optDouble("size", 0);
            if (px > 0 && sz > 0) { q.asks.add(new double[]{px, sz}); ask = Math.min(ask, px); }
        }
        if (bs != null) for (int i = 0; i < bs.length(); i++) {
            JSONObject l = bs.getJSONObject(i); double px = l.optDouble("price", 0), sz = l.optDouble("size", 0);
            if (px > 0 && sz > 0) bid = Math.max(bid, px);
        }
        q.asks.sort((x, y) -> Double.compare(x[0], y[0]));
        double lt = b.optDouble("last_trade_price", -1);
        if (ask <= 1 && bid > 0 && ask - bid <= 0.1 + 1e-9) q.mid = (ask + bid) / 2;
        else if (lt > 0) q.mid = lt;
        else if (ask <= 1 && bid > 0) q.mid = (ask + bid) / 2;
        return q;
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

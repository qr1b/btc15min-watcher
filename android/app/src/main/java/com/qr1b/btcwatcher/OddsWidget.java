package com.qr1b.btcwatcher;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;

/** Home-screen widget: live Up/Down odds for the current Bitcoin 15-minute window. */
public class OddsWidget extends AppWidgetProvider {
    static final String PREFS = "btc_widget";
    static final String ACTION_REFRESH = "com.qr1b.btcwatcher.WIDGET_REFRESH";
    private static final long WINDOW_MS = 15 * 60 * 1000L;

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        renderAll(context);
        refreshInBackground(context);
    }

    @Override
    public void onEnabled(Context context) {
        scheduleNextWindow(context);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (ACTION_REFRESH.equals(intent.getAction())) refreshInBackground(context);
    }

    /** Draw every placed widget from the latest saved numbers. */
    static void renderAll(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        int[] ids = manager.getAppWidgetIds(new ComponentName(context, OddsWidget.class));
        if (ids == null || ids.length == 0) return;
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long windowEnd = (now / WINDOW_MS + 1) * WINDOW_MS;
        long savedEnd = p.getLong("ends", 0);
        float up = p.getFloat("up", -1f);
        boolean fresh = savedEnd == windowEnd && up >= 0f;

        RemoteViews v = new RemoteViews(context.getPackageName(), R.layout.widget_odds);
        // countdown ticks by itself on the home screen
        long base = SystemClock.elapsedRealtime() + (windowEnd - now);
        v.setChronometer(R.id.w_count, base, null, true);
        v.setChronometerCountDown(R.id.w_count, true);

        if (fresh) {
            v.setTextViewText(R.id.w_up, String.format(Locale.US, "%.0f%%", up * 100f));
            v.setTextViewText(R.id.w_down, String.format(Locale.US, "%.0f%%", (1f - up) * 100f));
            v.setProgressBar(R.id.w_split, 1000, Math.round(up * 1000f), false);
            v.setTextViewText(R.id.w_line, p.getString("line", ""));
        } else {
            v.setTextViewText(R.id.w_up, "--");
            v.setTextViewText(R.id.w_down, "--");
            v.setProgressBar(R.id.w_split, 1000, 500, false);
            v.setTextViewText(R.id.w_line, "New window · tap ↻ to load");
        }
        long at = p.getLong("at", 0);
        v.setTextViewText(R.id.w_time, at > 0 ? DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(at)) : "");

        Intent open = new Intent(context, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        v.setOnClickPendingIntent(R.id.w_refresh, refreshIntent(context));
        manager.updateAppWidget(ids, v);
    }

    static PendingIntent refreshIntent(Context context) {
        Intent i = new Intent(context, OddsWidget.class).setAction(ACTION_REFRESH);
        return PendingIntent.getBroadcast(context, 1, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** Wake shortly after the next window opens to load its odds. */
    static void scheduleNextWindow(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long next = (System.currentTimeMillis() / WINDOW_MS + 1) * WINDOW_MS + 5000;
        am.set(AlarmManager.RTC, next, refreshIntent(context));
    }

    /** Load odds straight from Polymarket when the app isn't running to push them. */
    static void refreshInBackground(Context context) {
        final Context app = context.getApplicationContext();
        scheduleNextWindow(app);
        new Thread(() -> {
            try {
                SharedPreferences p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                long now = System.currentTimeMillis();
                long start = now / WINDOW_MS * WINDOW_MS;
                // the app's own numbers are better while it is running
                if ("app".equals(p.getString("src", "")) && now - p.getLong("at", 0) < 20000 && p.getLong("ends", 0) == start + WINDOW_MS) {
                    renderAll(app);
                    return;
                }
                JSONArray events = new JSONArray(get("https://gamma-api.polymarket.com/events?slug=btc-updown-15m-" + (start / 1000)));
                if (events.length() == 0) { renderAll(app); return; }
                JSONObject ev = events.getJSONObject(0);
                JSONObject market = ev.getJSONArray("markets").getJSONObject(0);
                JSONArray outcomes = new JSONArray(market.getString("outcomes"));
                JSONArray prices = new JSONArray(market.getString("outcomePrices"));
                JSONArray tokens = new JSONArray(market.optString("clobTokenIds", "[]"));
                int upIdx = 0;
                for (int i = 0; i < outcomes.length(); i++) if (outcomes.getString(i).toLowerCase(Locale.US).contains("up")) upIdx = i;
                double up = prices.optDouble(upIdx, -1);
                try {
                    String tok = tokens.optString(upIdx, "");
                    if (!tok.isEmpty()) {
                        double mid = new JSONObject(get("https://clob.polymarket.com/midpoint?token_id=" + tok)).optDouble("mid", -1);
                        if (mid > 0 && mid < 1) up = mid;
                    }
                } catch (Exception ignored) { }

                double ptb = -1;
                Object md = ev.opt("eventMetadata");
                if (md instanceof String) { try { md = new JSONObject((String) md); } catch (Exception e) { md = null; } }
                if (md instanceof JSONObject) ptb = ((JSONObject) md).optDouble("priceToBeat", -1);
                String line = "";
                try {
                    double btc = new JSONObject(get("https://api.exchange.coinbase.com/products/BTC-USD/ticker")).optDouble("price", -1);
                    if (btc > 0) {
                        line = String.format(Locale.US, "BTC $%,.0f", btc);
                        if (ptb > 0) {
                            double d = btc - ptb;
                            line += String.format(Locale.US, " · %s by ≈$%,.0f", d >= 0 ? "Up" : "Down", Math.abs(d));
                        }
                    }
                } catch (Exception ignored) { }

                if (up >= 0 && up <= 1) {
                    p.edit().putFloat("up", (float) up).putLong("ends", start + WINDOW_MS).putString("line", line)
                        .putLong("at", System.currentTimeMillis()).putString("src", "widget").apply();
                }
            } catch (Exception ignored) {
            } finally {
                renderAll(app);
            }
        }).start();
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

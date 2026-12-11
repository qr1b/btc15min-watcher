package com.qr1b.btctrader;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

/** One screen: a local page (assets/index.html) talking to the engine through the "N" bridge. */
public class MainActivity extends Activity {
    private WebView web;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#07090f"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("https".equals(u.getScheme())) { try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { } }
                return true; // the page itself never navigates away
            }
        });
        web.addJavascriptInterface(new Bridge(getApplicationContext()), "N");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        Engine.sync(this);
        new Thread(() -> Engine.settleNow(getApplicationContext()), "trader-settle").start();
    }

    @Override
    public void onBackPressed() { moveTaskToBack(true); }

    private void reply(String fn, String result) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript("window.onNative && onNative(" + JSONObject.quote(fn) + "," + JSONObject.quote(result) + ")", null); });
    }

    final class Bridge {
        private final Context app;
        Bridge(Context app) { this.app = app; }

        @JavascriptInterface
        public String state() {
            try {
                SharedPreferences p = Engine.prefs(app);
                JSONObject j = new JSONObject();
                j.put("keys", Keys.has(app)).put("keyId", Keys.maskedId(app));
                j.put("cfg", Engine.cfg(app));
                j.put("live", Engine.live(app));
                j.put("trades", new JSONArray(p.getString("trades", "[]")));
                j.put("log", new JSONArray(p.getString("log", "[]")));
                PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                j.put("battery", pm != null && pm.isIgnoringBatteryOptimizations(app.getPackageName()));
                j.put("version", BuildConfig.VERSION_NAME);
                return j.toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public String saveKeys(String id, String secret) {
            try { Keys.save(app, id, secret); Engine.log(app, "API key saved (" + Keys.maskedId(app) + ")"); return "ok"; }
            catch (Exception e) { return e.getMessage(); }
        }

        @JavascriptInterface
        public void clearKeys() {
            Engine.stopAll(app);
            Keys.clear(app);
            Engine.log(app, "API key removed from this phone");
        }

        /** Save the rule. Turning on needs a saved key. */
        @JavascriptInterface
        public String setCfg(String json) {
            try {
                JSONObject c = new JSONObject(json);
                boolean ok = c.optBoolean("ok", false);
                c.put("ok", false);
                JSONObject old = Engine.cfg(app);
                if (c.optBoolean("on") && !c.optBoolean("watch")) {
                    if (!Keys.has(app)) return "Add your Polymarket US API key first, or turn on Watch only.";
                    double stake = c.optDouble("stake", 0), loss = c.optDouble("loss", 0);
                    if (!(stake >= 1) || stake > 10000) return "Set a stake between $1 and $10,000.";
                    if (!(loss > 0)) return "Set a daily loss limit before trading real money.";
                    if (loss < stake * 1.02 + 0.05) return "Your daily loss limit must be a little above your stake (it leaves room for fees), or it could never trade. Raise the limit or lower the stake.";
                    // Real money with more at stake than what was last confirmed needs the confirm screen again
                    boolean riskier = !old.optBoolean("on") || old.optBoolean("watch")
                        || stake > old.optDouble("stake", 0) + 1e-9 || loss > old.optDouble("loss", 0) + 1e-9;
                    if (riskier && !ok) return "confirm";
                }
                Engine.prefs(app).edit().putString("cfg", c.toString()).commit();
                if (c.optBoolean("on") != old.optBoolean("on")) Engine.log(app, c.optBoolean("on") ? "ARMED: " + c.optString("txt") : "turned off");
                Engine.sync(app);
                return "ok";
            } catch (Exception e) { return e.getMessage(); }
        }

        @JavascriptInterface
        public void test() { new Thread(() -> reply("test", Engine.test(app))).start(); }

        @JavascriptInterface
        public void stopAll() { new Thread(() -> reply("stop", Engine.stopAll(app))).start(); }

        @JavascriptInterface
        public void refresh() { new Thread(() -> { Engine.refreshBalance(app); Engine.settleNow(app); reply("refresh", "ok"); }).start(); }

        @JavascriptInterface
        public void askBattery() {
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + app.getPackageName())));
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception ignored) { }
            }
        }

        @JavascriptInterface
        public void open(String url) {
            if (url != null && url.startsWith("https://")) runOnUiThread(() -> { try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { } });
        }
    }
}

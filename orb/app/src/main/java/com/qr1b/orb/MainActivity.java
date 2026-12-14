package com.qr1b.orb;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** One screen: the backtester page (assets/index.html). Java only reads files and downloads data for it. */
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
    }

    private void reply(String id, boolean ok, String body) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript("window.onNative&&onNative(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(body) + ")", null); });
    }

    private static String readAll(InputStream in) throws Exception {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = i.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    final class Bridge {
        private final Context app;
        Bridge(Context app) { this.app = app; }

        @JavascriptInterface
        public String version() { return BuildConfig.VERSION_NAME; }

        /** A file shipped in the app (the bundled market data). Empty if missing. */
        @JavascriptInterface
        public String asset(String name) {
            try { return readAll(app.getAssets().open(name)); } catch (Exception e) { return ""; }
        }

        /** A file this app saved earlier (downloaded bars). Empty if missing. */
        @JavascriptInterface
        public String readFile(String name) {
            try {
                File f = new File(app.getFilesDir(), new File(name).getName());
                return f.exists() ? readAll(new java.io.FileInputStream(f)) : "";
            } catch (Exception e) { return ""; }
        }

        @JavascriptInterface
        public boolean writeFile(String name, String text) {
            File f = new File(app.getFilesDir(), new File(name).getName());
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(text.getBytes(StandardCharsets.UTF_8));
                o.getFD().sync();
            } catch (Exception e) { return false; }
            return tmp.renameTo(f);
        }

        /** Downloads an https URL in the background; the answer arrives in onNative(id, ok, body). */
        @JavascriptInterface
        public void get(String id, String url) {
            new Thread(() -> {
                HttpURLConnection c = null;
                try {
                    if (!url.startsWith("https://")) throw new Exception("https only");
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(30000);
                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36");
                    c.setRequestProperty("Accept", "application/json,text/plain,*/*");
                    int code = c.getResponseCode();
                    if (code / 100 != 2) throw new Exception("HTTP " + code);
                    reply(id, true, readAll(c.getInputStream()));
                } catch (Exception e) {
                    reply(id, false, String.valueOf(e.getMessage()));
                } finally { if (c != null) c.disconnect(); }
            }, "orb-get").start();
        }

        /**
         * Downloads Dukascopy Nasdaq-100 bars for the given days ("YYYYMMDD,YYYYMMDD,..."), three at a time.
         * Progress arrives as onNative(id + ":progress", true, "done/total"); the end as onNative(id, true, JSON
         * {rows: csv text, failed: [days], empty: count}).
         */
        @JavascriptInterface
        public void dukascopy(String id, String days) {
            new Thread(() -> {
                String[] ds = days.isEmpty() ? new String[0] : days.split(",");
                ExecutorService ex = Executors.newFixedThreadPool(3);
                List<Future<String>> fs = new ArrayList<>();
                for (String d : ds) fs.add(ex.submit(() -> Duka.day(d)));
                StringBuilder rows = new StringBuilder();
                org.json.JSONArray failed = new org.json.JSONArray();
                int empty = 0;
                for (int i = 0; i < fs.size(); i++) {
                    try {
                        String r = fs.get(i).get();
                        if (r.isEmpty()) empty++;
                        rows.append(r);
                    } catch (Exception e) { failed.put(ds[i]); }
                    if ((i + 1) % 5 == 0 || i + 1 == fs.size()) reply(id + ":progress", true, (i + 1) + "/" + fs.size());
                }
                ex.shutdown();
                try {
                    reply(id, true, new JSONObject().put("rows", rows.toString()).put("failed", failed).put("empty", empty).toString());
                } catch (Exception e) { reply(id, false, String.valueOf(e.getMessage())); }
            }, "orb-duka").start();
        }

        @JavascriptInterface
        public void open(String url) {
            if (url != null && url.startsWith("https://")) runOnUiThread(() -> { try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { } });
        }
    }
}

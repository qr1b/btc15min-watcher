package com.qr1b.orblab;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One screen: the same app.html as the desktop app, loaded from the APK. Instead of a web
 * server, its API calls go through the private "OrbAndroid" bridge straight to the Python
 * engine in this process, so no other app on the phone can reach it.
 */
public class MainActivity extends Activity {
    private static final int PICK_CSV = 11, SAVE_FILE = 12;
    private static final String PAGE = "file:///android_asset/app.html";
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private WebView web;
    private int pickId = -1;
    private String saveText;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // Draw behind the status and navigation bars, then pad the page by their size.
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0B0E15"));
        root.setOnApplyWindowInsetsListener((v, in) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
                v.setPadding(i.left, i.top, i.right, i.bottom);
            } else {
                v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(),
                    in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            }
            return in;
        });

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0B0E15"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setTextZoom(100);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("https".equals(u.getScheme())) { try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { } }
                return true;   // the page itself never navigates away
            }
        });
        web.setWebChromeClient(new WebChromeClient());   // shows the page's confirm() dialogs
        web.addJavascriptInterface(new Bridge(getApplicationContext()), "OrbAndroid");
        web.loadUrl(PAGE);
        root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    @Override
    protected void onDestroy() {
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }

    private void reply(int id, String json) {
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript("window.__orbReply&&__orbReply(" + id + "," + JSONObject.quote(json) + ")", null);
        });
    }

    private static String err(String m) {
        try { return new JSONObject().put("code", 500).put("body", new JSONObject().put("error", m)).toString(); }
        catch (Exception e) { return "{\"code\":500,\"body\":{\"error\":\"error\"}}"; }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        Uri uri = (res == RESULT_OK && data != null) ? data.getData() : null;
        if (req == PICK_CSV) {
            final int id = pickId;
            pickId = -1;
            if (uri == null) { reply(id, "{\"cancelled\":true}"); return; }
            pool.submit(() -> {
                try {
                    String name = displayName(uri);
                    File tmp = File.createTempFile("upload", ".csv", getCacheDir());
                    try (InputStream in = getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[1 << 16];
                        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    }
                    reply(id, OrbApp.engine(this).callAttr("upload", name, tmp.getAbsolutePath()).toString());
                } catch (Throwable t) { reply(id, err("Couldn't read that file: " + t.getMessage())); }
            });
        } else if (req == SAVE_FILE) {
            final String text = saveText;
            saveText = null;
            if (uri == null || text == null) return;
            pool.submit(() -> {
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                    runOnUiThread(() -> Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "Couldn't save: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
        }
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return "data.csv";
    }

    /** What the page can call. Only this app's own page is ever loaded in the WebView. */
    final class Bridge {
        private final Context app;
        Bridge(Context app) { this.app = app; }

        /** An API call: answered later through window.__orbReply(id, json). */
        @JavascriptInterface
        public void call(int id, String method, String path, String body) {
            pool.submit(() -> {
                String out;
                try { out = OrbApp.engine(app).callAttr("handle", method, path, body).toString(); }
                catch (Throwable t) { out = err(String.valueOf(t.getMessage())); }
                if ("POST".equals(method) && path.startsWith("/api/paper/start") && out.startsWith("{\"code\": 200")) {
                    PaperService.start(app);
                    runOnUiThread(() -> {
                        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
                    });
                }
                reply(id, out);
            });
        }

        @JavascriptInterface
        public void pickCsv(int id) {
            runOnUiThread(() -> {
                pickId = id;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"text/csv", "text/comma-separated-values", "text/plain", "application/csv", "application/octet-stream"});
                try { startActivityForResult(i, PICK_CSV); }
                catch (Exception e) { pickId = -1; reply(id, err("No file picker on this phone.")); }
            });
        }

        @JavascriptInterface
        public void saveText(String name, String text) {
            runOnUiThread(() -> {
                saveText = text;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/csv").putExtra(Intent.EXTRA_TITLE, name);
                try { startActivityForResult(i, SAVE_FILE); } catch (Exception e) { saveText = null; }
            });
        }

        @JavascriptInterface
        public boolean batteryOk() {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(app.getPackageName());
        }

        @JavascriptInterface
        public void askBattery() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + app.getPackageName())));
                } catch (Exception e) {
                    try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public String version() { return BuildConfig.VERSION_NAME; }
    }
}

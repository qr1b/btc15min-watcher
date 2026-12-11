package com.qr1b.btcwatcher;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.WebView;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * Keeps the watcher's page running while the app is off screen (only while the user has
 * auto-buy or background alerts on): the page's renderer keeps its priority when hidden,
 * a light CPU wake lock lets it work with the screen off, and its timers are never paused.
 */
@CapacitorPlugin(name = "KeepAlive")
public class KeepAlivePlugin extends Plugin {
    private boolean on = false;
    private PowerManager.WakeLock lock;

    @PluginMethod
    public void set(PluginCall call) {
        on = Boolean.TRUE.equals(call.getBoolean("on", false));
        getActivity().runOnUiThread(this::apply);
        JSObject r = new JSObject();
        r.put("on", on);
        call.resolve(r);
    }

    @PluginMethod
    public void battery(PluginCall call) {
        JSObject r = new JSObject();
        r.put("unrestricted", unrestricted());
        call.resolve(r);
    }

    @PluginMethod
    public void askBattery(PluginCall call) {
        try {
            Intent i;
            if (!unrestricted()) {
                i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getContext().getPackageName()));
            } else {
                i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            }
            getActivity().startActivity(i);
        } catch (Exception e) {
            try {
                getActivity().startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getContext().getPackageName())));
            } catch (Exception ignored) { }
        }
        call.resolve();
    }

    private boolean unrestricted() {
        PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getContext().getPackageName());
    }

    private void apply() {
        WebView w = getBridge().getWebView();
        if (w != null && Build.VERSION.SDK_INT >= 26) {
            w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, !on);
        }
        if (w != null && on) { w.onResume(); w.resumeTimers(); }
        PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
        if (on && lock == null && pm != null) {
            lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "btcwatcher:watch");
            lock.setReferenceCounted(false);
            lock.acquire();
        } else if (!on && lock != null) {
            if (lock.isHeld()) lock.release();
            lock = null;
        }
    }

    @Override
    protected void handleOnPause() {
        if (on) getActivity().runOnUiThread(this::apply);
    }

    @Override
    protected void handleOnStop() {
        if (on) getActivity().runOnUiThread(this::apply);
    }

    @Override
    protected void handleOnDestroy() {
        if (lock != null && lock.isHeld()) lock.release();
        lock = null;
    }
}

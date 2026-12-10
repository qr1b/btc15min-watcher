package com.qr1b.btcwatcher;

import android.content.Context;

import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/** Lets the web app push its live numbers to the home-screen widget. */
@CapacitorPlugin(name = "Widget")
public class WidgetPlugin extends Plugin {
    @PluginMethod
    public void update(PluginCall call) {
        Context c = getContext();
        Double up = call.getDouble("up", -1.0);
        Double ends = call.getDouble("ends", 0.0);
        c.getSharedPreferences(OddsWidget.PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("up", up == null ? -1f : up.floatValue())
            .putLong("ends", ends == null ? 0L : (long) (ends * 1000))
            .putString("line", call.getString("line", ""))
            .putLong("at", System.currentTimeMillis())
            .putString("src", "app")
            .apply();
        OddsWidget.renderAll(c);
        call.resolve();
    }
}

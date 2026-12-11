package com.qr1b.btctrader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground service that exists while the auto-trader is armed. It keeps the CPU and
 * Wi-Fi awake with the screen off, runs the Engine, and shows its live status.
 * Android restarts it (START_STICKY) if it is killed.
 */
public class TraderService extends Service {
    static final int NOTE_ID = 4343;
    private static final String CH = "trader_watch";
    private static volatile TraderService inst;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    static boolean running() { return inst != null; }

    static void start(Context c) {
        try { c.startForegroundService(new Intent(c, TraderService.class)); }
        catch (Exception e) { Engine.log(c, "couldn’t start the auto-trader service: " + e.getMessage()); }
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, TraderService.class)); } catch (Exception ignored) { }
    }

    /** Update the ongoing notification's text. */
    static void show(String title, String text) {
        TraderService s = inst;
        if (s == null) return;
        NotificationManager nm = (NotificationManager) s.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) try { nm.notify(NOTE_ID, s.note(title, text)); } catch (SecurityException ignored) { }
    }

    private Notification note(String title, String text) {
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat_trade)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 8, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
            .build();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.createNotificationChannel(new NotificationChannel(CH, "Auto-trader running", NotificationManager.IMPORTANCE_LOW));
        Notification n = note("Auto-trader armed", "Waiting for your time window");
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NOTE_ID, n);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "btctrader:engine");
            wake.setReferenceCounted(false);
            wake.acquire();
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            wifi = wm.createWifiLock(Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "btctrader:engine");
            wifi.setReferenceCounted(false);
            wifi.acquire();
        }
        Engine.log(this, "auto-trader service started");
        Engine.startLoop(getApplicationContext());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!Engine.armed(this)) { stopSelf(); return START_NOT_STICKY; }
        Engine.startLoop(getApplicationContext());
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Engine.stopLoop();
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        inst = null;
        Engine.log(this, "auto-trader service stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}

package com.qr1b.orblab;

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
import android.util.Log;

import org.json.JSONObject;

/**
 * Foreground service that exists while the paper trader runs. It keeps the CPU and Wi-Fi
 * awake with the screen off and shows the trader's status. If Android kills the app,
 * it restarts this service (START_STICKY), which resumes the trader with the same settings.
 */
public class PaperService extends Service {
    static final String STOP = "com.qr1b.orblab.STOP";
    private static final int NOTE_ID = 5151;
    private static final String CH = "paper_trader";
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private volatile boolean alive;
    private Thread watcher;

    static void start(Context c) {
        try { c.startForegroundService(new Intent(c, PaperService.class)); }
        catch (Exception e) { Log.w("orblab", "couldn't start the paper service", e); }
    }

    private Notification note(String title, String text) {
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Intent stop = new Intent(this, PaperService.class).setAction(STOP);
        return new Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat_orb)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(new Notification.Action.Builder(null, "Stop paper trader",
                PendingIntent.getService(this, 2, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build())
            .build();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.createNotificationChannel(new NotificationChannel(CH, "Paper trader running", NotificationManager.IMPORTANCE_LOW));
        Notification n = note("Paper trader", "Starting…");
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NOTE_ID, n);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orblab:paper");
            wake.setReferenceCounted(false);
            wake.acquire();
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            wifi = wm.createWifiLock(Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "orblab:paper");
            wifi.setReferenceCounted(false);
            wifi.acquire();
        }
        alive = true;
        watcher = new Thread(this::watch, "orb-paper-watch");
        watcher.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            new Thread(() -> {
                try { OrbApp.engine(this).callAttr("stop_paper"); } catch (Exception e) { Log.w("orblab", "stop", e); }
            }, "orb-paper-stop").start();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    /** Resume the trader if Android restarted us, then mirror its status in the notification. */
    private void watch() {
        try { OrbApp.engine(this).callAttr("resume"); } catch (Exception e) { Log.w("orblab", "resume", e); }
        int idle = 0;
        while (alive) {
            try {
                JSONObject s = new JSONObject(OrbApp.engine(this).callAttr("service_state").toString());
                if (!s.optBoolean("running")) {
                    if (++idle >= 2) { stopSelf(); return; }   // stopped (from the app or the notification)
                } else {
                    idle = 0;
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) try { nm.notify(NOTE_ID, note(s.optString("title"), s.optString("text"))); } catch (SecurityException ignored) { }
                }
            } catch (Exception e) { Log.w("orblab", "watch", e); }
            try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
        }
    }

    @Override
    public void onDestroy() {
        alive = false;
        if (watcher != null) watcher.interrupt();
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}

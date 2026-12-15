package app.paper15.live

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.paper15.R
import app.paper15.ui.MainActivity
import java.util.concurrent.atomic.AtomicInteger

class Notifier(private val ctx: Context) {
    private val ids = AtomicInteger(100)

    fun ensureChannels() {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Bot status", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Quiet persistent notice while the auto bot runs"
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_DOWNLOAD, "History downloads", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress while backtest history downloads"
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_TRADES, "Trades", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Auto buys and sells"
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_SETTLE, "Settlements", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Market results for your positions"
            },
        )
    }

    fun canPost(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun open(): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun status(text: String): Notification = NotificationCompat.Builder(ctx, CH_STATUS)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle("Auto bot running")
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(open())
        .build()

    fun updateStatus(text: String) = post(STATUS_ID, status(text))

    fun download(stage: String, done: Int, total: Int): Notification = NotificationCompat.Builder(ctx, CH_DOWNLOAD)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle("Downloading backtest history")
        .setContentText(if (total > 0) "$stage  ·  $done of $total" else stage)
        .setProgress(total, done, total <= 0)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(open())
        .build()

    fun updateDownload(stage: String, done: Int, total: Int) = post(DOWNLOAD_ID, download(stage, done, total))

    fun trade(title: String, text: String) = post(ids.incrementAndGet(), simple(CH_TRADES, title, text))

    fun settlement(title: String, text: String) = post(ids.incrementAndGet(), simple(CH_SETTLE, title, text))

    private fun simple(ch: String, title: String, text: String) = NotificationCompat.Builder(ctx, ch)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setAutoCancel(true)
        .setContentIntent(open())
        .build()

    @Suppress("MissingPermission")
    private fun post(id: Int, n: Notification) {
        if (!canPost()) return
        NotificationManagerCompat.from(ctx).notify(id, n)
    }

    companion object {
        const val CH_STATUS = "status"
        const val CH_TRADES = "trades"
        const val CH_SETTLE = "settlements"
        const val CH_DOWNLOAD = "downloads"
        const val STATUS_ID = 1
        const val DOWNLOAD_ID = 2
    }
}

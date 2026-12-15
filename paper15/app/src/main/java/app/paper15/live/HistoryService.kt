package app.paper15.live

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.paper15.Paper15App
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps a long backtest-history download alive when the app is in the background
 * (type dataSync), with a progress notification. It stops itself when the download ends.
 */
class HistoryService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val c = (application as Paper15App).container
        c.notifier.ensureChannels()
        ServiceCompat.startForeground(
            this, Notifier.DOWNLOAD_ID, c.notifier.download("Starting", 0, 0),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Paper15:history")
            .apply { setReferenceCounted(false) }
        scope.launch {
            while (isActive) {
                wakeLock?.acquire(60_000L)
                val s = c.downloads.state.value
                if (!s.running) break
                c.notifier.updateDownload(s.stage, s.done, s.total)
                delay(2_000)
            }
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    /** Android 15+ caps dataSync services at 6 hours a day; what's cached so far is kept. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        (application as Paper15App).container.downloads.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, HistoryService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, HistoryService::class.java))
    }
}

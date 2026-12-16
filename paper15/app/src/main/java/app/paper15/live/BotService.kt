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
import app.paper15.core.Fmt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the auto bot alive with the screen off: a foreground service (type specialUse)
 * with a quiet ongoing notification, plus a partial wake lock so the CPU keeps polling.
 */
class BotService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var statusJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val c = (application as Paper15App).container
        c.notifier.ensureChannels()
        ServiceCompat.startForeground(
            this, Notifier.STATUS_ID, c.notifier.status("Starting"),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Paper15:bot")
            .apply { setReferenceCounted(false) }
        c.core.acquire(HOLDER)
        statusJob = scope.launch {
            while (isActive) {
                // The bot can switch itself off (stop after a loss); then the service goes too.
                if (!c.settings.value.botEnabled) {
                    stopSelf()
                    break
                }
                // Re-arm a bounded wake lock each cycle rather than holding one forever.
                wakeLock?.acquire(WAKE_MS)
                val s = c.core.state.value
                val m = s.market
                val text = buildString {
                    if (m != null) append(Fmt.countdown(s.secondsLeft)).append(" left  ·  ")
                    append(s.botStatus)
                }
                c.notifier.updateStatus(text)
                delay(5_000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = (application as Paper15App).container
        if (!c.settings.value.botEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away leaves the bot running; the service is stopWithTask=false.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        statusJob?.cancel()
        scope.cancel()
        (application as Paper15App).container.core.release(HOLDER)
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        private const val HOLDER = "service"
        private const val WAKE_MS = 60_000L

        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, BotService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, BotService::class.java))
    }
}

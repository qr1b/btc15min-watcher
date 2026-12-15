package app.paper15.data

import android.content.Context
import app.paper15.core.backtest.HistMarket
import app.paper15.core.backtest.HistoryLoader
import app.paper15.live.HistoryService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

data class DownloadState(
    val running: Boolean = false,
    val stage: String = "",
    val done: Int = 0,
    val total: Int = 0,
    /** When the current stage started, and how far along it was then (for the time estimate). */
    val stageStartMs: Long = 0,
    val stageStartDone: Int = 0,
) {
    val fraction: Float? get() = if (total > 0) done / total.toFloat() else null

    /** Seconds left in this stage at the rate so far, once there is enough to go on. */
    fun etaSec(nowMs: Long): Long? {
        val did = done - stageStartDone
        val elapsed = nowMs - stageStartMs
        if (total <= 0 || did < 20 || elapsed < 5_000) return null
        return (total - done) * elapsed / did / 1000
    }
}

/**
 * History loads run here, in the app's own scope, not the screen's: leaving the Backtest
 * screen (or the app) doesn't stop a long download. While the network is in use a
 * foreground service keeps the process alive. Everything is cached as it arrives, so a
 * stopped download picks up where it left off.
 */
class HistoryDownloads(private val ctx: Context, private val loader: HistoryLoader) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state
    private var job: Deferred<List<HistMarket>>? = null
    private var jobRange: LongRange? = null
    private var serviceStarted = false

    suspend fun load(range: LongRange): List<HistMarket> {
        val d = synchronized(this) {
            job?.takeIf { it.isActive && jobRange == range } ?: run {
                job?.cancel()
                start(range).also { job = it; jobRange = range }
            }
        }
        return d.await()
    }

    fun cancel() = synchronized(this) { job?.cancel() }

    private fun start(range: LongRange) = scope.async {
        _state.value = DownloadState(running = true, stage = "Checking cache", stageStartMs = System.currentTimeMillis())
        try {
            loader.load(range.first, range.last) { p ->
                // Only real downloads need the service; a cached load finishes in a moment.
                if (!serviceStarted && (p.stage.startsWith("Listing") || p.stage.contains("candles"))) {
                    serviceStarted = runCatching { HistoryService.start(ctx) }.isSuccess
                }
                _state.update {
                    val now = System.currentTimeMillis()
                    if (it.stage != p.stage) it.copy(stage = p.stage, done = p.done, total = p.total, stageStartMs = now, stageStartDone = p.done)
                    else it.copy(done = p.done, total = p.total)
                }
            }
        } finally {
            _state.update { it.copy(running = false) }
            if (serviceStarted) runCatching { HistoryService.stop(ctx) }
            serviceStarted = false
        }
    }
}

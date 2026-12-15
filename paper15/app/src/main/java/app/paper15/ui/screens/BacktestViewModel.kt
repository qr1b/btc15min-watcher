package app.paper15.ui.screens

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.paper15.Paper15App
import app.paper15.core.AutoConfig
import app.paper15.core.FeeModel
import app.paper15.core.backtest.Axis
import app.paper15.core.backtest.BacktestResult
import app.paper15.core.backtest.Backtester
import app.paper15.core.backtest.HistMarket
import app.paper15.core.backtest.Optimizer
import app.paper15.core.backtest.OptimizerRow
import app.paper15.core.backtest.OptimizerSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class RangeChoice(val label: String, val days: Int) {
    D1("1D", 1), D7("7D", 7), D30("30D", 30), D90("90D", 90), Y1("1Y", 365), CUSTOM("Dates", 0)
}

data class BacktestUi(
    val range: RangeChoice = RangeChoice.D7,
    val customFrom: Long? = null,
    val customTo: Long? = null,
    val loading: String? = null,
    val error: String? = null,
    val marketCount: Int = 0,
    val result: BacktestResult? = null,
    val spec: OptimizerSpec = OptimizerSpec(),
    val optimizing: Boolean = false,
    val optProgress: Pair<Int, Int>? = null,
    val rows: List<OptimizerRow> = emptyList(),
    val cachedMarkets: Int = 0,
    /** Rank optimizer rows by the training part (default) or the held-out test part. */
    val rankByTest: Boolean = false,
) {
    val sortedRows: List<OptimizerRow>
        get() = if (rankByTest) rows.sortedByDescending { it.test?.stats?.netCc ?: Long.MIN_VALUE } else rows
}

class BacktestViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as Paper15App).container
    private val _ui = MutableStateFlow(BacktestUi())
    val ui: StateFlow<BacktestUi> = _ui
    private var job: Job? = null
    private var loaded: Pair<LongRange, List<HistMarket>>? = null

    /** History download progress; the download itself lives in the app, not this screen. */
    val download = c.downloads.state

    init {
        viewModelScope.launch { _ui.update { it.copy(cachedMarkets = c.historyCache.size()) } }
    }

    fun setRange(r: RangeChoice) = _ui.update { it.copy(range = r) }
    fun setCustom(from: Long, to: Long) = _ui.update { it.copy(range = RangeChoice.CUSTOM, customFrom = from, customTo = to) }
    fun setSpec(f: (OptimizerSpec) -> OptimizerSpec) = _ui.update { it.copy(spec = f(it.spec)) }
    fun setRankByTest(v: Boolean) = _ui.update { it.copy(rankByTest = v) }

    private fun window(): LongRange {
        val u = _ui.value
        // Rounded to the 15-minute market grid so repeated runs reuse the same loaded window.
        val now = System.currentTimeMillis() / 1000 / 900 * 900
        return if (u.range == RangeChoice.CUSTOM && u.customFrom != null && u.customTo != null) {
            u.customFrom..minOf(u.customTo, now)
        } else (now - u.range.days * 86_400L)..now
    }

    private suspend fun fees(): FeeModel {
        val p = c.settings.value.feePrecisionCc
        val s = c.core.state.value.series ?: runCatching { c.kalshi.series() }.getOrNull()
        return s?.feeModel(p) ?: FeeModel(precisionCc = p)
    }

    private suspend fun markets(): List<HistMarket> {
        val w = window()
        loaded?.let { (r, ms) -> if (r == w) return ms }
        _ui.update { it.copy(loading = "Loading history") }
        val ms = c.downloads.load(w)
        loaded = w to ms
        _ui.update { it.copy(marketCount = ms.size) }
        return ms
    }

    fun runBacktest() {
        job?.cancel()
        job = viewModelScope.launch(Dispatchers.Default) {
            _ui.update { it.copy(loading = "Loading", error = null, result = null) }
            try {
                val ms = markets()
                _ui.update { it.copy(loading = "Replaying ${ms.size} markets") }
                val r = Backtester(fees()).run(ms, c.settings.value.auto, c.settings.value.startingCashCc)
                _ui.update { it.copy(result = r, loading = null, cachedMarkets = c.historyCache.size()) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _ui.update { it.copy(loading = null, error = e.message ?: "Failed to load data") }
            }
        }
    }

    fun runOptimizer() {
        job?.cancel()
        job = viewModelScope.launch(Dispatchers.Default) {
            _ui.update { it.copy(optimizing = true, rows = emptyList(), error = null, optProgress = 0 to it.spec.grid(AutoConfig()).size) }
            try {
                val ms = markets()
                _ui.update { it.copy(loading = null) }
                val rows = Optimizer(fees()).run(ms, _ui.value.spec, c.settings.value.auto, c.settings.value.startingCashCc) { d, t ->
                    _ui.update { it.copy(optProgress = d to t) }
                }
                _ui.update { it.copy(rows = rows, optimizing = false, cachedMarkets = c.historyCache.size()) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    _ui.update { it.copy(optimizing = false, loading = null) }
                    throw e
                }
                _ui.update { it.copy(optimizing = false, loading = null, error = e.message ?: "Optimizer failed") }
            }
        }
    }

    /** Stops the run and any download; what has downloaded so far stays cached. */
    fun cancel() {
        job?.cancel()
        c.downloads.cancel()
        _ui.update { it.copy(optimizing = false, loading = null) }
    }

    /** Copies a row's tuned rules into the live Auto settings (size, side etc. are kept). */
    fun apply(row: OptimizerRow) {
        val r = row.result.config
        c.settings.updateAuto {
            it.copy(
                oddsEnabled = true, oddsMin = r.oddsMin, oddsMax = r.oddsMax,
                timeEnabled = true, maxSecondsLeft = r.maxSecondsLeft,
                cushionEnabled = r.cushionEnabled, cushionUsd = r.cushionUsd,
                stopLossEnabled = r.stopLossEnabled, stopLossCc = r.stopLossCc,
                gapEnabled = r.gapEnabled, gapUsd = r.gapUsd,
            )
        }
    }

    fun clearCache() = viewModelScope.launch(Dispatchers.IO) {
        c.downloads.cancel()
        c.historyCache.clear()
        loaded = null
        _ui.update { it.copy(cachedMarkets = 0) }
    }

    companion object {
        fun axisLabel(a: Axis) = if (a.from == a.to) fmt(a.from) else "${fmt(a.from)}-${fmt(a.to)} by ${fmt(a.step)}"
        private fun fmt(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
    }
}


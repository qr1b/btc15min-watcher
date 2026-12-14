package app.paper15.core.backtest

import app.paper15.core.AutoConfig
import app.paper15.core.Cc
import app.paper15.core.FeeModel
import app.paper15.core.Milli
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Inclusive numeric range for a grid axis. */
data class Axis(val from: Double, val to: Double, val step: Double) {
    fun values(): List<Double> {
        if (step <= 0 || to < from) return listOf(from)
        val out = ArrayList<Double>()
        var v = from
        while (v <= to + 1e-9) {
            out += Math.round(v * 1000) / 1000.0
            v += step
        }
        return out
    }
}

data class OptimizerSpec(
    val oddsMinPct: Axis = Axis(80.0, 90.0, 5.0),
    val oddsMaxPct: Axis = Axis(90.0, 95.0, 5.0),
    val minutesLeft: Axis = Axis(2.0, 6.0, 2.0),
    val cushionUsd: Axis = Axis(0.0, 60.0, 20.0),
    val stopLossUsd: Axis = Axis(10.0, 30.0, 10.0),
    val includeNoStop: Boolean = true,
) {
    /** All combinations, skipping min >= max odds. Stop loss null means "off". */
    fun grid(base: AutoConfig): List<AutoConfig> {
        val stops: List<Double?> = stopLossUsd.values().map { it as Double? } + if (includeNoStop) listOf(null) else emptyList()
        val out = ArrayList<AutoConfig>()
        for (lo in oddsMinPct.values()) for (hi in oddsMaxPct.values()) {
            if (lo >= hi) continue
            for (mins in minutesLeft.values()) for (cush in cushionUsd.values()) for (stop in stops) {
                out += base.copy(
                    oddsEnabled = true,
                    oddsMin = pctMilli(lo),
                    oddsMax = pctMilli(hi),
                    timeEnabled = true,
                    maxSecondsLeft = (mins * 60).toInt(),
                    cushionEnabled = cush > 0,
                    cushionUsd = cush,
                    stopLossEnabled = stop != null,
                    stopLossCc = ((stop ?: 0.0) * 10_000).toLong(),
                )
            }
        }
        return out
    }

    private fun pctMilli(p: Double): Milli = Math.round(p * 10).toInt()
}

data class OptimizerRow(val result: BacktestResult) {
    val reliable: Boolean get() = result.stats.trades >= MIN_TRADES

    companion object {
        const val MIN_TRADES = 30
    }
}

class Optimizer(fees: FeeModel) {
    private val backtester = Backtester(fees)

    suspend fun run(
        markets: List<HistMarket>,
        spec: OptimizerSpec,
        base: AutoConfig,
        startingCashCc: Cc,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<OptimizerRow> {
        val grid = spec.grid(base)
        val rows = ArrayList<OptimizerRow>(grid.size)
        grid.forEachIndexed { i, cfg ->
            currentCoroutineContext().ensureActive()
            rows += OptimizerRow(backtester.run(markets, cfg, startingCashCc))
            if (i % 8 == 0 || i == grid.lastIndex) onProgress(i + 1, grid.size)
        }
        return rows.sortedByDescending { it.result.stats.netCc }
    }
}

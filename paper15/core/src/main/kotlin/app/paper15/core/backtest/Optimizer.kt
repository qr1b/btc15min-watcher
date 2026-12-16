package app.paper15.core.backtest

import app.paper15.core.AutoConfig
import app.paper15.core.Cc
import app.paper15.core.FeeModel
import app.paper15.core.Milli
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    val stopLossUsd: Axis = Axis(10.0, 20.0, 10.0),
    val includeNoStop: Boolean = true,
    /** False: stop loss stays off in every combination. */
    val searchStop: Boolean = true,
    /** Gap exit levels to try ($ from the price to beat). */
    val gapUsd: Axis = Axis(0.0, 10.0, 10.0),
    val searchGap: Boolean = true,
    val includeNoGap: Boolean = true,
    /** Take-profit targets to try ($ gain after the exit fee). */
    val takeProfitUsd: Axis = Axis(5.0, 10.0, 5.0),
    val searchTakeProfit: Boolean = false,
    val includeNoTakeProfit: Boolean = true,
    /** Last-minute exit: $ past the price to beat (against you), and minutes left when it applies. */
    val lateExitUsd: Axis = Axis(0.0, 10.0, 10.0),
    val lateExitMinutes: Axis = Axis(1.0, 1.0, 1.0),
    val searchLateExit: Boolean = false,
    val includeNoLateExit: Boolean = true,
    /** Share of the date range (latest markets) held out for testing; 0 = no split. */
    val holdout: Double = 0.3,
) {
    /** All combinations, skipping min >= max odds. Stop loss null means "off". */
    fun grid(base: AutoConfig): List<AutoConfig> {
        val stops: List<Double?> = (if (searchStop) stopLossUsd.values().map { it as Double? } else emptyList()) +
            if (includeNoStop || !searchStop) listOf(null) else emptyList()
        val gaps: List<Double?> = (if (searchGap) gapUsd.values().map { it as Double? } else emptyList()) +
            if (includeNoGap || !searchGap) listOf(null) else emptyList()
        val targets: List<Double?> = (if (searchTakeProfit) takeProfitUsd.values().map { it as Double? } else emptyList()) +
            if (includeNoTakeProfit || !searchTakeProfit) listOf(null) else emptyList()
        val lates: List<Pair<Double, Double>?> =
            (if (searchLateExit) lateExitUsd.values().flatMap { usd -> lateExitMinutes.values().map { m -> usd to m } } else emptyList()) +
                if (includeNoLateExit || !searchLateExit) listOf(null) else emptyList()
        val out = ArrayList<AutoConfig>()
        for (lo in oddsMinPct.values()) for (hi in oddsMaxPct.values()) {
            if (lo >= hi) continue
            for (mins in minutesLeft.values()) for (cush in cushionUsd.values()) for (stop in stops) for (gap in gaps)
            for (tp in targets) for (late in lates) {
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
                    gapEnabled = gap != null,
                    gapUsd = gap ?: base.gapUsd,
                    takeProfitEnabled = tp != null,
                    takeProfitCc = tp?.let { Math.round(it * 10_000) } ?: base.takeProfitCc,
                    lateExitEnabled = late != null,
                    lateExitUsd = late?.first ?: base.lateExitUsd,
                    lateExitSecondsLeft = late?.let { (it.second * 60).toInt() } ?: base.lateExitSecondsLeft,
                )
            }
        }
        return out
    }

    private fun pctMilli(p: Double): Milli = Math.round(p * 10).toInt()
}

/**
 * One grid point (summary stats only: no trade list or equity curve). [result] is the run on the training part (or the whole range when there
 * is no holdout); [test] is the same rules on the held-out later markets, never seen
 * while choosing.
 */
data class OptimizerRow(val result: BacktestResult, val test: BacktestResult? = null) {
    val reliable: Boolean get() = result.stats.trades >= MIN_TRADES

    /** Made money on both parts with a usable test sample. */
    val heldUp: Boolean get() = test != null && result.stats.netCc > 0 && test.stats.netCc > 0 && test.stats.trades >= MIN_TEST_TRADES

    companion object {
        const val MIN_TRADES = 30
        const val MIN_TEST_TRADES = 10
    }
}

data class Split(val train: List<HistMarket>, val test: List<HistMarket>)

class Optimizer(fees: FeeModel) {
    private val backtester = Backtester(fees)

    suspend fun run(
        markets: List<HistMarket>,
        spec: OptimizerSpec,
        base: AutoConfig,
        startingCashCc: Cc,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<OptimizerRow> {
        // "Stop after a loss" would end every row at its first loss and make the ranking
        // meaningless, so the search scores every setting over the whole range.
        val grid = spec.grid(base.copy(stopAfterLoss = false))
        val (train, test) = split(markets, spec.holdout)
        // Bars are flattened once and shared by every grid point.
        val trainP = Backtester.Prepared(train)
        val testP = if (test.isEmpty()) null else Backtester.Prepared(test)
        val done = AtomicInteger(0)
        // Settings that differ only in their exits (stop, gap, target) enter on the same
        // bars, so entry signals are worked out once per group and shared. Groups are
        // independent and run in parallel.
        val groups = grid.groupBy { entryKey(it) }.values
        val rows = coroutineScope {
            groups.map { group ->
                async(Dispatchers.Default) {
                    currentCoroutineContext().ensureActive()
                    val trainSig = backtester.signals(trainP, group[0])
                    val testSig = testP?.let { backtester.signals(it, group[0]) }
                    group.map { cfg ->
                        currentCoroutineContext().ensureActive()
                        val row = OptimizerRow(
                            backtester.run(trainP, cfg, startingCashCc, trainSig, keepTrades = false),
                            testP?.let { backtester.run(it, cfg, startingCashCc, testSig!!, keepTrades = false) },
                        )
                        val d = done.incrementAndGet()
                        if (d % 16 == 0 || d == grid.size) onProgress(d, grid.size)
                        row
                    }
                }
            }.awaitAll().flatten()
        }
        return rows.sortedByDescending { it.result.stats.netCc }
    }

    companion object {
        /** Everything the entry signals depend on. */
        private fun entryKey(c: AutoConfig) = listOf(
            c.oddsEnabled, c.oddsMin, c.oddsMax, c.timeEnabled, c.maxSecondsLeft, c.cushionEnabled, c.cushionUsd, c.sideMode,
        )

        /** Chronological split: the latest [holdout] share of markets becomes the test set. */
        fun split(markets: List<HistMarket>, holdout: Double): Split {
            val sorted = markets.sortedBy { it.closeTs }
            if (holdout <= 0.0 || sorted.size < 4) return Split(sorted, emptyList())
            val cut = (sorted.size * (1 - holdout)).toInt().coerceIn(1, sorted.size - 1)
            return Split(sorted.subList(0, cut), sorted.subList(cut, sorted.size))
        }
    }
}

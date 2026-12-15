package app.paper15.core

/** Minimal view of a finished trade, shared by the live Stats tab and the backtester. */
data class ClosedTrade(
    val closedAtSec: Long,
    val pnlCc: Cc,
    val contracts: Int,
    val entryPrice: Milli,
    val entryFeeCc: Cc,
)

data class TradeStats(
    val trades: Int,
    val wins: Int,
    val losses: Int,
    val netCc: Cc,
    val avgWinCc: Cc,
    val avgLossCc: Cc,
    val bestCc: Cc,
    val worstCc: Cc,
    val roi: Double,
    /** Positive = current run of wins, negative = current run of losses. */
    val streak: Int,
    val maxDrawdownCc: Cc,
    /** Contract-weighted average entry price. */
    val avgEntry: Double,
    /**
     * Win rate needed to break even holding to settlement at the average entry price
     * and fee: a win returns 1 - P - f, a loss costs P + f, so p* = P + f.
     */
    val breakEvenWinRate: Double,
    /** Cumulative P&L after each trade, in order: (time, cumulative). */
    val curve: List<Pair<Long, Cc>>,
) {
    val winRate: Double get() = if (trades == 0) 0.0 else wins.toDouble() / trades

    companion object {
        fun of(input: List<ClosedTrade>, startingCashCc: Cc): TradeStats {
            val acc = StatsAccumulator(keepCurve = true)
            for (t in input.sortedBy { it.closedAtSec }) acc.add(t.closedAtSec, t.pnlCc, t.contracts, t.entryPrice, t.entryFeeCc)
            return acc.build(startingCashCc)
        }
    }
}

/**
 * Builds [TradeStats] one trade at a time, in close order, without keeping the trades.
 * The optimizer uses it so thousands of runs don't each hold a trade list.
 */
class StatsAccumulator(private val keepCurve: Boolean) {
    private var n = 0
    private var wins = 0
    private var sumWin = 0L
    private var sumLoss = 0L
    private var best = Long.MIN_VALUE
    private var worst = Long.MAX_VALUE
    private var cum = 0L
    private var peak = 0L
    private var dd = 0L
    private var streak = 0
    private var contracts = 0L
    private var entryValue = 0L
    private var entryFees = 0L
    private var lastTs = Long.MIN_VALUE
    private val curve = ArrayList<Pair<Long, Cc>>()

    /** False if trades arrived out of time order (the caller then needs [TradeStats.of]). */
    var inOrder = true
        private set

    fun add(closedAtSec: Long, pnlCc: Cc, qty: Int, entryPrice: Milli, entryFeeCc: Cc) {
        if (closedAtSec < lastTs) inOrder = false
        lastTs = closedAtSec
        n++
        val win = pnlCc > 0
        if (win) { wins++; sumWin += pnlCc } else sumLoss += pnlCc
        best = maxOf(best, pnlCc)
        worst = minOf(worst, pnlCc)
        cum += pnlCc
        peak = maxOf(peak, cum)
        dd = maxOf(dd, peak - cum)
        // The run of wins or losses ending at the latest trade.
        streak = if (win) (if (streak > 0) streak + 1 else 1) else (if (streak < 0) streak - 1 else -1)
        contracts += qty
        entryValue += entryPrice.toLong() * qty
        entryFees += entryFeeCc
        if (keepCurve) curve += closedAtSec to cum
    }

    fun build(startingCashCc: Cc): TradeStats {
        val losses = n - wins
        val avgEntry = if (contracts == 0L) 0.0 else entryValue / contracts.toDouble() / 1000.0
        val avgFeePer = if (contracts == 0L) 0.0 else entryFees / contracts.toDouble() / CC_PER_DOLLAR
        return TradeStats(
            trades = n,
            wins = wins,
            losses = losses,
            netCc = cum,
            avgWinCc = if (wins == 0) 0 else sumWin / wins,
            avgLossCc = if (losses == 0) 0 else sumLoss / losses,
            bestCc = if (n == 0) 0 else best,
            worstCc = if (n == 0) 0 else worst,
            roi = if (startingCashCc == 0L) 0.0 else cum.toDouble() / startingCashCc,
            streak = streak,
            maxDrawdownCc = dd,
            avgEntry = avgEntry,
            breakEvenWinRate = if (contracts == 0L) 0.0 else avgEntry + avgFeePer,
            curve = if (keepCurve) curve else emptyList(),
        )
    }
}

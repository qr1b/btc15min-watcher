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
            val ts = input.sortedBy { it.closedAtSec }
            val wins = ts.filter { it.pnlCc > 0 }
            val losses = ts.filter { it.pnlCc <= 0 }
            var cum = 0L
            var peak = 0L
            var dd = 0L
            val curve = ArrayList<Pair<Long, Cc>>(ts.size)
            for (t in ts) {
                cum += t.pnlCc
                peak = maxOf(peak, cum)
                dd = maxOf(dd, peak - cum)
                curve += t.closedAtSec to cum
            }
            var streak = 0
            for (t in ts.asReversed()) {
                val w = t.pnlCc > 0
                if (streak == 0) streak = if (w) 1 else -1
                else if (w && streak > 0) streak++
                else if (!w && streak < 0) streak--
                else break
            }
            val contracts = ts.sumOf { it.contracts.toLong() }
            val avgEntry = if (contracts == 0L) 0.0 else ts.sumOf { it.entryPrice.toLong() * it.contracts } / contracts.toDouble() / 1000.0
            val avgFeePer = if (contracts == 0L) 0.0 else ts.sumOf { it.entryFeeCc } / contracts.toDouble() / CC_PER_DOLLAR
            return TradeStats(
                trades = ts.size,
                wins = wins.size,
                losses = losses.size,
                netCc = cum,
                avgWinCc = if (wins.isEmpty()) 0 else wins.sumOf { it.pnlCc } / wins.size,
                avgLossCc = if (losses.isEmpty()) 0 else losses.sumOf { it.pnlCc } / losses.size,
                bestCc = ts.maxOfOrNull { it.pnlCc } ?: 0,
                worstCc = ts.minOfOrNull { it.pnlCc } ?: 0,
                roi = if (startingCashCc == 0L) 0.0 else cum.toDouble() / startingCashCc,
                streak = streak,
                maxDrawdownCc = dd,
                avgEntry = avgEntry,
                breakEvenWinRate = if (contracts == 0L) 0.0 else avgEntry + avgFeePer,
                curve = curve,
            )
        }
    }
}

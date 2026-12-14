package app.paper15.core.backtest

import app.paper15.core.AutoConfig
import app.paper15.core.Cc
import app.paper15.core.ClosedTrade
import app.paper15.core.EntryDecision
import app.paper15.core.ExitDecision
import app.paper15.core.ExitReason
import app.paper15.core.FeeModel
import app.paper15.core.Ledger
import app.paper15.core.MarketSnapshot
import app.paper15.core.Milli
import app.paper15.core.OpenPosition
import app.paper15.core.Quote
import app.paper15.core.RuleEngine
import app.paper15.core.Settlement
import app.paper15.core.Side
import app.paper15.core.TradeStats

data class BtTrade(
    val ticker: String,
    val side: Side,
    val contracts: Int,
    val entryTs: Long,
    val entryPrice: Milli,
    val entryFeeCc: Cc,
    val exitTs: Long,
    /** Sale price, or 1000 / 0 when held to settlement. */
    val exitPrice: Milli,
    val exitFeeCc: Cc,
    val exitReason: ExitReason,
    val pnlCc: Cc,
)

data class BacktestResult(
    val config: AutoConfig,
    val markets: Int,
    val trades: List<BtTrade>,
    val stats: TradeStats,
    val startingCashCc: Cc,
)

/**
 * Replays settled markets minute by minute through the same [RuleEngine] the live bot
 * uses. At each candle close: exits are checked first (sell at the bid), then entries
 * (buy at the ask). Anything still open is settled on Kalshi's official result.
 *
 * Limitations (also shown in the UI): one decision per minute using candle-close
 * quotes, so intra-minute spikes through a stop level are missed and fills assume the
 * top of book had enough size; the cushion uses Coinbase 1-minute closes, not BRTI.
 */
class Backtester(private val fees: FeeModel) {
    private val engine = RuleEngine(fees)

    /**
     * Markets turned into rule-engine snapshots once. The optimizer replays the same
     * markets thousands of times, so it prepares them up front and shares the result.
     */
    class Prepared(markets: List<HistMarket>) {
        val markets: List<HistMarket> = markets.sortedBy { it.closeTs }
        internal val snaps: Array<Array<MarketSnapshot>> = Array(this.markets.size) { i ->
            val m = this.markets[i]
            m.bars.asSequence()
                .takeWhile { it.endTs <= m.closeTs }
                .map { MarketSnapshot(m.ticker, it.endTs, m.closeTs, m.strike, Quote.fromYes(it.yesBid, it.yesAsk), it.btc) }
                .takeWhile { it.secondsLeft > 0 }
                .toList().toTypedArray()
        }
        val size: Int get() = markets.size
    }

    fun run(markets: List<HistMarket>, cfg: AutoConfig, startingCashCc: Cc): BacktestResult =
        run(Prepared(markets), cfg, startingCashCc)

    fun run(p: Prepared, cfg: AutoConfig, startingCashCc: Cc): BacktestResult {
        var cash = startingCashCc
        val trades = ArrayList<BtTrade>()
        val lots = ArrayList<Lot>()
        for ((mi, m) in p.markets.withIndex()) {
            val snaps = p.snaps[mi]
            var entries = 0
            lots.clear()
            // Nothing can happen before the first bar the time rule allows: no position
            // is open yet, so there is nothing to exit either.
            var i = 0
            if (cfg.timeEnabled) while (i < snaps.size && snaps[i].secondsLeft > cfg.maxSecondsLeft) i++
            while (i < snaps.size) {
                val snap = snaps[i++]
                // Exits: evaluated per side on the aggregated position, like the live bot.
                if (lots.isNotEmpty()) for (side in Side.entries) {
                    var n = 0
                    var cost = 0L
                    for (l in lots) if (l.side == side) { n += l.contracts; cost += l.costCc }
                    if (n == 0) continue
                    val d = engine.evaluateExit(OpenPosition(side, n, cost), snap, cfg)
                    if (d is ExitDecision.Sell) {
                        val sideLots = lots.filter { it.side == side }
                        cash += closeLots(sideLots, d.price, d.fee, snap.nowEpochSec, d.reason, m.ticker, trades)
                        lots.removeAll { it.side == side }
                    }
                }
                if (entries >= cfg.maxEntriesPerMarket) continue
                val e = engine.evaluateEntry(snap, cfg, entries, cash, explain = false)
                if (e is EntryDecision.Buy) {
                    cash -= e.totalCost
                    entries++
                    lots += Lot(e.side, e.contracts, e.price, e.fee, snap.nowEpochSec)
                }
            }
            for (lot in lots) {
                val payout = Settlement.payoutCc(lot.side, lot.contracts, m.result)
                cash += payout
                trades += BtTrade(
                    m.ticker, lot.side, lot.contracts, lot.ts, lot.price, lot.fee, m.closeTs,
                    if (lot.side == m.result) 1000 else 0, 0, ExitReason.SETTLED, payout - lot.costCc,
                )
            }
        }
        val closed = trades.map { ClosedTrade(it.exitTs, it.pnlCc, it.contracts, it.entryPrice, it.entryFeeCc) }
        return BacktestResult(cfg, p.size, trades, TradeStats.of(closed, startingCashCc), startingCashCc)
    }

    /** Sells lots together at one price; the single exit fee is split pro rata. Returns proceeds. */
    private fun closeLots(
        lots: List<Lot>, price: Milli, fee: Cc, ts: Long, reason: ExitReason, ticker: String, out: MutableList<BtTrade>,
    ): Cc {
        val fees = Ledger.allocateFee(lots.map { it.contracts }, fee)
        var proceeds = 0L
        lots.forEachIndexed { i, lot ->
            val pnl = Ledger.salePnl(lot.contracts, lot.costCc, price, fees[i])
            proceeds += lot.costCc + pnl
            out += BtTrade(ticker, lot.side, lot.contracts, lot.ts, lot.price, lot.fee, ts, price, fees[i], reason, pnl)
        }
        return proceeds
    }

    private class Lot(val side: Side, val contracts: Int, val price: Milli, val fee: Cc, val ts: Long) {
        val costCc: Cc = Ledger.buyCost(contracts, price, fee)
    }
}

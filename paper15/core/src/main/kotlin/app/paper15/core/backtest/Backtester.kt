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

    fun run(markets: List<HistMarket>, cfg: AutoConfig, startingCashCc: Cc): BacktestResult {
        var cash = startingCashCc
        val trades = ArrayList<BtTrade>()
        for (m in markets.sortedBy { it.closeTs }) {
            var entries = 0
            // Open lots in this market (each entry tracked separately for the trade list).
            val lots = ArrayList<Lot>()
            for (bar in m.bars) {
                if (bar.endTs > m.closeTs) break
                val snap = MarketSnapshot(m.ticker, bar.endTs, m.closeTs, m.strike, Quote.fromYes(bar.yesBid, bar.yesAsk), bar.btc)
                if (snap.secondsLeft <= 0) break
                // Exits: evaluated per side on the aggregated position, like the live bot.
                for (side in Side.entries) {
                    val sideLots = lots.filter { it.side == side }
                    if (sideLots.isEmpty()) continue
                    val pos = OpenPosition(side, sideLots.sumOf { it.contracts }, sideLots.sumOf { it.costCc })
                    val d = engine.evaluateExit(pos, snap.quote, cfg)
                    if (d is ExitDecision.Sell) {
                        cash += closeLots(sideLots, d.price, d.fee, bar.endTs, d.reason, m.ticker, trades)
                        lots.removeAll(sideLots.toSet())
                    }
                }
                val e = engine.evaluateEntry(snap, cfg, entries, cash)
                if (e is EntryDecision.Buy) {
                    cash -= e.totalCost
                    entries++
                    lots += Lot(e.side, e.contracts, e.price, e.fee, bar.endTs)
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
        return BacktestResult(cfg, markets.size, trades, TradeStats.of(closed, startingCashCc), startingCashCc)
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

    private data class Lot(val side: Side, val contracts: Int, val price: Milli, val fee: Cc, val ts: Long) {
        val costCc: Cc get() = Ledger.buyCost(contracts, price, fee)
    }
}

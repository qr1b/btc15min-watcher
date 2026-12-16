package app.paper15.core.backtest

import app.paper15.core.AutoConfig
import app.paper15.core.Cc
import app.paper15.core.EntryDecision
import app.paper15.core.ExitDecision
import app.paper15.core.ExitReason
import app.paper15.core.FeeModel
import app.paper15.core.Ledger
import app.paper15.core.MarketSnapshot
import app.paper15.core.OpenPosition
import app.paper15.core.Quote
import app.paper15.core.RuleEngine
import app.paper15.core.Settlement
import app.paper15.core.Side

/**
 * The plain replay: every bar of every market, the full rule check with reasons, no
 * shortcuts. Slow; it exists so tests and the bench can confirm [Backtester] produces
 * exactly the same trades.
 */
class ReferenceBacktester(fees: FeeModel) {
    private val engine = RuleEngine(fees)

    fun trades(markets: List<HistMarket>, cfg: AutoConfig, startingCashCc: Cc): List<BtTrade> = run(markets, cfg, startingCashCc).first

    /** Trades, and when "stop after a loss" stopped trading (null if it didn't). */
    fun run(markets: List<HistMarket>, cfg: AutoConfig, startingCashCc: Cc): Pair<List<BtTrade>, Long?> {
        var cash = startingCashCc
        val out = ArrayList<BtTrade>()
        var stopped: Long? = null
        for (m in markets.sortedBy { it.closeTs }) {
            var entries = 0
            val lots = ArrayList<BtTrade>() // open lots; exit fields unused until closed
            for (bar in m.bars) {
                if (stopped != null) break
                if (bar.endTs > m.closeTs) break
                val snap = MarketSnapshot(m.ticker, bar.endTs, m.closeTs, m.strike, Quote.fromYes(bar.yesBid, bar.yesAsk), bar.btc)
                if (snap.secondsLeft <= 0) break
                for (side in Side.entries) {
                    val mine = lots.filter { it.side == side }
                    if (mine.isEmpty()) continue
                    val cost = mine.sumOf { Ledger.buyCost(it.contracts, it.entryPrice, it.entryFeeCc) }
                    val d = engine.evaluateExit(OpenPosition(side, mine.sumOf { it.contracts }, cost), snap, cfg)
                    if (d is ExitDecision.Sell) {
                        val fees = Ledger.allocateFee(mine.map { it.contracts }, d.fee)
                        var eventPnl = 0L
                        mine.forEachIndexed { i, l ->
                            val c = Ledger.buyCost(l.contracts, l.entryPrice, l.entryFeeCc)
                            val pnl = Ledger.salePnl(l.contracts, c, d.price, fees[i])
                            cash += c + pnl
                            eventPnl += pnl
                            out += l.copy(exitTs = bar.endTs, exitPrice = d.price, exitFeeCc = fees[i], exitReason = d.reason, pnlCc = pnl)
                        }
                        lots.removeAll(mine.toSet())
                        if (cfg.stopAfterLoss && stopped == null && eventPnl < 0) stopped = bar.endTs
                    }
                }
                if (stopped != null) break
                val e = engine.evaluateEntry(snap, cfg, entries, cash)
                if (e is EntryDecision.Buy) {
                    cash -= e.totalCost
                    entries++
                    lots += BtTrade(m.ticker, e.side, e.contracts, bar.endTs, e.price, e.fee, 0, 0, 0, ExitReason.SETTLED, 0)
                }
            }
            var settledPnl = 0L
            for (l in lots) {
                val payout = Settlement.payoutCc(l.side, l.contracts, m.result)
                cash += payout
                settledPnl += payout - Ledger.buyCost(l.contracts, l.entryPrice, l.entryFeeCc)
                out += l.copy(
                    exitTs = m.closeTs, exitPrice = if (l.side == m.result) 1000 else 0,
                    pnlCc = payout - Ledger.buyCost(l.contracts, l.entryPrice, l.entryFeeCc),
                )
            }
            if (cfg.stopAfterLoss && stopped == null && lots.isNotEmpty() && settledPnl < 0) stopped = m.closeTs
            if (stopped != null) break
        }
        return out to stopped
    }
}

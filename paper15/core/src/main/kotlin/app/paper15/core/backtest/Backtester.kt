package app.paper15.core.backtest

import app.paper15.core.AutoConfig
import app.paper15.core.Cc
import app.paper15.core.ClosedTrade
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
import app.paper15.core.SideMode
import app.paper15.core.StatsAccumulator
import app.paper15.core.PAYOUT_MILLI
import java.util.BitSet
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
    /** With "stop after a loss": when the first losing trade closed; nothing was traded after it. */
    val stoppedAtTs: Long? = null,
)

/**
 * Replays settled markets minute by minute through the same [RuleEngine] the live bot
 * uses. At each candle close: exits are checked first (sell at the bid), then entries
 * (buy at the ask). Anything still open is settled on Kalshi's official result.
 *
 * For speed, the entry rules are evaluated up front into a bit per bar ([signals]); the
 * replay then only visits markets that have a signal, from the first signal on. This
 * gives exactly the same trades as checking every bar, because before the first entry
 * there is no position to exit and cash cannot change.
 *
 * Limitations (also shown in the UI): one decision per minute using candle-close
 * quotes, so intra-minute spikes through a stop level are missed and fills assume the
 * top of book had enough size; the cushion uses Coinbase 1-minute closes, not BRTI.
 */
class Backtester(private val fees: FeeModel) {
    private val engine = RuleEngine(fees)

    /**
     * All markets' bars flattened into primitive arrays, built once and shared by every
     * run (the optimizer replays the same data thousands of times). Bars after the close
     * are dropped. Quotes are normalised exactly as [Quote.fromYes] does, and the side the
     * engine would pick is worked out once per bar for each [SideMode].
     */
    class Prepared(markets: List<HistMarket>) {
        val markets: List<HistMarket> = markets.sortedBy { it.closeTs }
        val size: Int get() = markets.size

        /** Bars of market i are [start[i], start[i + 1]). */
        internal val start = IntArray(this.markets.size + 1)
        internal val barMarket: IntArray
        internal val ts: LongArray
        internal val secLeft: LongArray
        internal val yesBid: IntArray
        internal val yesAsk: IntArray
        internal val btc: DoubleArray
        /** Per SideMode ordinal: 0 = no side, 1 = Up, 2 = Down. */
        internal val side: Array<ByteArray>

        init {
            var n = 0
            this.markets.forEachIndexed { i, m ->
                start[i] = n
                var k = 0
                while (k < m.size && m.ts[k] <= m.closeTs && m.closeTs - m.ts[k] > 0) k++
                n += k
            }
            start[this.markets.size] = n
            barMarket = IntArray(n); ts = LongArray(n); secLeft = LongArray(n)
            yesBid = IntArray(n); yesAsk = IntArray(n); btc = DoubleArray(n)
            side = Array(SideMode.entries.size) { ByteArray(n) }
            val chooser = RuleEngine(FeeModel())
            val modes = SideMode.entries.map { AutoConfig(sideMode = it) }
            this.markets.forEachIndexed { i, m ->
                for (b in start[i] until start[i + 1]) {
                    val k = b - start[i]
                    val q = Quote.fromYes(m.bid[k].takeIf { it >= 0 }, m.ask[k].takeIf { it >= 0 })
                    barMarket[b] = i
                    ts[b] = m.ts[k]
                    secLeft[b] = m.closeTs - m.ts[k]
                    yesBid[b] = q.yesBid ?: HistMarket.NONE
                    yesAsk[b] = q.yesAsk ?: HistMarket.NONE
                    btc[b] = m.btcClose[k]
                    val snap = snapshot(b, m, q)
                    for ((mi, cfg) in modes.withIndex()) {
                        side[mi][b] = when (chooser.chooseSide(snap, cfg)) { Side.UP -> 1; Side.DOWN -> 2; null -> 0 }
                    }
                }
            }
        }

        private fun snapshot(b: Int, m: HistMarket, q: Quote) =
            MarketSnapshot(m.ticker, ts[b], m.closeTs, m.strike, q, btc[b].takeUnless { it.isNaN() })

        /** The side's bid at bar [b], as in [Quote.fromYes]: No bid = $1 - yes ask. */
        internal fun bid(b: Int, s: Side): Int =
            if (s == Side.UP) yesBid[b] else yesAsk[b].let { if (it < 0) HistMarket.NONE else PAYOUT_MILLI - it }

        /** The side's ask at bar [b], as in [Quote.fromYes]: No ask = $1 - yes bid. */
        internal fun ask(b: Int, s: Side): Int =
            if (s == Side.UP) yesAsk[b] else yesBid[b].let { if (it < 0) HistMarket.NONE else PAYOUT_MILLI - it }
    }

    /**
     * Bars where every entry rule passes, ignoring cash and entry count. These depend only
     * on the entry rules, so the optimizer computes them once per entry-rule combination
     * and reuses them for every exit setting.
     */
    fun signals(p: Prepared, cfg: AutoConfig): BitSet {
        val out = BitSet(p.ts.size)
        val sides = p.side[cfg.sideMode.ordinal]
        for (mi in 0 until p.size) {
            val strike = p.markets[mi].strike
            var b = p.start[mi + 1] - 1
            // Walk back from the close: with the time rule on, earlier bars can't pass.
            while (b >= p.start[mi]) {
                if (cfg.timeEnabled && p.secLeft[b] > cfg.maxSecondsLeft) break
                val sc = sides[b].toInt()
                if (sc != 0) {
                    val side = if (sc == 1) Side.UP else Side.DOWN
                    val ask = p.ask(b, side)
                    if (ask >= 0 && engine.entryPasses(side, ask, p.secLeft[b], p.btc[b], strike, cfg)) out.set(b)
                }
                b--
            }
        }
        return out
    }

    fun run(markets: List<HistMarket>, cfg: AutoConfig, startingCashCc: Cc): BacktestResult =
        run(Prepared(markets), cfg, startingCashCc)

    /**
     * [keepTrades] = false (the optimizer): the result has summary stats only, with no
     * trade list or equity curve, computed as the trades happen.
     */
    fun run(p: Prepared, cfg: AutoConfig, startingCashCc: Cc, signals: BitSet = signals(p, cfg), keepTrades: Boolean = true): BacktestResult {
        if (!keepTrades) {
            val acc = StatsAccumulator(keepCurve = false)
            val sink = TradeSink { t -> acc.add(t.exitTs, t.pnlCc, t.contracts, t.entryPrice, t.entryFeeCc) }
            val stopped = replay(p, cfg, startingCashCc, signals, sink)
            // Markets are replayed in close order, so trades close in order; if the data
            // ever had overlapping markets, fall back to the sorted calculation.
            if (acc.inOrder) return BacktestResult(cfg, p.size, emptyList(), acc.build(startingCashCc), startingCashCc, stopped)
        }
        val trades = ArrayList<BtTrade>()
        val stopped = replay(p, cfg, startingCashCc, signals) { trades += it }
        val closed = trades.map { ClosedTrade(it.exitTs, it.pnlCc, it.contracts, it.entryPrice, it.entryFeeCc) }
        return BacktestResult(cfg, p.size, trades, TradeStats.of(closed, startingCashCc), startingCashCc, stopped)
    }

    private fun interface TradeSink {
        fun accept(t: BtTrade)
    }

    /**
     * Returns when trading stopped after a loss, if [AutoConfig.stopAfterLoss] is on. As
     * in the live bot: a losing sale stops exits and entries at once (open positions ride
     * to settlement), and a losing settlement stops everything after that market.
     */
    private fun replay(p: Prepared, cfg: AutoConfig, startingCashCc: Cc, signals: BitSet, out: TradeSink): Long? {
        var cash = startingCashCc
        var stoppedAt: Long? = null
        val lots = ArrayList<Lot>()
        val sides = p.side[cfg.sideMode.ordinal]
        // Only markets with at least one entry signal can trade; jump from one to the next.
        var first = signals.nextSetBit(0)
        while (first >= 0) {
            val mi = p.barMarket[first]
            val m = p.markets[mi]
            val end = p.start[mi + 1]
            var entries = 0
            lots.clear()
            // Nothing happens before the first signal: no position is open yet.
            for (b in first until end) {
                if (stoppedAt != null) break
                // Exits: evaluated per side on the aggregated position, like the live bot.
                if (lots.isNotEmpty()) {
                    for (side in Side.entries) {
                        var n = 0
                        var cost = 0L
                        for (l in lots) if (l.side == side) { n += l.contracts; cost += l.costCc }
                        if (n == 0) continue
                        val d = engine.evaluateExit(OpenPosition(side, n, cost), p.bid(b, side), p.btc[b], m.strike, p.secLeft[b], cfg)
                        if (d is ExitDecision.Sell) {
                            val sold = lots.filter { it.side == side }
                            val proceeds = closeLots(sold, d.price, d.fee, p.ts[b], d.reason, m.ticker, out)
                            cash += proceeds
                            lots.removeAll { it.side == side }
                            if (cfg.stopAfterLoss && stoppedAt == null && proceeds < sold.sumOf { it.costCc }) stoppedAt = p.ts[b]
                        }
                    }
                }
                if (stoppedAt != null) break
                if (entries < cfg.maxEntriesPerMarket && signals[b]) {
                    val side = if (sides[b].toInt() == 1) Side.UP else Side.DOWN
                    val e = engine.buy(side, p.ask(b, side), cfg, cash)
                    if (e != null) {
                        cash -= e.totalCost
                        entries++
                        lots += Lot(e.side, e.contracts, e.price, e.fee, p.ts[b])
                    }
                }
            }
            var settledPnl = 0L
            for (lot in lots) {
                val payout = Settlement.payoutCc(lot.side, lot.contracts, m.result)
                cash += payout
                settledPnl += payout - lot.costCc
                out.accept(
                    BtTrade(
                        m.ticker, lot.side, lot.contracts, lot.ts, lot.price, lot.fee, m.closeTs,
                        if (lot.side == m.result) 1000 else 0, 0, ExitReason.SETTLED, payout - lot.costCc,
                    ),
                )
            }
            if (cfg.stopAfterLoss && stoppedAt == null && lots.isNotEmpty() && settledPnl < 0) stoppedAt = m.closeTs
            if (stoppedAt != null) return stoppedAt
            first = signals.nextSetBit(end)
        }
        return null
    }

    /** Sells lots together at one price; the single exit fee is split pro rata. Returns proceeds. */
    private fun closeLots(
        lots: List<Lot>, price: Milli, fee: Cc, ts: Long, reason: ExitReason, ticker: String, out: TradeSink,
    ): Cc {
        val fees = Ledger.allocateFee(lots.map { it.contracts }, fee)
        var proceeds = 0L
        lots.forEachIndexed { i, lot ->
            val pnl = Ledger.salePnl(lot.contracts, lot.costCc, price, fees[i])
            proceeds += lot.costCc + pnl
            out.accept(BtTrade(ticker, lot.side, lot.contracts, lot.ts, lot.price, lot.fee, ts, price, fees[i], reason, pnl))
        }
        return proceeds
    }

    private class Lot(val side: Side, val contracts: Int, val price: Milli, val fee: Cc, val ts: Long) {
        val costCc: Cc = Ledger.buyCost(contracts, price, fee)
    }
}

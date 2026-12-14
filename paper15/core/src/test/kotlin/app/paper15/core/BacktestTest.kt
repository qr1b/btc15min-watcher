package app.paper15.core

import app.paper15.core.backtest.Axis
import app.paper15.core.backtest.Backtester
import app.paper15.core.backtest.HistBar
import app.paper15.core.backtest.HistMarket
import app.paper15.core.backtest.Optimizer
import app.paper15.core.backtest.OptimizerSpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BacktestTest {
    private val fees = FeeModel()
    private val bt = Backtester(fees)
    private val start = 1_000 * CC_PER_DOLLAR
    private val cfg = AutoConfig(
        oddsMin = 850, oddsMax = 900, maxSecondsLeft = 240, cushionUsd = 40.0,
        sizeMode = SizeMode.CONTRACTS, sizeContracts = 100,
        stopLossEnabled = false,
    )

    /** 15 bars; yes bid/ask per minute given as (bid, ask), BTC per minute. */
    private fun market(id: Int, strike: Double, result: Side, quotes: List<Pair<Int, Int>>, btc: List<Double>): HistMarket {
        val open = 1_000_000L + id * 900L
        val bars = quotes.indices.map { i -> HistBar(open + 60L * (i + 1), quotes[i].first, quotes[i].second, btc[i]) }
        return HistMarket("M$id", open, open + 900, strike, result, bars)
    }

    private fun flat(n: Int, q: Pair<Int, Int>) = List(n) { q }

    // Up favourite, enters at minute 11 (4:00 left) at 87c with BTC +50, wins.
    private val win = market(
        0, 100_000.0, Side.UP,
        flat(10, 600 to 610) + listOf(860 to 870) + flat(4, 950 to 960),
        List(15) { 100_050.0 },
    )

    // Up favourite at 88c, then collapses to 40c bid, settles Down.
    private val lose = market(
        1, 100_000.0, Side.DOWN,
        flat(10, 600 to 610) + listOf(870 to 880, 700 to 710, 400 to 410, 300 to 310, 100 to 110),
        List(15) { 100_045.0 },
    )

    // Odds are in range but cushion is only $10 -> no trade.
    private val skip = market(
        2, 100_000.0, Side.UP,
        flat(10, 600 to 610) + flat(5, 860 to 870),
        List(15) { 100_010.0 },
    )

    @Test fun `replay enters at the ask and settles on the official result`() {
        val r = bt.run(listOf(win), cfg, start)
        assertEquals(1, r.trades.size)
        val t = r.trades[0]
        assertEquals(870, t.entryPrice)
        assertEquals(1_000_000L + 660, t.entryTs) // 11th bar: 240 s before close
        assertEquals(ExitReason.SETTLED, t.exitReason)
        assertEquals(100 * CC_PER_DOLLAR - (87 * CC_PER_DOLLAR + fees.buyFee(100, 870)), t.pnlCc)
    }

    @Test fun `without a stop the losing trade rides to zero`() {
        val r = bt.run(listOf(lose), cfg, start)
        assertEquals(1, r.trades.size)
        assertEquals(-(88 * CC_PER_DOLLAR + fees.buyFee(100, 880)), r.trades[0].pnlCc)
    }

    @Test fun `stop loss sells at the bid on the first bar past the limit`() {
        val r = bt.run(listOf(lose), cfg.copy(stopLossEnabled = true, stopLossCc = 20 * CC_PER_DOLLAR), start)
        val t = r.trades.single()
        assertEquals(ExitReason.STOP_LOSS, t.exitReason)
        // At bid 70c: 70 - 1.47 - 88.739 = -20.209 -> triggers at the first post-entry bar
        assertEquals(700, t.exitPrice)
        val cost = 88 * CC_PER_DOLLAR + fees.buyFee(100, 880)
        assertEquals(70 * CC_PER_DOLLAR - fees.sellFee(100, 700) - cost, t.pnlCc)
    }

    @Test fun `cushion filter skips trades and stats aggregate across markets`() {
        val r = bt.run(listOf(win, lose, skip), cfg, start)
        assertEquals(3, r.markets)
        assertEquals(2, r.trades.size)
        assertEquals(1, r.stats.wins)
        assertEquals(0.5, r.stats.winRate, 1e-9)
        assertEquals(r.trades.sumOf { it.pnlCc }, r.stats.netCc)
        // drawdown is the full loss after the win
        assertEquals(-r.trades[1].pnlCc, r.stats.maxDrawdownCc)
        // break-even = avg entry + fee per contract
        assertEquals((0.875 + (fees.buyFee(100, 870) + fees.buyFee(100, 880)) / 200.0 / CC_PER_DOLLAR), r.stats.breakEvenWinRate, 1e-9)
    }

    @Test fun `optimizer ranks by net profit and flags thin samples`() = runBlocking {
        val spec = OptimizerSpec(
            oddsMinPct = Axis(85.0, 85.0, 1.0), oddsMaxPct = Axis(90.0, 90.0, 1.0),
            minutesLeft = Axis(4.0, 4.0, 1.0), cushionUsd = Axis(40.0, 40.0, 1.0),
            stopLossUsd = Axis(20.0, 20.0, 1.0), includeNoStop = true, searchGap = false, holdout = 0.0,
        )
        var progress = 0
        val rows = Optimizer(fees).run(listOf(win, lose, skip), spec, cfg, start) { d, _ -> progress = d }
        assertEquals(2, rows.size)
        assertEquals(2, progress)
        assertTrue(rows[0].result.stats.netCc >= rows[1].result.stats.netCc)
        assertTrue(rows[0].result.config.stopLossEnabled) // stop saves money on the loser
        assertTrue(rows.none { it.reliable })
    }

    @Test fun `gap exit in replay sells when BTC comes back toward the strike`() {
        // Enters at bar 11 with BTC +50; at bar 12 BTC is only +5 above -> gap exit at the 70c bid.
        val m = market(
            3, 100_000.0, Side.DOWN,
            flat(10, 600 to 610) + listOf(870 to 880, 700 to 710, 400 to 410, 300 to 310, 100 to 110),
            List(11) { 100_050.0 } + listOf(100_005.0, 99_990.0, 99_980.0, 99_970.0),
        )
        val r = bt.run(listOf(m), cfg.copy(gapEnabled = true, gapUsd = 10.0), start)
        val t = r.trades.single()
        assertEquals(ExitReason.GAP, t.exitReason)
        assertEquals(700, t.exitPrice)
    }

    @Test fun `holdout splits chronologically and scores both parts`() = runBlocking {
        val ms = (0 until 10).map { i -> if (i % 2 == 0) win.copy(ticker = "W$i", openTs = i * 900L, closeTs = i * 900L + 900, bars = win.bars.map { it.copy(endTs = i * 900L + (it.endTs - win.openTs)) }) else skip.copy(ticker = "S$i", openTs = i * 900L, closeTs = i * 900L + 900, bars = skip.bars.map { it.copy(endTs = i * 900L + (it.endTs - skip.openTs)) }) }
        val split = Optimizer.split(ms.shuffled(), 0.3)
        assertEquals(7, split.train.size)
        assertEquals(3, split.test.size)
        assertTrue(split.train.maxOf { it.closeTs } < split.test.minOf { it.closeTs })
        val spec = OptimizerSpec(
            oddsMinPct = Axis(85.0, 85.0, 1.0), oddsMaxPct = Axis(90.0, 90.0, 1.0), minutesLeft = Axis(4.0, 4.0, 1.0),
            cushionUsd = Axis(40.0, 40.0, 1.0), stopLossUsd = Axis(20.0, 20.0, 1.0), includeNoStop = false,
            searchGap = true, gapUsd = Axis(0.0, 10.0, 10.0), includeNoGap = true, holdout = 0.3,
        )
        val rows = Optimizer(fees).run(ms, spec, cfg, start)
        assertEquals(3, rows.size) // gap 0, gap 10, no gap
        val row = rows.first()
        assertEquals(4, row.result.stats.trades) // W0 W2 W4 W6 in train
        assertEquals(1, row.test!!.stats.trades) // W8 in test
        assertEquals(null, Optimizer(fees).run(ms, spec.copy(holdout = 0.0), cfg, start).first().test)
    }

    @Test fun `quote from candles derives No as one minus Yes`() {
        val q = Quote.fromYes(860, 870)
        assertEquals(140, q.noAsk) // 1 - yes bid
        assertEquals(130, q.noBid) // 1 - yes ask
        assertEquals(null, Quote.fromYes(0, 1000).yesBid)
    }
}

class HistoryLoaderCacheTest {
    @Test fun `second load of the same range makes no network calls`() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val http = app.paper15.core.net.Http()
        val cache = app.paper15.core.backtest.MemoryHistoryCache()
        val now = System.currentTimeMillis() / 1000
        cache.setCoveredRange((now - 86_400)..(now - 120))
        val loader = app.paper15.core.backtest.HistoryLoader(
            object : app.paper15.core.net.KalshiApi(http, "http://127.0.0.1:9") {
                override suspend fun settledMarkets(minCloseTs: Long, maxCloseTs: Long, series: String) = emptyList<app.paper15.core.net.KMarket>().also { calls++ }
            },
            app.paper15.core.net.CoinbaseApi(http, "http://127.0.0.1:9"),
            cache,
        )
        loader.load(now - 86_400, now)
        assertEquals(0, calls)
        loader.load(now - 2 * 86_400, now)
        assertEquals(1, calls)
    }
}

class CandleBatchTest {
    @Test fun `batches respect Kalshi's 10k candle cap`() {
        val ms = (0 until 672).map { i ->
            app.paper15.core.backtest.CachedMarket("M$i", i * 900L, i * 900L + 900, 1.0, Side.UP, false)
        }
        val b = app.paper15.core.backtest.HistoryLoader.batchForCandles(ms)
        assertEquals(672, b.sumOf { it.size })
        for (c in b) {
            val minutes = (c.maxOf { it.closeTs } - c.minOf { it.openTs } + 120) / 60 + 1
            assertTrue(c.size * minutes <= 10_000)
        }
        assertTrue("expected ~30 batches for 7 days, got ${b.size}", b.size < 40)
    }
}

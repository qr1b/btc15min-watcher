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

    /** [m] moved to market slot [i] (15 minutes apart). */
    private fun at(i: Int, m: HistMarket) = m.copy(
        ticker = "${m.ticker}@$i", openTs = 1_000_000L + i * 900L, closeTs = 1_000_000L + i * 900L + 900,
        bars = m.bars.map { it.copy(endTs = 1_000_000L + i * 900L + (it.endTs - m.openTs)) },
    )

    @Test fun `stop after a loss ends the backtest at the first losing settlement`() {
        val ms = listOf(at(0, win), at(1, lose), at(2, win), at(3, win))
        val all = bt.run(ms, cfg, start)
        assertEquals(4, all.trades.size)
        assertEquals(null, all.stoppedAtTs)
        val r = bt.run(ms, cfg.copy(stopAfterLoss = true), start)
        assertEquals(2, r.trades.size) // the win, then the loss; nothing after
        assertEquals(ms[1].closeTs, r.stoppedAtTs)
        assertTrue(r.trades.last().pnlCc < 0)
    }

    @Test fun `a losing stop-loss sale stops it at that minute`() {
        val ms = listOf(at(0, lose), at(1, win))
        val r = bt.run(ms, cfg.copy(stopAfterLoss = true, stopLossEnabled = true, stopLossCc = 20 * CC_PER_DOLLAR), start)
        val t = r.trades.single()
        assertEquals(ExitReason.STOP_LOSS, t.exitReason)
        assertEquals(t.exitTs, r.stoppedAtTs)
    }

    @Test fun `the optimizer ignores stop after a loss`() = runBlocking {
        val ms = listOf(at(0, win), at(1, lose), at(2, win), at(3, win))
        val spec = OptimizerSpec(
            oddsMinPct = Axis(85.0, 85.0, 1.0), oddsMaxPct = Axis(90.0, 90.0, 1.0), minutesLeft = Axis(4.0, 4.0, 1.0),
            cushionUsd = Axis(40.0, 40.0, 1.0), searchStop = false, searchGap = false, holdout = 0.0,
        )
        val row = Optimizer(fees).run(ms, spec, cfg.copy(stopAfterLoss = true), start).single()
        assertEquals(4, row.result.stats.trades)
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
                override suspend fun historicalCutoff() = 0L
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

class ArchiveLoadTest {
    /** Markets every 15 min; the cutoff falls in the middle, so both endpoints are used. */
    @Test fun `loads archived markets one by one and recent ones in batches`() = kotlinx.coroutines.runBlocking {
        val http = app.paper15.core.net.Http()
        val t0 = 1_780_000_200L
        fun mk(i: Int) = app.paper15.core.net.KMarket(
            "M$i", "", "finalized", t0 + i * 900L, t0 + i * 900L + 900, 100.0, if (i % 2 == 0) Side.UP else Side.DOWN,
            "", "", null, null, null,
        )
        val all = (0 until 200).map(::mk)
        val cut = all[100].closeTs + 7 * 3600 // markets 0..~92 archived, the rest recent
        fun bars(m: app.paper15.core.net.KMarket) = (1..15).map { k -> app.paper15.core.net.KCandle(m.openTs + 60L * k, 400 + k, 420 + k) }
        val archivedCalls = java.util.concurrent.atomic.AtomicInteger()
        val batchCalls = java.util.concurrent.atomic.AtomicInteger()
        val api = object : app.paper15.core.net.KalshiApi(http, "http://127.0.0.1:9") {
            override suspend fun historicalCutoff() = cut
            override suspend fun historicalMarkets(minCloseTs: Long, maxCloseTs: Long, series: String, onPage: (Int) -> Unit) =
                all.filter { it.closeTs < cut && it.closeTs in minCloseTs..maxCloseTs }
            override suspend fun settledMarkets(minCloseTs: Long, maxCloseTs: Long, series: String) =
                all.filter { it.closeTs >= cut - 3 * 3600 && it.closeTs in minCloseTs..maxCloseTs }
            override suspend fun historicalCandles(ticker: String, startTs: Long, endTs: Long) =
                all.first { it.ticker == ticker }.also { archivedCalls.incrementAndGet() }.let(::bars)
            override suspend fun candles(tickers: List<String>, startTs: Long, endTs: Long) =
                tickers.associateWith { t -> bars(all.first { it.ticker == t }) }.also { batchCalls.incrementAndGet() }
        }
        val cache = app.paper15.core.backtest.MemoryHistoryCache()
        val loader = app.paper15.core.backtest.HistoryLoader(api, app.paper15.core.net.CoinbaseApi(http, "http://127.0.0.1:9"), cache)
        val ms = loader.load(all.first().closeTs, all.last().closeTs)
        assertEquals(200, ms.size)
        assertEquals(listOf(415, 435), ms[150].bars.last().let { listOf(it.yesBid, it.yesAsk) })
        val archived = all.count { it.closeTs < cut - app.paper15.core.backtest.HistoryLoader.CUTOFF_OVERLAP_SEC }
        assertEquals(archived, archivedCalls.get())
        assertTrue(batchCalls.get() in 1..10)
        // Everything is cached now: a second load makes no candle calls.
        loader.load(all.first().closeTs, all.last().closeTs)
        assertEquals(archived, archivedCalls.get())
    }

    @Test fun `archive candle prices are dollar strings`() {
        val a = kotlinx.serialization.json.Json.parseToJsonElement(
            """[{"end_period_ts":1768495560,"yes_ask":{"close":"0.4500"},"yes_bid":{"close":"0.4200"}},
               {"end_period_ts":1768495620,"yes_ask":{"close":45},"yes_bid":{"close_dollars":"0.4310"}}]""",
        ) as kotlinx.serialization.json.JsonArray
        val c = app.paper15.core.net.KalshiApi.parseCandles(a)
        assertEquals(420, c[0].yesBid); assertEquals(450, c[0].yesAsk)
        assertEquals(431, c[1].yesBid); assertEquals(450, c[1].yesAsk)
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

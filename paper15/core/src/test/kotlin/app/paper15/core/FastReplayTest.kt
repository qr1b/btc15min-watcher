package app.paper15.core

import app.paper15.core.backtest.Axis
import app.paper15.core.backtest.Backtester
import app.paper15.core.backtest.HistBar
import app.paper15.core.backtest.HistMarket
import app.paper15.core.backtest.OptimizerSpec
import app.paper15.core.backtest.ReferenceBacktester
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The fast replay (flat arrays, precomputed entry signals) must match the plain one trade for trade. */
class FastReplayTest {
    private val fees = FeeModel()

    /** Random walks of price and odds, with gaps in quotes and BTC, so every rule and exit fires. */
    private fun randomMarkets(rnd: Random, n: Int): List<HistMarket> = List(n) { i ->
        val open = 1_700_000_000L + i * 900L
        val strike = 90_000.0 + rnd.nextDouble(-500.0, 500.0)
        var btc = strike + rnd.nextDouble(-60.0, 60.0)
        var p = rnd.nextInt(300, 700)
        val bars = (1..15).map { k ->
            btc += rnd.nextDouble(-25.0, 25.0)
            p = (p + rnd.nextInt(-120, 121)).coerceIn(5, 995)
            val spread = rnd.nextInt(5, 30)
            HistBar(
                open + 60L * k,
                if (rnd.nextInt(20) == 0) null else (p - spread / 2).coerceAtLeast(0),
                if (rnd.nextInt(20) == 0) null else (p + spread / 2).coerceAtMost(1000),
                if (rnd.nextInt(15) == 0) null else btc,
            )
        }
        HistMarket("R$i", open, open + 900, strike, if (btc >= strike) Side.UP else Side.DOWN, bars)
    }

    @Test fun `fast replay matches the plain replay across a grid`() {
        val rnd = Random(42)
        val ms = randomMarkets(rnd, 400)
        val bt = Backtester(fees)
        val ref = ReferenceBacktester(fees)
        val p = Backtester.Prepared(ms)
        val spec = OptimizerSpec(
            oddsMinPct = Axis(50.0, 80.0, 15.0), oddsMaxPct = Axis(70.0, 99.0, 14.5),
            minutesLeft = Axis(3.0, 15.0, 12.0), cushionUsd = Axis(0.0, 40.0, 40.0),
            stopLossUsd = Axis(5.0, 15.0, 10.0), gapUsd = Axis(0.0, 10.0, 10.0),
        )
        val bases = listOf(
            AutoConfig(sizeDollarsCc = 50 * CC_PER_DOLLAR),
            AutoConfig(sizeDollarsCc = 400 * CC_PER_DOLLAR, maxEntriesPerMarket = 3, sideMode = SideMode.UP_ONLY, takeProfitEnabled = true, takeProfitCc = 8 * CC_PER_DOLLAR),
            AutoConfig(sizeMode = SizeMode.CONTRACTS, sizeContracts = 300, maxEntriesPerMarket = 2, sideMode = SideMode.DOWN_ONLY, cushionEnabled = false),
        )
        // Take profit and last-minute exits are searched too, on a smaller grid.
        val exitSpec = spec.copy(
            stopLossUsd = Axis(10.0, 10.0, 1.0), searchGap = false,
            searchTakeProfit = true, takeProfitUsd = Axis(3.0, 9.0, 6.0),
            searchLateExit = true, lateExitUsd = Axis(0.0, 15.0, 15.0), lateExitMinutes = Axis(1.0, 3.0, 2.0),
        )
        var traded = 0
        var lateExits = 0
        var targets = 0
        val configs = bases.flatMap { spec.grid(it) + it.copy(timeEnabled = false, oddsEnabled = false) } + exitSpec.grid(bases[0])
        // Stop after a loss: the fast replay must stop on the same trade, at the same time.
        val stopping = spec.grid(bases[0]).take(60).map { it.copy(stopAfterLoss = true) } +
            exitSpec.grid(bases[1]).take(60).map { it.copy(stopAfterLoss = true) }
        var stops = 0
        for (cfg in stopping) {
            val (slow, stoppedAt) = ref.run(ms, cfg, 300 * CC_PER_DOLLAR)
            val fast = bt.run(p, cfg, 300 * CC_PER_DOLLAR)
            assertEquals("config $cfg", slow, fast.trades)
            assertEquals("config $cfg", stoppedAt, fast.stoppedAtTs)
            assertEquals(stoppedAt, bt.run(p, cfg, 300 * CC_PER_DOLLAR, keepTrades = false).stoppedAtTs)
            if (stoppedAt != null) stops++
        }
        assertTrue("stops: $stops", stops > 60)
        assertTrue(configs.count { it.lateExitEnabled } > 100 && configs.count { it.takeProfitEnabled } > 100)
        for (cfg in configs) {
            val start = 300 * CC_PER_DOLLAR // small bankroll so "not enough cash" happens too
            val fast = bt.run(p, cfg, start).trades
            val slow = ref.trades(ms, cfg, start)
            assertEquals("config $cfg", slow, fast)
            lateExits += fast.count { it.exitReason == ExitReason.LATE }
            targets += fast.count { it.exitReason == ExitReason.TAKE_PROFIT }
            val full = bt.run(p, cfg, start).stats
            assertEquals("stats $cfg", full.copy(curve = emptyList()), bt.run(p, cfg, start, keepTrades = false).stats)
            traded += fast.size
        }
        assertTrue(traded > 1000)
        assertTrue("late exits fired: $lateExits", lateExits > 50)
        assertTrue("take profits fired: $targets", targets > 50)
    }
}

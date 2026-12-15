package app.paper15.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleEngineTest {
    private val fees = FeeModel()
    private val engine = RuleEngine(fees)
    private val allOff = AutoConfig(
        oddsEnabled = false, timeEnabled = false, cushionEnabled = false,
        stopLossEnabled = false, takeProfitEnabled = false,
        sizeMode = SizeMode.CONTRACTS, sizeContracts = 10,
    )
    private val cash = 1_000 * CC_PER_DOLLAR

    private fun snap(yesBid: Int, yesAsk: Int, secondsLeft: Long = 200, btc: Double? = 100_050.0, strike: Double = 100_000.0) =
        MarketSnapshot("T", 1_000, 1_000 + secondsLeft, strike, Quote.fromYes(yesBid, yesAsk), btc)

    private fun buy(d: EntryDecision) = d as? EntryDecision.Buy

    private fun at(q: Quote, btc: Double? = null) = MarketSnapshot("T", 0, 100, 100_000.0, q, btc)

    @Test fun `all rules off buys the favourite at the ask`() {
        val d = buy(engine.evaluateEntry(snap(860, 870), allOff, 0, cash))!!
        assertEquals(Side.UP, d.side)
        assertEquals(870, d.price)
        assertEquals(10, d.contracts)
        val dn = buy(engine.evaluateEntry(snap(120, 130), allOff, 0, cash))!!
        assertEquals(Side.DOWN, dn.side)
        assertEquals(880, dn.price) // no ask = 1 - yes bid
    }

    @Test fun `odds rule bounds the ask inclusive`() {
        val c = allOff.copy(oddsEnabled = true, oddsMin = 850, oddsMax = 900)
        assertTrue(engine.evaluateEntry(snap(830, 840), c, 0, cash) is EntryDecision.Wait)
        assertTrue(engine.evaluateEntry(snap(840, 850), c, 0, cash) is EntryDecision.Buy)
        assertTrue(engine.evaluateEntry(snap(890, 900), c, 0, cash) is EntryDecision.Buy)
        assertTrue(engine.evaluateEntry(snap(900, 910), c, 0, cash) is EntryDecision.Wait)
    }

    @Test fun `time rule waits until time left is at most the limit`() {
        val c = allOff.copy(timeEnabled = true, maxSecondsLeft = 240)
        assertTrue(engine.evaluateEntry(snap(860, 870, secondsLeft = 241), c, 0, cash) is EntryDecision.Wait)
        assertTrue(engine.evaluateEntry(snap(860, 870, secondsLeft = 240), c, 0, cash) is EntryDecision.Buy)
        assertTrue(engine.evaluateEntry(snap(860, 870, secondsLeft = 0), c, 0, cash) is EntryDecision.Wait)
    }

    @Test fun `cushion rule needs BTC far enough past the strike on the bought side`() {
        val c = allOff.copy(cushionEnabled = true, cushionUsd = 40.0)
        assertTrue(engine.evaluateEntry(snap(860, 870, btc = 100_039.99), c, 0, cash) is EntryDecision.Wait)
        assertTrue(engine.evaluateEntry(snap(860, 870, btc = 100_040.0), c, 0, cash) is EntryDecision.Buy)
        // Down side: BTC must be <= strike - 40
        assertTrue(engine.evaluateEntry(snap(120, 130, btc = 99_970.0), c, 0, cash) is EntryDecision.Wait)
        assertTrue(engine.evaluateEntry(snap(120, 130, btc = 99_960.0), c, 0, cash) is EntryDecision.Buy)
        assertTrue(engine.evaluateEntry(snap(860, 870, btc = null), c, 0, cash) is EntryDecision.Wait)
    }

    @Test fun `side modes and max entries`() {
        val up = allOff.copy(sideMode = SideMode.UP_ONLY)
        assertEquals(Side.UP, buy(engine.evaluateEntry(snap(120, 130), up, 0, cash))!!.side)
        val down = allOff.copy(sideMode = SideMode.DOWN_ONLY)
        assertEquals(Side.DOWN, buy(engine.evaluateEntry(snap(860, 870), down, 0, cash))!!.side)
        assertTrue(engine.evaluateEntry(snap(860, 870), allOff.copy(maxEntriesPerMarket = 2), 2, cash) is EntryDecision.Wait)
    }

    @Test fun `dollar sizing includes the fee`() {
        val c = allOff.copy(sizeMode = SizeMode.DOLLARS, sizeDollarsCc = 50 * CC_PER_DOLLAR)
        val b = buy(engine.evaluateEntry(snap(860, 870), c, 0, cash))!!
        // 57 @ 87c = 49.59 + fee 0.4513 = 50.0413 > 50 -> 56 contracts
        assertEquals(56, b.contracts)
        assertTrue(b.totalCost <= 50 * CC_PER_DOLLAR)
        assertTrue(57L * 870 * CC_PER_MILLI + fees.buyFee(57, 870) > 50 * CC_PER_DOLLAR)
        // capped by cash
        assertEquals(0, engine.size(c, 870, 50))
    }

    @Test fun `stop loss triggers when loss after exit fee reaches the limit`() {
        val c = allOff.copy(stopLossEnabled = true, stopLossCc = 20 * CC_PER_DOLLAR)
        val cost = 100L * 870 * CC_PER_MILLI + fees.buyFee(100, 870) // $87.7917
        val pos = OpenPosition(Side.UP, 100, cost)
        // bid 68c: 68 - fee(100@68)=1.5232 -> 66.4768 - 87.7917 = -21.3149 -> sell
        val d = engine.evaluateExit(pos, at(Quote.fromYes(680, 700)), c)
        assertTrue(d is ExitDecision.Sell && d.reason == ExitReason.STOP_LOSS && d.price == 680)
        // bid 70c: 70 - 1.47 - 87.7917 = -19.2617 -> hold
        assertEquals(ExitDecision.Hold, engine.evaluateExit(pos, at(Quote.fromYes(700, 710)), c))
        // rule off -> hold even on a big loss
        assertEquals(ExitDecision.Hold, engine.evaluateExit(pos, at(Quote.fromYes(100, 110)), allOff))
        // no bid -> cannot sell
        assertEquals(ExitDecision.Hold, engine.evaluateExit(pos, at(Quote.fromYes(null, 710)), c))
    }

    @Test fun `stop loss on a Down position marks at the no bid`() {
        val c = allOff.copy(stopLossEnabled = true, stopLossCc = 5 * CC_PER_DOLLAR)
        val pos = OpenPosition(Side.DOWN, 50, 50L * 880 * CC_PER_MILLI + fees.buyFee(50, 880))
        // yes ask 25c -> no bid 75c: 37.5 - fee - 44.37 < -5
        val d = engine.evaluateExit(pos, at(Quote.fromYes(240, 250)), c)
        assertTrue(d is ExitDecision.Sell && d.price == 750)
    }

    @Test fun `take profit triggers at the gain`() {
        val c = allOff.copy(takeProfitEnabled = true, takeProfitCc = 5 * CC_PER_DOLLAR)
        val pos = OpenPosition(Side.UP, 100, 100L * 870 * CC_PER_MILLI + fees.buyFee(100, 870))
        // bid 94c: 94 - 0.3948 - 87.7917 = 5.8135 -> sell
        val d = engine.evaluateExit(pos, at(Quote.fromYes(940, 950)), c)
        assertTrue(d is ExitDecision.Sell && d.reason == ExitReason.TAKE_PROFIT)
        assertEquals(ExitDecision.Hold, engine.evaluateExit(pos, at(Quote.fromYes(920, 930)), c))
    }
}

class ChecklistTest {
    @Test fun `checklist mirrors the entry decision`() {
        val engine = RuleEngine(FeeModel())
        val cfg = AutoConfig(cushionUsd = 40.0)
        val s = MarketSnapshot("T", 0, 200, 100_000.0, Quote.fromYes(860, 870), 100_050.0)
        val c = engine.checklist(s, cfg)
        assertEquals(listOf("Odds", "Time", "Cushion"), c.checks.map { it.name })
        assertTrue(c.allPass)
        assertTrue(engine.evaluateEntry(s, cfg, 0, 1_000 * CC_PER_DOLLAR) is EntryDecision.Buy)
        val late = s.copy(closeEpochSec = 600)
        val c2 = engine.checklist(late, cfg)
        assertEquals(listOf(true, false, true), c2.checks.map { it.ok })
        assertTrue(engine.evaluateEntry(late, cfg, 0, 1_000 * CC_PER_DOLLAR) is EntryDecision.Wait)
        assertEquals(1, engine.checklist(s, cfg.copy(oddsEnabled = false, timeEnabled = false)).checks.size)
    }
}

class GapExitTest {
    private val fees = FeeModel()
    private val engine = RuleEngine(fees)
    private val cfg = AutoConfig(stopLossEnabled = false, gapEnabled = true, gapUsd = 10.0)
    private fun at(btc: Double?, yesBid: Int = 800, yesAsk: Int = 810) =
        MarketSnapshot("T", 0, 100, 100_000.0, Quote.fromYes(yesBid, yesAsk), btc)

    private val up = OpenPosition(Side.UP, 50, 50L * 870 * CC_PER_MILLI + fees.buyFee(50, 870))
    private val down = OpenPosition(Side.DOWN, 50, 50L * 870 * CC_PER_MILLI + fees.buyFee(50, 870))

    @Test fun `up position exits when BTC falls back within the gap`() {
        assertEquals(ExitDecision.Hold, engine.evaluateExit(up, at(100_010.01), cfg))
        val d = engine.evaluateExit(up, at(100_010.0), cfg)
        assertTrue(d is ExitDecision.Sell && d.reason == ExitReason.GAP && d.price == 800)
        assertTrue(engine.evaluateExit(up, at(99_950.0), cfg) is ExitDecision.Sell) // crossed the line
    }

    @Test fun `down position mirrors it below the strike`() {
        assertEquals(ExitDecision.Hold, engine.evaluateExit(down, at(99_980.0, 180, 190), cfg))
        val d = engine.evaluateExit(down, at(99_995.0, 180, 190), cfg)
        assertTrue(d is ExitDecision.Sell && d.reason == ExitReason.GAP && d.price == 810) // no bid = 1 - yes ask (19c)
    }

    @Test fun `zero gap sells only on a cross, and off or no BTC holds`() {
        val zero = cfg.copy(gapUsd = 0.0)
        assertEquals(ExitDecision.Hold, engine.evaluateExit(up, at(100_000.5), zero))
        assertTrue(engine.evaluateExit(up, at(100_000.0), zero) is ExitDecision.Sell)
        assertEquals(ExitDecision.Hold, engine.evaluateExit(up, at(99_000.0), cfg.copy(gapEnabled = false)))
        assertEquals(ExitDecision.Hold, engine.evaluateExit(up, at(null), cfg))
    }

    @Test fun `stop loss is checked before the gap`() {
        val both = cfg.copy(stopLossEnabled = true, stopLossCc = 5 * CC_PER_DOLLAR)
        val d = engine.evaluateExit(up, at(99_990.0, 500, 510), both)
        assertTrue(d is ExitDecision.Sell && d.reason == ExitReason.STOP_LOSS)
    }
}

class LateExitTest {
    private val fees = FeeModel()
    private val engine = RuleEngine(fees)
    private val cfg = AutoConfig(stopLossEnabled = false, lateExitEnabled = true, lateExitUsd = 10.0, lateExitSecondsLeft = 60)

    /** Strike $100,000; [left] seconds to the close. */
    private fun at(btc: Double?, left: Long) =
        MarketSnapshot("T", 1_000 - left, 1_000, 100_000.0, Quote.fromYes(300, 310), btc)

    private val up = OpenPosition(Side.UP, 50, 50L * 870 * CC_PER_MILLI + fees.buyFee(50, 870))
    private val down = OpenPosition(Side.DOWN, 50, 50L * 870 * CC_PER_MILLI + fees.buyFee(50, 870))

    @Test fun `sells Up with a minute left when BTC is $10 or more below the price to beat`() {
        val d = engine.evaluateExit(up, at(99_990.0, 60), cfg)
        assertTrue(d is ExitDecision.Sell && d.reason == ExitReason.LATE && d.price == 300)
        assertEquals(ExitDecision.Hold, engine.evaluateExit(up, at(99_990.01, 60), cfg)) // only $9.99 past
        assertEquals(ExitDecision.Hold, engine.evaluateExit(up, at(99_900.0, 61), cfg)) // too early
        assertEquals(ExitDecision.Hold, engine.evaluateExit(up, at(null, 30), cfg)) // no BTC price
        assertEquals(ExitDecision.Hold, engine.evaluateExit(up, at(99_900.0, 30), cfg.copy(lateExitEnabled = false)))
    }

    @Test fun `Down mirrors it above the price to beat, and $0 sells on the losing side at all`() {
        assertTrue(engine.evaluateExit(down, at(100_010.0, 45), cfg) is ExitDecision.Sell)
        assertEquals(ExitDecision.Hold, engine.evaluateExit(down, at(100_005.0, 45), cfg))
        assertTrue(engine.evaluateExit(down, at(100_000.5, 45), cfg.copy(lateExitUsd = 0.0)) is ExitDecision.Sell)
        assertEquals(ExitDecision.Hold, engine.evaluateExit(down, at(99_999.5, 45), cfg.copy(lateExitUsd = 0.0)))
    }

    @Test fun `optimizer grid adds take profit and last-minute exit when searched`() {
        val one = app.paper15.core.backtest.Axis(1.0, 1.0, 1.0)
        val spec = app.paper15.core.backtest.OptimizerSpec(
            oddsMinPct = app.paper15.core.backtest.Axis(80.0, 80.0, 1.0), oddsMaxPct = app.paper15.core.backtest.Axis(90.0, 90.0, 1.0),
            minutesLeft = one, cushionUsd = app.paper15.core.backtest.Axis(0.0, 0.0, 1.0),
            includeNoStop = true, stopLossUsd = app.paper15.core.backtest.Axis(10.0, 10.0, 1.0), searchGap = false,
            searchTakeProfit = true, takeProfitUsd = app.paper15.core.backtest.Axis(5.0, 7.5, 2.5),
            searchLateExit = true, lateExitUsd = app.paper15.core.backtest.Axis(0.0, 10.0, 10.0), lateExitMinutes = app.paper15.core.backtest.Axis(1.0, 2.0, 1.0),
        )
        val g = spec.grid(AutoConfig())
        assertEquals(2 * 3 * 5, g.size) // stop x (2 targets + none) x (2 x 2 late + none)
        assertTrue(g.any { it.takeProfitEnabled && it.takeProfitCc == 75_000L })
        assertTrue(g.any { it.lateExitEnabled && it.lateExitUsd == 10.0 && it.lateExitSecondsLeft == 120 })
        assertEquals(2, spec.copy(searchTakeProfit = false, searchLateExit = false).grid(AutoConfig()).size)
        assertTrue(spec.copy(searchTakeProfit = false, searchLateExit = false).grid(AutoConfig()).none { it.takeProfitEnabled || it.lateExitEnabled })
    }
}

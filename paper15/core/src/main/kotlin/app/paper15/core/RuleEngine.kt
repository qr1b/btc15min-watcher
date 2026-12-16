package app.paper15.core

enum class SizeMode { DOLLARS, CONTRACTS }
enum class SideMode(val label: String) { WINNING("Winning"), UP_ONLY("Up only"), DOWN_ONLY("Down only") }

/** Auto-trading rules. A rule whose toggle is off is ignored entirely. */
data class AutoConfig(
    val oddsEnabled: Boolean = true,
    val oddsMin: Milli = 850,
    val oddsMax: Milli = 900,
    val timeEnabled: Boolean = true,
    val maxSecondsLeft: Int = 240,
    val cushionEnabled: Boolean = true,
    val cushionUsd: Double = 40.0,
    val sizeMode: SizeMode = SizeMode.DOLLARS,
    /** Dollars per entry, fees included. */
    val sizeDollarsCc: Cc = 50 * CC_PER_DOLLAR,
    val sizeContracts: Int = 50,
    val maxEntriesPerMarket: Int = 1,
    val sideMode: SideMode = SideMode.WINNING,
    val stopLossEnabled: Boolean = true,
    val stopLossCc: Cc = 20 * CC_PER_DOLLAR,
    val takeProfitEnabled: Boolean = false,
    val takeProfitCc: Cc = 10 * CC_PER_DOLLAR,
    /** Gap exit: sell when BTC comes back within $X of the price to beat on our side. */
    val gapEnabled: Boolean = false,
    val gapUsd: Double = 10.0,
    /**
     * Last-minute exit: with [lateExitSecondsLeft] or less to go, sell if BTC is
     * [lateExitUsd] or more past the price to beat against us ($0 = on the losing side at all).
     */
    val lateExitEnabled: Boolean = false,
    val lateExitUsd: Double = 10.0,
    val lateExitSecondsLeft: Int = 60,
    /**
     * Stop trading after the first losing auto trade: the live bot switches itself off,
     * and a backtest makes no further entries or exits (open positions ride to settlement).
     */
    val stopAfterLoss: Boolean = false,
)

sealed interface EntryDecision {
    data class Buy(val side: Side, val contracts: Int, val price: Milli, val fee: Cc) : EntryDecision {
        val totalCost: Cc get() = contracts * price * CC_PER_MILLI + fee
    }

    data class Wait(val reason: String) : EntryDecision {
        companion object {
            val SILENT = Wait("")
        }
    }
}

enum class ExitReason(val label: String) {
    STOP_LOSS("Stop loss"), GAP("Gap exit"), LATE("Last-minute exit"), TAKE_PROFIT("Take profit"), MANUAL("Sold"), SETTLED("Settled")
}

sealed interface ExitDecision {
    data class Sell(val reason: ExitReason, val price: Milli, val fee: Cc, val pnl: Cc) : ExitDecision
    data object Hold : ExitDecision
}

data class RuleCheck(val name: String, val ok: Boolean, val detail: String, val waitReason: String)

data class RuleChecklist(val side: Side?, val ask: Milli?, val checks: List<RuleCheck>) {
    val allPass: Boolean get() = side != null && ask != null && checks.all { it.ok }
}

/** An open holding of one side in one market (one or more entries aggregated). */
data class OpenPosition(
    val side: Side,
    val contracts: Int,
    /** Contracts x entry price, plus entry fees. */
    val costCc: Cc,
)

/**
 * The single rule engine. The live bot (app module) and the backtester both call these
 * two functions with a [MarketSnapshot]; there is no other copy of the logic.
 */
class RuleEngine(private val fees: FeeModel) {

    fun chooseSide(s: MarketSnapshot, cfg: AutoConfig): Side? = when (cfg.sideMode) {
        SideMode.UP_ONLY -> Side.UP
        SideMode.DOWN_ONLY -> Side.DOWN
        SideMode.WINNING -> {
            val up = s.quote.mid(Side.UP)
            val down = s.quote.mid(Side.DOWN)
            when {
                up == null && down == null -> null
                down == null -> Side.UP
                up == null -> Side.DOWN
                up > down -> Side.UP
                down > up -> Side.DOWN
                else -> null
            }
        }
    }

    /**
     * Each enabled entry rule checked against [s], in order. The bot buys only when all
     * pass; the Auto screen shows the same list live, so the two can never disagree.
     */
    fun checklist(s: MarketSnapshot, cfg: AutoConfig): RuleChecklist {
        val side = chooseSide(s, cfg)
        val ask = side?.let { s.quote.ask(it) }
        val checks = ArrayList<RuleCheck>()
        if (cfg.oddsEnabled) {
            val ok = ask != null && oddsOk(ask, cfg)
            val range = "${Fmt.pct(cfg.oddsMin)}-${Fmt.pct(cfg.oddsMax)}"
            checks += RuleCheck(
                "Odds", ok,
                if (side == null || ask == null) "No ask on the book" else "${side.label} ${Fmt.pct(ask)}, needs $range",
                if (side == null || ask == null) "No ask on the book" else "${side.label} ${Fmt.pct(ask)} outside $range",
            )
        }
        if (cfg.timeEnabled) {
            val ok = timeOk(s, cfg)
            val need = Fmt.countdown(cfg.maxSecondsLeft.toLong())
            checks += RuleCheck(
                "Time", ok, "${Fmt.countdown(s.secondsLeft)} left, needs $need or less",
                "${Fmt.countdown(s.secondsLeft)} left, waiting for $need",
            )
        }
        if (cfg.cushionEnabled) {
            val btc = s.btc
            val ok = side != null && cushionOk(s, cfg, side)
            val need = "${if (side == Side.DOWN) "-" else "+"}${Fmt.usd(cfg.cushionUsd)}"
            val detail = if (btc == null) "No BTC price" else "${Fmt.signedUsd(btc - s.strike)} vs strike, needs $need"
            checks += RuleCheck("Cushion", ok, detail, if (btc == null) "No BTC price" else "Cushion ${Fmt.signedUsd(btc - s.strike)}, need $need")
        }
        return RuleChecklist(side, ask, checks)
    }

    private fun oddsOk(ask: Milli, cfg: AutoConfig) = ask >= cfg.oddsMin && ask <= cfg.oddsMax

    private fun timeOk(secondsLeft: Long, cfg: AutoConfig) = secondsLeft <= cfg.maxSecondsLeft

    private fun timeOk(s: MarketSnapshot, cfg: AutoConfig) = timeOk(s.secondsLeft, cfg)

    /** [btc] NaN = no price. */
    private fun cushionOk(btc: Double, strike: Double, cfg: AutoConfig, side: Side): Boolean {
        if (btc.isNaN()) return false
        return if (side == Side.UP) btc >= strike + cfg.cushionUsd else btc <= strike - cfg.cushionUsd
    }

    private fun cushionOk(s: MarketSnapshot, cfg: AutoConfig, side: Side) = cushionOk(s.btc ?: Double.NaN, s.strike, cfg, side)

    /**
     * The entry rules as one yes/no, for the [side] and [ask] the market offers now. The
     * checklist, [evaluateEntry] and the backtester's precomputed entry signals all use it.
     */
    fun entryPasses(side: Side, ask: Milli, secondsLeft: Long, btc: Double, strike: Double, cfg: AutoConfig): Boolean =
        secondsLeft > 0 &&
            (!cfg.oddsEnabled || oddsOk(ask, cfg)) &&
            (!cfg.timeEnabled || timeOk(secondsLeft, cfg)) &&
            (!cfg.cushionEnabled || cushionOk(btc, strike, cfg, side))

    /** The order once the rules pass: as many contracts as size and cash allow, or null if none. */
    fun buy(side: Side, ask: Milli, cfg: AutoConfig, cashCc: Cc): EntryDecision.Buy? {
        val qty = size(cfg, ask, cashCc)
        return if (qty <= 0) null else EntryDecision.Buy(side, qty, ask, fees.buyFee(qty, ask))
    }

    /**
     * [explain] = false is the backtester's fast path: the same checks, but a "wait" comes
     * back as the shared [EntryDecision.Wait.SILENT] instead of a built reason string.
     */
    fun evaluateEntry(s: MarketSnapshot, cfg: AutoConfig, entriesTaken: Int, cashCc: Cc, explain: Boolean = true): EntryDecision {
        if (s.secondsLeft <= 0) return wait(explain) { "Market closed" }
        if (entriesTaken >= cfg.maxEntriesPerMarket) return wait(explain) { "Max entries reached for this market" }
        val side: Side
        val ask: Milli
        if (explain) {
            val c = checklist(s, cfg)
            side = c.side ?: return EntryDecision.Wait("No clear favourite")
            ask = c.ask ?: return EntryDecision.Wait("No ${side.label} ask on the book")
            c.checks.firstOrNull { !it.ok }?.let { return EntryDecision.Wait(it.waitReason) }
        } else {
            side = chooseSide(s, cfg) ?: return EntryDecision.Wait.SILENT
            ask = s.quote.ask(side) ?: return EntryDecision.Wait.SILENT
            if (!entryPasses(side, ask, s.secondsLeft, s.btc ?: Double.NaN, s.strike, cfg)) return EntryDecision.Wait.SILENT
        }
        return buy(side, ask, cfg, cashCc) ?: wait(explain) { "Not enough cash" }
    }

    private inline fun wait(explain: Boolean, reason: () -> String) =
        if (explain) EntryDecision.Wait(reason()) else EntryDecision.Wait.SILENT

    /** Largest whole number of contracts within the configured size and the cash on hand. */
    fun size(cfg: AutoConfig, ask: Milli, cashCc: Cc): Int {
        val budget = when (cfg.sizeMode) {
            SizeMode.DOLLARS -> minOf(cfg.sizeDollarsCc, cashCc)
            SizeMode.CONTRACTS -> cashCc
        }
        val cap = if (cfg.sizeMode == SizeMode.CONTRACTS) cfg.sizeContracts else Int.MAX_VALUE
        return contractsFor(budget, ask, cap)
    }

    /** Max contracts whose price plus taker fee fits in [budgetCc]. */
    fun contractsFor(budgetCc: Cc, ask: Milli, cap: Int = Int.MAX_VALUE): Int {
        if (ask <= 0 || budgetCc <= 0) return 0
        var n = minOf((budgetCc / (ask * CC_PER_MILLI)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), cap)
        while (n > 0 && n.toLong() * ask * CC_PER_MILLI + fees.buyFee(n, ask) > budgetCc) n--
        return n
    }

    /** Net P&L if [pos] were sold now at [bid], after the exit fee. */
    fun markToBid(pos: OpenPosition, bid: Milli): Cc =
        pos.contracts.toLong() * bid * CC_PER_MILLI - fees.sellFee(pos.contracts, bid) - pos.costCc

    /**
     * Exit rules, checked in order: stop loss, gap exit, last-minute exit, take profit. All
     * sell at the bid. The gap and last-minute exits need a BTC price; without one they hold.
     */
    fun evaluateExit(pos: OpenPosition, s: MarketSnapshot, cfg: AutoConfig): ExitDecision =
        evaluateExit(pos, s.quote.bid(pos.side) ?: -1, s.btc ?: Double.NaN, s.strike, s.secondsLeft, cfg)

    /** Same rules on plain values: [bid] -1 = no bid, [btc] NaN = no price. */
    fun evaluateExit(pos: OpenPosition, bid: Milli, btc: Double, strike: Double, secondsLeft: Long, cfg: AutoConfig): ExitDecision {
        if (pos.contracts <= 0 || bid < 0) return ExitDecision.Hold
        val fee = fees.sellFee(pos.contracts, bid)
        val pnl = pos.contracts.toLong() * bid * CC_PER_MILLI - fee - pos.costCc
        if (cfg.stopLossEnabled && pnl <= -cfg.stopLossCc) return ExitDecision.Sell(ExitReason.STOP_LOSS, bid, fee, pnl)
        if (cfg.gapEnabled && !btc.isNaN()) {
            // Distance on our side of the line: positive = still winning.
            val lead = if (pos.side == Side.UP) btc - strike else strike - btc
            if (lead <= cfg.gapUsd) return ExitDecision.Sell(ExitReason.GAP, bid, fee, pnl)
        }
        if (cfg.lateExitEnabled && !btc.isNaN() && secondsLeft <= cfg.lateExitSecondsLeft) {
            val lead = if (pos.side == Side.UP) btc - strike else strike - btc
            if (lead <= -cfg.lateExitUsd) return ExitDecision.Sell(ExitReason.LATE, bid, fee, pnl)
        }
        if (cfg.takeProfitEnabled && pnl >= cfg.takeProfitCc) return ExitDecision.Sell(ExitReason.TAKE_PROFIT, bid, fee, pnl)
        return ExitDecision.Hold
    }
}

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
)

sealed interface EntryDecision {
    data class Buy(val side: Side, val contracts: Int, val price: Milli, val fee: Cc) : EntryDecision {
        val totalCost: Cc get() = contracts * price * CC_PER_MILLI + fee
    }

    data class Wait(val reason: String) : EntryDecision
}

enum class ExitReason(val label: String) {
    STOP_LOSS("Stop loss"), TAKE_PROFIT("Take profit"), MANUAL("Sold"), SETTLED("Settled")
}

sealed interface ExitDecision {
    data class Sell(val reason: ExitReason, val price: Milli, val fee: Cc, val pnl: Cc) : ExitDecision
    data object Hold : ExitDecision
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

    fun evaluateEntry(s: MarketSnapshot, cfg: AutoConfig, entriesTaken: Int, cashCc: Cc): EntryDecision {
        if (s.secondsLeft <= 0) return EntryDecision.Wait("Market closed")
        if (entriesTaken >= cfg.maxEntriesPerMarket) return EntryDecision.Wait("Max entries reached for this market")
        val side = chooseSide(s, cfg) ?: return EntryDecision.Wait("No clear favourite")
        val ask = s.quote.ask(side) ?: return EntryDecision.Wait("No ${side.label} ask on the book")

        if (cfg.oddsEnabled && (ask < cfg.oddsMin || ask > cfg.oddsMax)) {
            return EntryDecision.Wait("${side.label} ${Fmt.pct(ask)} outside ${Fmt.pct(cfg.oddsMin)}-${Fmt.pct(cfg.oddsMax)}")
        }
        if (cfg.timeEnabled && s.secondsLeft > cfg.maxSecondsLeft) {
            return EntryDecision.Wait("${Fmt.countdown(s.secondsLeft)} left, waiting for ${Fmt.countdown(cfg.maxSecondsLeft.toLong())}")
        }
        if (cfg.cushionEnabled) {
            val btc = s.btc ?: return EntryDecision.Wait("No BTC price")
            val ok = if (side == Side.UP) btc >= s.strike + cfg.cushionUsd else btc <= s.strike - cfg.cushionUsd
            if (!ok) {
                val dist = btc - s.strike
                return EntryDecision.Wait("Cushion ${Fmt.signedUsd(dist)}, need ${if (side == Side.UP) "+" else "-"}${Fmt.usd(cfg.cushionUsd)}")
            }
        }
        val qty = size(cfg, ask, cashCc)
        if (qty <= 0) return EntryDecision.Wait("Not enough cash")
        return EntryDecision.Buy(side, qty, ask, fees.buyFee(qty, ask))
    }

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

    fun evaluateExit(pos: OpenPosition, quote: Quote, cfg: AutoConfig): ExitDecision {
        if (pos.contracts <= 0) return ExitDecision.Hold
        val bid = quote.bid(pos.side) ?: return ExitDecision.Hold
        val pnl = markToBid(pos, bid)
        val fee = fees.sellFee(pos.contracts, bid)
        if (cfg.stopLossEnabled && pnl <= -cfg.stopLossCc) return ExitDecision.Sell(ExitReason.STOP_LOSS, bid, fee, pnl)
        if (cfg.takeProfitEnabled && pnl >= cfg.takeProfitCc) return ExitDecision.Sell(ExitReason.TAKE_PROFIT, bid, fee, pnl)
        return ExitDecision.Hold
    }
}

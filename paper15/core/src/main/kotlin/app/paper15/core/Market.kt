package app.paper15.core

/** Up = Kalshi "Yes" (BTC at or above the price to beat at close), Down = "No". */
enum class Side(val label: String, val kalshi: String) {
    UP("Up", "yes"), DOWN("Down", "no");

    val other: Side get() = if (this == UP) DOWN else UP

    companion object {
        fun fromResult(r: String?): Side? = when (r?.lowercase()) {
            "yes" -> UP
            "no" -> DOWN
            else -> null
        }
    }
}

/** Top of book for both sides. Asks are derived from the opposite side's best bid. */
data class Quote(
    val yesBid: Milli?,
    val yesAsk: Milli?,
    val noBid: Milli?,
    val noAsk: Milli?,
) {
    fun bid(side: Side): Milli? = if (side == Side.UP) yesBid else noBid
    fun ask(side: Side): Milli? = if (side == Side.UP) yesAsk else noAsk

    /** Mid of a side, used only to decide which side the market currently favours. */
    fun mid(side: Side): Double? {
        val b = bid(side)
        val a = ask(side)
        return when {
            b != null && a != null -> (b + a) / 2.0
            a != null -> a.toDouble()
            b != null -> b.toDouble()
            else -> null
        }
    }

    companion object {
        val EMPTY = Quote(null, null, null, null)

        /**
         * Kalshi's order book lists resting BIDS only, for yes and for no. Buying Yes
         * means lifting the best No bid, so yes ask = $1 - best no bid, and vice versa.
         */
        fun fromBook(yesBids: List<Milli>, noBids: List<Milli>): Quote {
            val yb = yesBids.filter { it in 1..999 }.maxOrNull()
            val nb = noBids.filter { it in 1..999 }.maxOrNull()
            return Quote(
                yesBid = yb,
                yesAsk = nb?.let { PAYOUT_MILLI - it },
                noBid = nb,
                noAsk = yb?.let { PAYOUT_MILLI - it },
            )
        }

        /** From candlestick yes bid / yes ask; No prices are 1 - Yes. 0 / 100c mean "empty". */
        fun fromYes(yesBid: Milli?, yesAsk: Milli?): Quote {
            val yb = yesBid?.takeIf { it in 1..999 }
            val ya = yesAsk?.takeIf { it in 1..999 }
            return Quote(yb, ya, ya?.let { PAYOUT_MILLI - it }, yb?.let { PAYOUT_MILLI - it })
        }
    }
}

/** Everything the rule engine looks at, at one instant, live or replayed. */
data class MarketSnapshot(
    val ticker: String,
    val nowEpochSec: Long,
    val closeEpochSec: Long,
    val strike: Double,
    val quote: Quote,
    val btc: Double?,
) {
    val secondsLeft: Long get() = closeEpochSec - nowEpochSec
}

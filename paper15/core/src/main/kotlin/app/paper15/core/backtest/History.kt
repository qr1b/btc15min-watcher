package app.paper15.core.backtest

import app.paper15.core.Milli
import app.paper15.core.Side

/** One 1-minute Kalshi candle (closing yes bid/ask) joined with the Coinbase close. */
data class HistBar(
    /** End of the minute, epoch seconds. Prices are the values at this instant. */
    val endTs: Long,
    val yesBid: Milli?,
    val yesAsk: Milli?,
    val btc: Double?,
)

/** A settled KXBTC15M market with its minute-by-minute history. */
data class HistMarket(
    val ticker: String,
    val openTs: Long,
    val closeTs: Long,
    val strike: Double,
    val result: Side,
    val bars: List<HistBar>,
)

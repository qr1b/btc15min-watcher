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

/**
 * A settled KXBTC15M market with its minute-by-minute history. The bars are stored as
 * primitive arrays (no value = -1 for prices, NaN for BTC): a year is half a million
 * bars, and objects per bar would cost several times the memory.
 */
class HistMarket(
    val ticker: String,
    val openTs: Long,
    val closeTs: Long,
    val strike: Double,
    val result: Side,
    val ts: LongArray,
    val bid: IntArray,
    val ask: IntArray,
    val btcClose: DoubleArray,
) {
    val size: Int get() = ts.size

    /** Bars as objects, for tests and small tools; the replay reads the arrays. */
    val bars: List<HistBar>
        get() = List(size) { i -> HistBar(ts[i], bid[i].takeIf { it >= 0 }, ask[i].takeIf { it >= 0 }, btcClose[i].takeUnless { it.isNaN() }) }

    fun copy(
        ticker: String = this.ticker,
        openTs: Long = this.openTs,
        closeTs: Long = this.closeTs,
        strike: Double = this.strike,
        result: Side = this.result,
        bars: List<HistBar> = this.bars,
    ) = HistMarket(ticker, openTs, closeTs, strike, result, bars)

    companion object {
        const val NONE = -1

        operator fun invoke(ticker: String, openTs: Long, closeTs: Long, strike: Double, result: Side, bars: List<HistBar>) = HistMarket(
            ticker, openTs, closeTs, strike, result,
            LongArray(bars.size) { bars[it].endTs },
            IntArray(bars.size) { bars[it].yesBid ?: NONE },
            IntArray(bars.size) { bars[it].yesAsk ?: NONE },
            DoubleArray(bars.size) { bars[it].btc ?: Double.NaN },
        )
    }
}

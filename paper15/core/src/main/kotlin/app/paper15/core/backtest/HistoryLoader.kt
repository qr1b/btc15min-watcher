package app.paper15.core.backtest

import app.paper15.core.Side
import app.paper15.core.net.CoinbaseApi
import app.paper15.core.net.KCandle
import app.paper15.core.net.KalshiApi
import kotlinx.coroutines.delay

data class CachedMarket(
    val ticker: String,
    val openTs: Long,
    val closeTs: Long,
    val strike: Double,
    val result: Side,
    val barsLoaded: Boolean,
)

/** Storage for backtest data. The app implements it with Room; the CLI keeps it in memory. */
interface HistoryCache {
    suspend fun coveredRange(): LongRange?
    suspend fun setCoveredRange(r: LongRange)
    suspend fun markets(fromCloseTs: Long, toCloseTs: Long): List<CachedMarket>
    suspend fun putMarkets(ms: List<CachedMarket>)
    suspend fun kalshiBars(ticker: String): List<KCandle>
    suspend fun putKalshiBars(ticker: String, bars: List<KCandle>)
    suspend fun btcCloses(fromEndTs: Long, toEndTs: Long): Map<Long, Double>
    suspend fun putBtcCloses(m: Map<Long, Double>)
}

class MemoryHistoryCache : HistoryCache {
    private var range: LongRange? = null
    private val markets = HashMap<String, CachedMarket>()
    private val bars = HashMap<String, List<KCandle>>()
    private val btc = HashMap<Long, Double>()
    override suspend fun coveredRange() = range
    override suspend fun setCoveredRange(r: LongRange) { range = r }
    override suspend fun markets(fromCloseTs: Long, toCloseTs: Long) =
        markets.values.filter { it.closeTs in fromCloseTs..toCloseTs }.sortedBy { it.closeTs }
    override suspend fun putMarkets(ms: List<CachedMarket>) { ms.forEach { markets[it.ticker] = it } }
    override suspend fun kalshiBars(ticker: String) = bars[ticker] ?: emptyList()
    override suspend fun putKalshiBars(ticker: String, bars: List<KCandle>) {
        this.bars[ticker] = bars
        markets[ticker]?.let { markets[ticker] = it.copy(barsLoaded = true) }
    }
    override suspend fun btcCloses(fromEndTs: Long, toEndTs: Long) = btc.filterKeys { it in fromEndTs..toEndTs }
    override suspend fun putBtcCloses(m: Map<Long, Double>) { btc.putAll(m) }
}

/**
 * Pulls settled KXBTC15M markets, their 1-minute Kalshi candles and Coinbase 1-minute
 * BTC closes, caching everything so that a re-run touches the network only for new data.
 */
class HistoryLoader(
    private val kalshi: KalshiApi,
    private val coinbase: CoinbaseApi,
    private val cache: HistoryCache,
) {
    data class Progress(val stage: String, val done: Int, val total: Int)

    suspend fun load(fromTs: Long, toTs: Long, onProgress: (Progress) -> Unit = {}): List<HistMarket> {
        // 1. Market list (strike, close, result). Only the parts of the range not yet
        //    covered by the cache are listed, so re-runs cost no market-list calls.
        val covered = cache.coveredRange()
        val gaps: List<LongRange> = when {
            covered == null || toTs < covered.first || fromTs > covered.last -> listOf(fromTs..toTs)
            else -> listOfNotNull(
                if (fromTs < covered.first) fromTs..covered.first else null,
                if (toTs > covered.last + SLACK_SEC) covered.last..toTs else null,
            )
        }
        for (g in gaps) {
            onProgress(Progress("Listing settled markets", 0, 1))
            val ms = kalshi.settledMarkets(g.first, g.last).mapNotNull { m ->
                val r = m.result ?: return@mapNotNull null
                val k = m.strike ?: return@mapNotNull null
                CachedMarket(m.ticker, m.openTs, m.closeTs, k, r, barsLoaded = false)
            }
            val known = cache.markets(g.first, g.last).associateBy { it.ticker }
            cache.putMarkets(ms.map { m -> known[m.ticker]?.let { m.copy(barsLoaded = it.barsLoaded) } ?: m })
        }
        if (gaps.isNotEmpty()) {
            val lo = minOf(fromTs, covered?.first ?: fromTs)
            val hi = maxOf(toTs, covered?.last ?: toTs)
            // Don't mark the last couple of minutes as covered: a market may still be settling.
            cache.setCoveredRange(lo..minOf(hi, System.currentTimeMillis() / 1000 - 120))
        }
        val markets = cache.markets(fromTs, toTs)

        // 2. Kalshi candles via the batch endpoint. It caps (tickers x minutes in the window)
        //    at 10,000, so consecutive markets are grouped to stay under that.
        val missing = markets.filter { !it.barsLoaded }.sortedBy { it.closeTs }
        val chunks = batchForCandles(missing)
        var done = 0
        for (chunk in chunks) {
            onProgress(Progress("Kalshi candles", done, missing.size))
            val start = chunk.minOf { it.openTs } - 60
            val end = chunk.maxOf { it.closeTs } + 60
            val got = try {
                kalshi.candles(chunk.map { it.ticker }, start, end)
            } catch (e: Exception) {
                emptyMap()
            }
            for (m in chunk) {
                val c = got[m.ticker] ?: runCatching { kalshi.candles(m.ticker, m.openTs - 60, m.closeTs + 60) }.getOrNull() ?: continue
                cache.putKalshiBars(m.ticker, c)
            }
            done += chunk.size
            delay(KalshiApi.PACE_MS)
        }

        // 3. Coinbase minute closes for the whole span, in 300-minute chunks, skipping cached chunks.
        if (markets.isNotEmpty()) {
            val spanStart = markets.minOf { it.openTs }
            val spanEnd = markets.maxOf { it.closeTs }
            val have = cache.btcCloses(spanStart, spanEnd)
            val chunks = (spanStart until spanEnd step CoinbaseApi.MAX_CANDLES * 60L).toList()
            chunks.forEachIndexed { i, s ->
                val e = minOf(s + CoinbaseApi.MAX_CANDLES * 60L, spanEnd)
                val expected = ((e - s) / 60).toInt()
                val cached = have.keys.count { it in (s + 60)..e }
                if (cached >= expected - 2) return@forEachIndexed
                onProgress(Progress("Coinbase BTC candles", i, chunks.size))
                val got = runCatching { coinbase.minuteCloses(s, e - 60) }.getOrDefault(emptyMap())
                if (got.isNotEmpty()) cache.putBtcCloses(got)
                delay(120)
            }
        }

        // 4. Join.
        onProgress(Progress("Building replay", 1, 1))
        val btc = if (markets.isEmpty()) emptyMap() else cache.btcCloses(markets.minOf { it.openTs }, markets.maxOf { it.closeTs })
        return markets.map { m -> join(m, cache.kalshiBars(m.ticker), btc) }.filter { it.bars.isNotEmpty() }
    }

    companion object {
        /** A re-run within one market period reuses the cached list as is. */
        const val SLACK_SEC = 900L

        const val MAX_BATCH_CANDLES = 10_000L

        /** Groups markets (sorted by close) so each batch's tickers x window minutes stays under the cap. */
        fun batchForCandles(ms: List<CachedMarket>): List<List<CachedMarket>> {
            val out = ArrayList<List<CachedMarket>>()
            var cur = ArrayList<CachedMarket>()
            for (m in ms) {
                val trial = cur + m
                val minutes = (trial.maxOf { it.closeTs } - trial.minOf { it.openTs } + 120) / 60 + 1
                if (cur.isNotEmpty() && trial.size * minutes > MAX_BATCH_CANDLES * 9 / 10) {
                    out += cur
                    cur = arrayListOf(m)
                } else {
                    cur.add(m)
                }
            }
            if (cur.isNotEmpty()) out += cur
            return out
        }

        fun join(m: CachedMarket, candles: List<KCandle>, btc: Map<Long, Double>): HistMarket {
            var lastBid: Int? = null
            var lastAsk: Int? = null
            val bars = candles.filter { it.endTs in (m.openTs + 1)..m.closeTs }.map { c ->
                // A minute with no quote update carries the previous one forward.
                c.yesBid?.let { lastBid = it }
                c.yesAsk?.let { lastAsk = it }
                HistBar(c.endTs, lastBid, lastAsk, btc[c.endTs])
            }
            return HistMarket(m.ticker, m.openTs, m.closeTs, m.strike, m.result, bars)
        }
    }
}

package app.paper15.core.backtest

import app.paper15.core.Side
import app.paper15.core.net.CoinbaseApi
import app.paper15.core.net.KCandle
import app.paper15.core.net.KalshiApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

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

    /** Candles for many markets at once; caches with a cheaper bulk read override this. */
    suspend fun kalshiBars(tickers: List<String>): Map<String, List<KCandle>> = tickers.associateWith { kalshiBars(it) }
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
        var cutoff: Long? = null
        for (g in gaps) {
            onProgress(Progress("Listing settled markets", 0, 1))
            // Markets settled before the cutoff live in Kalshi's historical archive.
            val cut = cutoff ?: kalshi.historicalCutoff().also { cutoff = it }
            val listed = ArrayList<app.paper15.core.net.KMarket>()
            if (g.first < cut) {
                listed += kalshi.historicalMarkets(g.first, minOf(g.last, cut)) { page ->
                    onProgress(Progress("Listing archived markets (page $page)", 0, 1))
                }
            }
            // Recent markets; overlap the cutoff a little so none falls between the two.
            if (g.last >= cut - CUTOFF_OVERLAP_SEC) listed += kalshi.settledMarkets(maxOf(g.first, cut - CUTOFF_OVERLAP_SEC), g.last)
            val ms = listed.distinctBy { it.ticker }.mapNotNull { m ->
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

        // 2 + 3 run side by side: Kalshi candles and Coinbase closes come from different
        //    hosts. Within each, a few requests are in flight at once; cache writes and
        //    progress reports go through one lock.
        val lock = Mutex()
        coroutineScope {
            launch { loadKalshiBars(markets, lock, onProgress) { cutoff ?: kalshi.historicalCutoff().also { c -> cutoff = c } } }
            launch { loadBtc(markets, lock, onProgress) }
        }

        // 4. Join, a slice at a time so a year never holds all its BTC prices in a map at once.
        val out = ArrayList<HistMarket>(markets.size)
        val slices = markets.chunked(JOIN_SLICE)
        slices.forEachIndexed { i, part ->
            onProgress(Progress("Building replay", i, slices.size))
            val btc = cache.btcCloses(part.minOf { it.openTs }, part.maxOf { it.closeTs })
            val bars = cache.kalshiBars(part.map { it.ticker })
            part.forEach { m -> join(m, bars[m.ticker] ?: emptyList(), btc).takeIf { it.size > 0 }?.let(out::add) }
        }
        onProgress(Progress("Building replay", slices.size, slices.size))
        return out
    }

    /**
     * Kalshi candles. Recent markets come from the batch endpoint (it caps tickers x
     * window minutes at 10,000); archived ones only one market per call, so a year takes
     * a while the first time. Newest markets go first and each result is cached as it
     * arrives, so an interrupted download resumes where it stopped.
     */
    private suspend fun loadKalshiBars(
        markets: List<CachedMarket>, lock: Mutex, onProgress: (Progress) -> Unit, cutoff: suspend () -> Long,
    ) {
        val missing = markets.filter { !it.barsLoaded }.sortedByDescending { it.closeTs }
        if (missing.isEmpty()) return
        val cut = cutoff()
        val (archived, recent) = missing.partition { it.closeTs < cut - CUTOFF_OVERLAP_SEC }
        val gate = Semaphore(KALSHI_PARALLEL)
        var done = 0
        val stage = "Kalshi candles"
        lock.withLock { onProgress(Progress(stage, 0, missing.size)) }

        suspend fun save(got: List<Pair<String, List<KCandle>>>, count: Int) = lock.withLock {
            for ((t, c) in got) cache.putKalshiBars(t, c)
            done += count
            onProgress(Progress(stage, done, missing.size))
        }

        suspend fun single(m: CachedMarket): List<KCandle>? {
            val a = m.openTs - 60
            val b = m.closeTs + 60
            val first = runCatching { if (m.closeTs < cut) kalshi.historicalCandles(m.ticker, a, b) else kalshi.candles(m.ticker, a, b) }
            if (first.exceptionOrNull() is CancellationException) throw first.exceptionOrNull()!!
            // Near the cutoff a market may be on either side: try the other endpoint too.
            if (first.getOrNull().isNullOrEmpty()) {
                val other = runCatching { if (m.closeTs < cut) kalshi.candles(m.ticker, a, b) else kalshi.historicalCandles(m.ticker, a, b) }
                if (other.exceptionOrNull() is CancellationException) throw other.exceptionOrNull()!!
                other.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
            }
            return first.getOrNull()
        }

        coroutineScope {
            for (chunk in batchForCandles(recent.sortedBy { it.closeTs })) launch {
                val got = gate.withPermit {
                    val batch = try {
                        kalshi.candles(chunk.map { it.ticker }, chunk.minOf { it.openTs } - 60, chunk.maxOf { it.closeTs } + 60)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        emptyMap()
                    }
                    chunk.mapNotNull { m -> (batch[m.ticker]?.takeIf { it.isNotEmpty() } ?: single(m))?.let { m.ticker to it } }
                }
                save(got, chunk.size)
            }
            for (m in archived) launch {
                val got = gate.withPermit { single(m) }
                // A failed market isn't marked loaded, so the next run tries it again.
                save(listOfNotNull(got?.let { m.ticker to it }), 1)
            }
        }
    }

    /** Coinbase minute closes for the whole span, in 300-minute chunks, skipping cached chunks. */
    private suspend fun loadBtc(markets: List<CachedMarket>, lock: Mutex, onProgress: (Progress) -> Unit) {
        if (markets.isEmpty()) return
        val spanStart = markets.minOf { it.openTs }
        val spanEnd = markets.maxOf { it.closeTs }
        val have = lock.withLock { cache.btcCloses(spanStart, spanEnd) }.keys
        val todo = (spanStart until spanEnd step CoinbaseApi.MAX_CANDLES * 60L).filter { s ->
            val e = minOf(s + CoinbaseApi.MAX_CANDLES * 60L, spanEnd)
            have.count { it in (s + 60)..e } < (e - s) / 60 - 2
        }
        if (todo.isEmpty()) return
        val gate = Semaphore(COINBASE_PARALLEL)
        var done = 0
        coroutineScope {
            for (s in todo) launch {
                val e = minOf(s + CoinbaseApi.MAX_CANDLES * 60L, spanEnd)
                val got = gate.withPermit {
                    runCatching { coinbase.minuteCloses(s, e - 60) }.getOrDefault(emptyMap()).also { delay(120) }
                }
                lock.withLock {
                    if (got.isNotEmpty()) cache.putBtcCloses(got)
                    onProgress(Progress("Coinbase BTC candles", ++done, todo.size))
                }
            }
        }
    }

    companion object {
        /** Markets within this long of the archive cutoff are looked up on both sides of it. */
        const val CUTOFF_OVERLAP_SEC = 6 * 3600L

        /** Markets joined per slice (about a week). */
        const val JOIN_SLICE = 700

        /** Requests in flight at once, per host; Kalshi calls are also paced (see KalshiApi). */
        const val KALSHI_PARALLEL = 4
        const val COINBASE_PARALLEL = 3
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

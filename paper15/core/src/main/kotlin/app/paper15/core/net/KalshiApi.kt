package app.paper15.core.net

import app.paper15.core.FeeModel
import app.paper15.core.Milli
import app.paper15.core.Quote
import app.paper15.core.Side
import app.paper15.core.Units
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.math.BigDecimal
import java.net.URLEncoder
import java.time.Instant

data class KMarket(
    val ticker: String,
    val title: String,
    val status: String,
    val openTs: Long,
    val closeTs: Long,
    /** The "price to beat". */
    val strike: Double?,
    /** Official outcome once settled, else null. */
    val result: Side?,
    val rulesPrimary: String,
    val rulesSecondary: String,
    val expirationValue: String?,
    /** Cached market-payload quote; shown nowhere, the order book is the source of truth. */
    val payloadYesBid: Milli?,
    val payloadYesAsk: Milli?,
)

data class KSeries(val ticker: String, val title: String, val feeType: String, val feeMultiplier: BigDecimal) {
    fun feeModel(precisionCc: Long) = FeeModel(feeType, feeMultiplier, precisionCc)
}

/** 1-minute candle: closing yes bid / ask at [endTs]. */
data class KCandle(val endTs: Long, val yesBid: Milli?, val yesAsk: Milli?)

/** Kalshi's public, unauthenticated REST API. */
open class KalshiApi(private val http: Http = Http(), private val base: String = BASE) {

    suspend fun series(ticker: String = SERIES): KSeries {
        val s = http.getJson("$base/series/$ticker").obj()?.o("series") ?: error("No series in response")
        return KSeries(
            ticker = s.str("ticker") ?: ticker,
            title = s.str("title") ?: "",
            feeType = s.str("fee_type") ?: "quadratic",
            feeMultiplier = s.str("fee_multiplier")?.toBigDecimalOrNull() ?: BigDecimal.ONE,
        )
    }

    /** The currently open market(s) of the series, soonest close first. */
    suspend fun openMarkets(series: String = SERIES): List<KMarket> =
        markets("$base/markets?series_ticker=$series&status=open&limit=20").sortedBy { it.closeTs }

    open suspend fun market(ticker: String): KMarket =
        parseMarket(http.getJson("$base/markets/${enc(ticker)}").obj()?.o("market") ?: error("No market $ticker"))

    /** Best bids from the live order book (never the cached market payload). */
    suspend fun orderBook(ticker: String): Quote = parseBook(http.getJson("$base/markets/${enc(ticker)}/orderbook?depth=10"))

    /** All settled markets that closed within [minCloseTs, maxCloseTs]. */
    open suspend fun settledMarkets(minCloseTs: Long, maxCloseTs: Long, series: String = SERIES): List<KMarket> {
        val out = ArrayList<KMarket>()
        var cursor: String? = null
        do {
            val url = buildString {
                append("$base/markets?series_ticker=$series&status=settled&limit=1000")
                append("&min_close_ts=$minCloseTs&max_close_ts=$maxCloseTs")
                if (!cursor.isNullOrEmpty()) append("&cursor=").append(enc(cursor))
            }
            val root = http.getJson(url).obj() ?: break
            root.a("markets")?.forEach { m -> m.obj()?.let { out += parseMarket(it) } }
            cursor = root.str("cursor")
            delay(PACE_MS)
        } while (!cursor.isNullOrEmpty())
        return out.distinctBy { it.ticker }.sortedBy { it.closeTs }
    }

    /**
     * Markets that settled before this time (epoch seconds) have moved to Kalshi's
     * historical archive and are only served by the /historical endpoints.
     */
    open suspend fun historicalCutoff(): Long =
        ts(http.getJson("$base/historical/cutoff").obj()?.str("market_settled_ts"))

    /**
     * Archived markets closing within [minCloseTs, maxCloseTs]. The archive ignores time
     * filters and pages newest first, so this pages until it is past [minCloseTs].
     */
    open suspend fun historicalMarkets(minCloseTs: Long, maxCloseTs: Long, series: String = SERIES, onPage: (Int) -> Unit = {}): List<KMarket> {
        val out = ArrayList<KMarket>()
        var cursor: String? = null
        var pages = 0
        do {
            val url = "$base/historical/markets?series_ticker=$series&limit=1000" + (if (cursor.isNullOrEmpty()) "" else "&cursor=" + enc(cursor))
            val root = http.getJson(url).obj() ?: break
            val page = root.a("markets")?.mapNotNull { it.obj()?.let(::parseMarket) } ?: emptyList()
            out += page.filter { it.closeTs in minCloseTs..maxCloseTs }
            cursor = root.str("cursor")
            onPage(++pages)
            if (page.isEmpty() || page.minOf { it.closeTs } < minCloseTs) break
            delay(PACE_MS)
        } while (!cursor.isNullOrEmpty())
        return out.distinctBy { it.ticker }.sortedBy { it.closeTs }
    }

    /** 1-minute candles of one archived market (the archive has no batch endpoint). */
    open suspend fun historicalCandles(ticker: String, startTs: Long, endTs: Long): List<KCandle> {
        costlyPacer.await()
        val root = http.getJson("$base/historical/markets/${enc(ticker)}/candlesticks?start_ts=$startTs&end_ts=$endTs&period_interval=1").obj()
        return parseCandles(root?.a("candlesticks"))
    }

    /** 1-minute candles for several markets at once (batch endpoint). */
    open suspend fun candles(tickers: List<String>, startTs: Long, endTs: Long): Map<String, List<KCandle>> {
        if (tickers.isEmpty()) return emptyMap()
        costlyPacer.await()
        val url = "$base/markets/candlesticks?market_tickers=${tickers.joinToString(",") { enc(it) }}" +
            "&start_ts=$startTs&end_ts=$endTs&period_interval=1"
        val root = http.getJson(url).obj() ?: return emptyMap()
        val out = HashMap<String, List<KCandle>>()
        root.a("markets")?.forEach { me ->
            val m = me.obj() ?: return@forEach
            val t = m.str("market_ticker") ?: m.str("ticker") ?: return@forEach
            out[t] = parseCandles(m.a("candlesticks"))
        }
        return out
    }

    /** Single-market candles (fallback when the batch endpoint omits a ticker). */
    open suspend fun candles(ticker: String, startTs: Long, endTs: Long, series: String = SERIES): List<KCandle> {
        costlyPacer.await()
        val root = http.getJson("$base/series/$series/markets/${enc(ticker)}/candlesticks?start_ts=$startTs&end_ts=$endTs&period_interval=1").obj()
        return parseCandles(root?.a("candlesticks"))
    }

    /** Candle calls cost 50 of a 600-point budget; about 5 a second stays under it. */
    private val costlyPacer = Pacer(CANDLE_INTERVAL_MS)

    private suspend fun markets(url: String): List<KMarket> =
        http.getJson(url).obj()?.a("markets")?.mapNotNull { it.obj()?.let(::parseMarket) } ?: emptyList()

    companion object {
        const val BASE = "https://api.elections.kalshi.com/trade-api/v2"
        const val SERIES = "KXBTC15M"
        const val PACE_MS = 80L
        const val CANDLE_INTERVAL_MS = 210L

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        fun ts(iso: String?): Long = if (iso.isNullOrBlank()) 0 else Instant.parse(iso).epochSecond

        fun parseMarket(m: JsonObject): KMarket = KMarket(
            ticker = m.str("ticker") ?: "",
            title = m.str("title") ?: "",
            status = m.str("status") ?: "",
            openTs = ts(m.str("open_time")),
            closeTs = ts(m.str("close_time")),
            strike = m.dbl("floor_strike"),
            result = Side.fromResult(m.str("result")),
            rulesPrimary = m.str("rules_primary") ?: "",
            rulesSecondary = m.str("rules_secondary") ?: "",
            expirationValue = m.str("expiration_value")?.takeIf { it.isNotBlank() },
            payloadYesBid = Units.parseMilli(m.str("yes_bid_dollars")),
            payloadYesAsk = Units.parseMilli(m.str("yes_ask_dollars")),
        )

        /**
         * Book format: {"orderbook_fp":{"yes_dollars":[["0.3900","3877.82"],..],"no_dollars":[..]}}.
         * Only bids are listed. Older payloads used {"orderbook":{"yes":[[39,100]],"no":..}} in cents.
         */
        fun parseBook(root: JsonElement): Quote {
            val r = root.obj() ?: return Quote.EMPTY
            r.o("orderbook_fp")?.let { b ->
                return Quote.fromBook(levels(b.a("yes_dollars"), dollars = true), levels(b.a("no_dollars"), dollars = true))
            }
            r.o("orderbook")?.let { b ->
                val yd = b.a("yes_dollars")
                if (yd != null) return Quote.fromBook(levels(yd, true), levels(b.a("no_dollars"), true))
                return Quote.fromBook(levels(b.a("yes"), dollars = false), levels(b.a("no"), dollars = false))
            }
            return Quote.EMPTY
        }

        private fun levels(a: JsonArray?, dollars: Boolean): List<Milli> = a?.mapNotNull { lvl ->
            val p = (lvl as? JsonArray)?.getOrNull(0) as? JsonPrimitive ?: return@mapNotNull null
            val size = ((lvl.getOrNull(1) as? JsonPrimitive)?.contentOrNull)?.toDoubleOrNull() ?: 1.0
            if (size <= 0) return@mapNotNull null
            if (dollars) Units.parseMilli(p.contentOrNull) else p.contentOrNull?.toDoubleOrNull()?.let { Math.round(it * 10).toInt() }
        } ?: emptyList()

        /**
         * A candle's closing price. Live candles send "close_dollars": "0.4500"; the
         * historical archive sends "close": "0.4500" (a dollar string); old payloads sent
         * "close": 45 (a number, in cents).
         */
        private fun closeMilli(o: JsonObject): Milli? {
            Units.parseMilli(o.str("close_dollars"))?.let { return it }
            val p = o["close"] as? JsonPrimitive ?: return null
            if (p.isString) return Units.parseMilli(p.contentOrNull)
            return p.contentOrNull?.toDoubleOrNull()?.let { Math.round(it * 10).toInt() }
        }

        fun parseCandles(a: JsonArray?): List<KCandle> = a?.mapNotNull { ce ->
            val c = ce.obj() ?: return@mapNotNull null
            val end = c.dbl("end_period_ts")?.toLong() ?: return@mapNotNull null
            KCandle(end, c.o("yes_bid")?.let(::closeMilli), c.o("yes_ask")?.let(::closeMilli))
        }?.sortedBy { it.endTs } ?: emptyList()
    }
}

package app.paper15.core.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant

/**
 * Coinbase Exchange public market data, used as a PROXY for CF Benchmarks' BRTI (which
 * Kalshi settles on and which needs a licence key). The two usually agree within a few
 * dollars but they are not the same index.
 */
class CoinbaseApi(private val http: Http = Http(), private val base: String = BASE) {

    suspend fun spot(): Double {
        val o = http.getJson("$base/products/BTC-USD/ticker").obj() ?: error("Bad ticker")
        return o.dbl("price") ?: error("No price")
    }

    /**
     * 1-minute candles keyed by the minute's END (epoch s) -> close price. Coinbase returns
     * at most 300 candles per call, so callers chunk the range.
     */
    suspend fun minuteCloses(startTs: Long, endTs: Long): Map<Long, Double> {
        val url = "$base/products/BTC-USD/candles?granularity=60&start=${Instant.ofEpochSecond(startTs)}&end=${Instant.ofEpochSecond(endTs)}"
        val a = http.getJson(url) as? JsonArray ?: return emptyMap()
        val out = HashMap<Long, Double>()
        for (row in a) {
            val r = row as? JsonArray ?: continue
            val t = (r.getOrNull(0) as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong() ?: continue
            val close = (r.getOrNull(4) as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: continue
            out[t + 60] = close
        }
        return out
    }

    companion object {
        const val BASE = "https://api.exchange.coinbase.com"
        const val MAX_CANDLES = 300
    }
}

package app.paper15.core.cli

import app.paper15.core.Side
import app.paper15.core.backtest.CachedMarket
import app.paper15.core.backtest.HistoryCache
import app.paper15.core.backtest.MemoryHistoryCache
import app.paper15.core.net.KCandle
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * CLI-only cache: [MemoryHistoryCache] persisted to a JSON file, so a second CLI run
 * skips the network like the app's Room cache does. Call [save] after loading.
 */
class FileHistoryCache(private val file: File, private val mem: MemoryHistoryCache = MemoryHistoryCache()) : HistoryCache by mem {

    @Serializable
    private data class M(val t: String, val o: Long, val c: Long, val k: Double, val r: String, val b: Boolean)

    @Serializable
    private data class C(val e: Long, val b: Int? = null, val a: Int? = null)

    @Serializable
    private data class Dump(
        val from: Long? = null,
        val to: Long? = null,
        val markets: List<M> = emptyList(),
        val bars: Map<String, List<C>> = emptyMap(),
        val btc: Map<Long, Double> = emptyMap(),
    )

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun restore(): FileHistoryCache {
        if (!file.exists()) return this
        val d = runCatching { json.decodeFromString(Dump.serializer(), file.readText()) }.getOrNull() ?: return this
        if (d.from != null && d.to != null) mem.setCoveredRange(d.from..d.to)
        mem.putMarkets(d.markets.map { CachedMarket(it.t, it.o, it.c, it.k, if (it.r == "yes") Side.UP else Side.DOWN, false) })
        d.bars.forEach { (t, cs) -> mem.putKalshiBars(t, cs.map { KCandle(it.e, it.b, it.a) }) }
        mem.putBtcCloses(d.btc)
        return this
    }

    suspend fun save() {
        val r = mem.coveredRange()
        val ms = mem.markets(Long.MIN_VALUE, Long.MAX_VALUE)
        val d = Dump(
            r?.first, r?.last,
            ms.map { M(it.ticker, it.openTs, it.closeTs, it.strike, it.result.kalshi, it.barsLoaded) },
            ms.filter { it.barsLoaded }.associate { m -> m.ticker to mem.kalshiBars(m.ticker).map { C(it.endTs, it.yesBid, it.yesAsk) } },
            mem.btcCloses(Long.MIN_VALUE, Long.MAX_VALUE),
        )
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(Dump.serializer(), d))
    }
}

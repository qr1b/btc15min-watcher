package app.paper15.data

import androidx.room.withTransaction
import app.paper15.core.Side
import app.paper15.core.backtest.CachedMarket
import app.paper15.core.backtest.HistoryCache
import app.paper15.core.net.KCandle

/** Backtest data cached in Room so that re-runs are instant and offline. */
class RoomHistoryCache(private val db: AppDb) : HistoryCache {
    private val dao = db.cache()

    override suspend fun coveredRange(): LongRange? {
        val a = dao.meta(FROM) ?: return null
        val b = dao.meta(TO) ?: return null
        return a..b
    }

    override suspend fun setCoveredRange(r: LongRange) {
        dao.putMeta(MetaEntity(FROM, r.first))
        dao.putMeta(MetaEntity(TO, r.last))
    }

    override suspend fun markets(fromCloseTs: Long, toCloseTs: Long): List<CachedMarket> =
        dao.markets(fromCloseTs, toCloseTs).mapNotNull { e ->
            val r = runCatching { Side.valueOf(e.result) }.getOrNull() ?: return@mapNotNull null
            CachedMarket(e.ticker, e.openTs, e.closeTs, e.strike, r, e.barsLoaded)
        }

    override suspend fun putMarkets(ms: List<CachedMarket>) =
        dao.putMarkets(ms.map { HistMarketEntity(it.ticker, it.openTs, it.closeTs, it.strike, it.result.name, it.barsLoaded) })

    override suspend fun kalshiBars(ticker: String): List<KCandle> = dao.bars(ticker).map { KCandle(it.endTs, it.yesBid, it.yesAsk) }

    /** One query per 900 markets instead of one per market (a year is 35,000 markets). */
    override suspend fun kalshiBars(tickers: List<String>): Map<String, List<KCandle>> {
        val out = HashMap<String, List<KCandle>>(tickers.size * 2)
        for (part in tickers.chunked(900)) {
            dao.barsFor(part).groupBy { it.ticker }.forEach { (t, rows) -> out[t] = rows.map { KCandle(it.endTs, it.yesBid, it.yesAsk) } }
        }
        return out
    }

    override suspend fun putKalshiBars(ticker: String, bars: List<KCandle>) = db.withTransaction {
        dao.putBars(bars.map { KalshiBarEntity(ticker, it.endTs, it.yesBid, it.yesAsk) })
        dao.markBarsLoaded(ticker)
    }

    override suspend fun btcCloses(fromEndTs: Long, toEndTs: Long): Map<Long, Double> =
        dao.btc(fromEndTs, toEndTs).associate { it.endTs to it.close }

    override suspend fun putBtcCloses(m: Map<Long, Double>) = dao.putBtc(m.map { BtcMinuteEntity(it.key, it.value) })

    suspend fun clear() = db.withTransaction {
        dao.clearMarkets(); dao.clearBars(); dao.clearBtc(); dao.clearMeta()
    }

    suspend fun size(): Int = dao.marketCount()

    private companion object {
        const val FROM = "covered_from"
        const val TO = "covered_to"
    }
}

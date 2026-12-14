package app.paper15.core

import app.paper15.core.net.KalshiApi
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class ParseTest {
    @Test fun `order book bids become both sides' quotes`() {
        val j = Json.parseToJsonElement(
            """{"orderbook_fp":{"no_dollars":[["0.5600","11668.91"],["0.6000","7266.51"]],"yes_dollars":[["0.3500","12114.47"],["0.3900","3877.82"]]}}""",
        )
        val q = KalshiApi.parseBook(j)
        assertEquals(Quote(390, 400, 600, 610), q)
    }

    @Test fun `subpenny levels parse exactly`() {
        val j = Json.parseToJsonElement("""{"orderbook_fp":{"yes_dollars":[["0.9150","10"]],"no_dollars":[["0.0800","5"]]}}""")
        val q = KalshiApi.parseBook(j)
        assertEquals(915, q.yesBid)
        assertEquals(920, q.yesAsk)
        assertEquals("91.5%", Fmt.pct(q.yesBid))
    }

    @Test fun `market fields`() {
        val j = Json.parseToJsonElement(
            """{"ticker":"KXBTC15M-26DEC141400-00","close_time":"2026-12-14T19:00:00Z","open_time":"2026-12-14T18:45:00Z","floor_strike":46734.14,"result":"no","status":"finalized","title":"BTC price up in next 15 mins?","yes_bid_dollars":"0.2600"}""",
        ) as kotlinx.serialization.json.JsonObject
        val m = KalshiApi.parseMarket(j)
        assertEquals(46734.14, m.strike!!, 1e-9)
        assertEquals(Side.DOWN, m.result)
        assertEquals(900L, m.closeTs - m.openTs)
        assertEquals(260, m.payloadYesBid)
    }
}

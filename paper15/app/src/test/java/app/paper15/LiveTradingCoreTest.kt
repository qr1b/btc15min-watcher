package app.paper15

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.paper15.core.CC_PER_DOLLAR
import app.paper15.core.Cc
import app.paper15.core.Milli
import app.paper15.core.Quote
import app.paper15.core.Side
import app.paper15.core.net.CoinbaseApi
import app.paper15.core.net.Http
import app.paper15.core.net.KMarket
import app.paper15.core.net.KalshiApi
import app.paper15.core.net.KalshiEnv
import app.paper15.core.net.KalshiSigner
import app.paper15.core.net.KalshiTrading
import app.paper15.core.net.LiveFill
import app.paper15.core.net.OrderAction
import app.paper15.data.ApiKey
import app.paper15.data.AppDb
import app.paper15.data.MemorySecretStore
import app.paper15.data.SettingsStore
import app.paper15.data.TradeEntity
import app.paper15.data.TradeStatus
import app.paper15.live.LiveState
import app.paper15.live.Notifier
import app.paper15.live.TradeResult
import app.paper15.live.TradingCore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyPairGenerator
import java.util.Base64

/** Real-money paths of TradingCore against a fake Kalshi account. */
@RunWith(RobolectricTestRunner::class)
class LiveTradingCoreTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var db: AppDb
    private lateinit var settings: SettingsStore
    private val now = System.currentTimeMillis() / 1000
    private val market = KMarket("KXBTC15M-LIVE", "", "open", now - 300, now + 600, 100_000.0, null, "", "", null, null, null)

    /** Scripted exchange: the next fill size per call, and what was sent. */
    private inner class FakeKalshi : KalshiTrading(Http(), KalshiEnv.DEMO, signer(), base = "http://127.0.0.1:9") {
        var balance: Cc = 100 * CC_PER_DOLLAR
        val fills = ArrayDeque<Int>()
        val sent = ArrayList<String>()
        var loseNextAnswer = false
        val known = HashMap<String, LiveFill>()

        override suspend fun balanceCc(): Cc = balance

        override suspend fun place(ticker: String, side: Side, action: OrderAction, count: Int, price: Milli, clientOrderId: String): LiveFill {
            sent += "${action.api} $count ${side.kalshi} @$price"
            val n = minOf(count, fills.removeFirstOrNull() ?: count)
            val f = LiveFill("o${sent.size}", clientOrderId, "executed", n, price, n.toLong() * price * 10, n * 70L)
            known[clientOrderId] = f
            balance += if (action == OrderAction.BUY) -(f.notionalCc + f.feeCc) else f.notionalCc - f.feeCc
            if (loseNextAnswer) {
                loseNextAnswer = false
                throw java.net.SocketTimeoutException("timeout")
            }
            return f
        }

        override suspend fun findOrder(ticker: String, side: Side, clientOrderId: String, price: Milli) = known[clientOrderId]
    }

    private fun signer(): KalshiSigner {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getEncoder().encodeToString(kp.private.encoded) + "\n-----END PRIVATE KEY-----"
        return KalshiSigner.from("k", pem)
    }

    private lateinit var fake: FakeKalshi

    private fun core(): TradingCore {
        val secrets = MemorySecretStore().apply { setApiKey(KalshiEnv.DEMO, ApiKey("k", "pem")) }
        val c = TradingCore(
            db, settings, KalshiApi(Http(), "http://127.0.0.1:9"), CoinbaseApi(Http(), "http://127.0.0.1:9"), Notifier(ctx),
            secrets, { _, _ -> fake },
        )
        c.injectState {
            LiveState(market = market, quote = Quote(400, 410, 590, 600), quoteAtMs = System.currentTimeMillis(), nowSec = now)
        }
        runBlocking { c.refreshBalance(force = true) }
        return c
    }

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ctx, AppDb::class.java).allowMainThreadQueries().build()
        settings = SettingsStore(ctx)
        settings.update { it.copy(live = it.live.copy(enabled = true, maxOrderCc = 50 * CC_PER_DOLLAR, dailyLossCapCc = 20 * CC_PER_DOLLAR)) }
        fake = FakeKalshi()
    }

    @After fun tearDown() {
        settings.update { it.copy(live = it.live.copy(enabled = false)) }
        db.close()
    }

    private fun lots(): List<TradeEntity> = runBlocking { db.trades().all() }

    @Test fun `a live buy records what actually filled and leaves paper cash alone`() = runBlocking {
        fake.fills += 30
        val c = core()
        val r = c.buy(Side.UP, 40)
        assertTrue(r.toString(), r is TradeResult.Ok)
        assertEquals(listOf("buy 40 yes @410"), fake.sent)
        val lot = lots().single()
        assertTrue(lot.live)
        assertEquals(30, lot.contracts)
        assertEquals(30L * 410 * 10 + 30 * 70, lot.costCc)
        assertEquals("o1", lot.orderId)
        assertEquals(settings.value.startingCashCc, TradingCore.cashFrom(lots(), settings.value.startingCashCc))
        assertEquals(fake.balance, c.state.value.liveBalanceCc)
    }

    @Test fun `a partial live sale splits the lot and keeps the rest open`() = runBlocking {
        val c = core()
        c.buy(Side.DOWN, 20)
        fake.fills += 12
        val r = c.sell(Side.DOWN)
        assertTrue(r.toString(), r is TradeResult.Ok)
        assertEquals("sell 20 no @590", fake.sent.last())
        val open = lots().filter { it.isOpen }
        val sold = lots().filter { it.status == TradeStatus.SOLD }
        assertEquals(8, open.single().contracts)
        assertEquals(12, sold.single().contracts)
        assertEquals(20L * 600 * 10 + 20 * 70, open.single().costCc + sold.single().costCc)
        // 12 x 0.59 - 12 x 0.007 fee - 12/20 of the cost.
        assertEquals(12L * 590 * 10 - 12 * 70 - sold.single().costCc, sold.single().pnlCc)
        assertEquals(open.single().orderId, sold.single().orderId) // still one entry for max-entries
    }

    @Test fun `the order limit and daily loss limit refuse before anything is sent`() = runBlocking {
        val c = core()
        val big = c.buy(Side.UP, 200) // ~$83
        assertTrue(big is TradeResult.Rejected && big.reason.startsWith("Over your live order limit"))
        db.trades().insert(
            TradeEntity(
                ticker = "OLD", closeTs = now - 100, strike = 1.0, side = "UP", contracts = 10, entryPrice = 900, entryFeeCc = 0,
                entryTs = now - 200, auto = true, status = TradeStatus.SETTLED, exitTs = now - 100, pnlCc = -25 * CC_PER_DOLLAR, live = true,
            ),
        )
        val capped = c.buy(Side.UP, 10)
        assertTrue(capped is TradeResult.Rejected && capped.reason.startsWith("Daily live loss limit"))
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `a lost answer is recovered by looking the order up, not by resending`() = runBlocking {
        fake.loseNextAnswer = true
        val c = core()
        val r = c.buy(Side.UP, 10)
        assertTrue(r.toString(), r is TradeResult.Ok)
        assertEquals(1, fake.sent.size)
        assertEquals(10, lots().single().contracts)
    }

    @Test fun `nothing filled means nothing recorded`() = runBlocking {
        fake.fills += 0
        val c = core()
        val r = c.buy(Side.UP, 10)
        assertTrue(r is TradeResult.Rejected && r.reason.startsWith("Nothing filled"))
        assertTrue(lots().isEmpty())
    }

    @Test fun `paper mode never touches Kalshi`() = runBlocking {
        settings.update { it.copy(live = it.live.copy(enabled = false)) }
        val c = core()
        assertTrue(c.buy(Side.UP, 10) is TradeResult.Ok)
        assertTrue(fake.sent.isEmpty())
        assertTrue(!lots().single().live)
    }
}

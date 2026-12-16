package app.paper15

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.paper15.core.Side
import app.paper15.core.net.CoinbaseApi
import app.paper15.core.net.Http
import app.paper15.core.net.KMarket
import app.paper15.core.net.KalshiApi
import app.paper15.data.AppDb
import app.paper15.data.SettingsStore
import app.paper15.data.TradeEntity
import app.paper15.data.TradeStatus
import app.paper15.live.Notifier
import app.paper15.live.TradingCore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** "Stop after a loss" through the real settlement path, with Kalshi faked. */
@RunWith(RobolectricTestRunner::class)
class StopAfterLossTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var db: AppDb
    private lateinit var settings: SettingsStore
    private var result: Side? = Side.DOWN
    private val now = System.currentTimeMillis() / 1000

    private val kalshi = object : KalshiApi(Http(), "http://127.0.0.1:9") {
        override suspend fun market(ticker: String) =
            KMarket(ticker, "", "finalized", now - 1_000, now - 100, 100_000.0, result, "", "", null, null, null)
    }

    private fun core() = TradingCore(db, settings, kalshi, CoinbaseApi(Http(), "http://127.0.0.1:9"), Notifier(ctx))

    private fun lot(side: Side, auto: Boolean) = TradeEntity(
        ticker = "KXBTC15M-T", closeTs = now - 100, strike = 100_000.0, side = side.name, contracts = 50,
        entryPrice = 870, entryFeeCc = 3_950, entryTs = now - 300, auto = auto,
    )

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ctx, AppDb::class.java).allowMainThreadQueries().build()
        settings = SettingsStore(ctx)
        settings.update { it.copy(botEnabled = true, auto = it.auto.copy(stopAfterLoss = true)) }
    }

    @After fun tearDown() = db.close()

    @Test fun `an auto loss at settlement turns the bot off`() = runBlocking {
        db.trades().insert(lot(Side.UP, auto = true))
        val core = core()
        core.settlePending(now)
        assertEquals(TradeStatus.SETTLED, db.trades().all().single().status)
        assertFalse(settings.value.botEnabled)
        assertTrue(core.state.value.lastBotAction.orEmpty().startsWith("Stopped after a loss"))
    }

    @Test fun `a win, a manual loss, or the option off keep it running`() = runBlocking {
        result = Side.UP
        db.trades().insert(lot(Side.UP, auto = true))
        core().settlePending(now)
        assertTrue("win", settings.value.botEnabled)

        result = Side.DOWN
        db.trades().insert(lot(Side.UP, auto = false).copy(ticker = "KXBTC15M-M"))
        core().settlePending(now)
        assertTrue("manual loss", settings.value.botEnabled)

        settings.update { it.copy(auto = it.auto.copy(stopAfterLoss = false)) }
        db.trades().insert(lot(Side.UP, auto = true).copy(ticker = "KXBTC15M-O"))
        core().settlePending(now)
        assertTrue("option off", settings.value.botEnabled)
    }
}

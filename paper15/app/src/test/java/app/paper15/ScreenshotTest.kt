package app.paper15

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import app.paper15.core.Side
import app.paper15.data.ThemeMode
import app.paper15.data.TradeEntity
import app.paper15.data.TradeStatus
import app.paper15.ui.MainViewModel
import app.paper15.ui.screens.AutoScreen
import app.paper15.ui.screens.BacktestScreen
import app.paper15.ui.screens.BacktestViewModel
import app.paper15.ui.screens.MarketScreen
import app.paper15.ui.screens.RangeChoice
import app.paper15.ui.screens.SearchSize
import app.paper15.ui.screens.SettingsScreen
import app.paper15.ui.screens.StatsScreen
import app.paper15.ui.theme.Paper15Theme
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.os.Looper

/**
 * Renders each screen with LIVE Kalshi/Coinbase data to PNGs for visual review.
 * Opt-in: ./gradlew :app:testDebugUnitTest -Pscreenshots --tests '*ScreenshotTest*'
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1500dp-xxhdpi")
class ScreenshotTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Application>() as Paper15App
    private val out = System.getProperty("user.dir") + "/../docs/screens"

    private fun waitLive() {
        app.container.core.acquire("test")
        val until = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < until) {
            val s = app.container.core.state.value
            if (s.market != null && s.quoteFresh && s.btc != null) break
            Thread.sleep(250)
        }
        // Let a few more polls arrive so the live odds chart has a line to draw.
        while (app.container.core.state.value.upHistory.size < 8 && System.currentTimeMillis() < until + 15_000) Thread.sleep(250)
    }

    private fun seed() = runBlocking {
        val dao = app.container.db.trades()
        if (dao.all().isNotEmpty()) return@runBlocking
        val now = System.currentTimeMillis() / 1000
        val s = app.container.core.state.value
        // A small history so the Stats screen has something to draw.
        val pnls = listOf(612L, 588L, -4_380L, 640L, 597L, 655L, 701L, -2_050L, 623L, 610L, 640L, 702L)
        pnls.forEachIndexed { i, p ->
            val close = now - (pnls.size - i) * 900L
            dao.insert(
                TradeEntity(
                    ticker = "KXBTC15M-SAMPLE-$i", closeTs = close, strike = 0.0, side = if (i % 3 == 0) Side.DOWN.name else Side.UP.name,
                    contracts = 50, entryPrice = 870 + (i % 3) * 10, entryFeeCc = 3_950, entryTs = close - 200, auto = i % 4 != 0,
                    status = if (p < -3_000) TradeStatus.SOLD else TradeStatus.SETTLED,
                    exitPrice = if (p < -3_000) 610 else if (p > 0) 1000 else 0, exitTs = close,
                    exitReason = if (p < -3_000) "STOP_LOSS" else "SETTLED", result = if (p > 0) "yes" else "no",
                    pnlCc = p * 10,
                ),
            )
        }
        // An open position in the live market.
        s.market?.let { m ->
            val side = if ((s.quote.yesAsk ?: 500) >= 500) Side.UP else Side.DOWN
            val ask = s.quote.ask(side) ?: 600
            dao.insert(
                TradeEntity(
                    ticker = m.ticker, closeTs = m.closeTs, strike = m.strike ?: 0.0, side = side.name, contracts = 40,
                    entryPrice = ask, entryFeeCc = s.fees.buyFee(40, ask), entryTs = now - 60, auto = true,
                ),
            )
        }
    }

    @Composable
    private fun Frame(theme: ThemeMode, content: @Composable () -> Unit) = Paper15Theme(theme) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
    }

    private fun shoot(name: String, theme: ThemeMode = ThemeMode.DARK, content: @Composable (MainViewModel) -> Unit) {
        waitLive()
        seed()
        val vm = MainViewModel(app)
        rule.setContent { Frame(theme) { content(vm) } }
        repeat(6) {
            Thread.sleep(300)
            shadowOf(Looper.getMainLooper()).idle()
            rule.waitForIdle()
        }
        rule.onRoot().captureRoboImage("$out/$name.png")
    }

    @Test fun market() = shoot("market") { MarketScreen(it) }
    @Test fun marketLight() = shoot("market_light", ThemeMode.LIGHT) { MarketScreen(it) }
    @Test fun auto() = shoot("auto") { AutoScreen(it, {}, {}) }
    @Test fun stats() = shoot("stats") { StatsScreen(it) {} }
    @Test fun settings() = shoot("settings") { SettingsScreen(it) {} }

    @Test fun backtest() {
        waitLive()
        val vm = MainViewModel(app)
        val bt = BacktestViewModel(app)
        bt.setRange(RangeChoice.D1)
        bt.runBacktest()
        val until = System.currentTimeMillis() + 240_000
        while (System.currentTimeMillis() < until && bt.ui.value.result == null && bt.ui.value.error == null) {
            Thread.sleep(500)
            shadowOf(Looper.getMainLooper()).idle()
        }
        bt.setSearchSize(SearchSize.QUICK)
        bt.setSpec { it.copy(searchLateExit = true, searchTakeProfit = true) }
        bt.runOptimizer()
        val until2 = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < until2 && (bt.ui.value.optimizing || bt.ui.value.rows.isEmpty()) && bt.ui.value.error == null) {
            Thread.sleep(500)
            shadowOf(Looper.getMainLooper()).idle()
        }
        rule.setContent { Frame(ThemeMode.DARK) { BacktestScreen(bt, vm) {} } }
        repeat(4) { shadowOf(Looper.getMainLooper()).idle(); rule.waitForIdle() }
        rule.onRoot().captureRoboImage("$out/backtest.png")
        rule.onNode(androidx.compose.ui.test.hasScrollAction())
            .performScrollToNode(androidx.compose.ui.test.hasText("Optimizer", substring = true, ignoreCase = true))
        repeat(2) { shadowOf(Looper.getMainLooper()).idle(); rule.waitForIdle() }
        rule.onRoot().captureRoboImage("$out/backtest_optimizer.png")
    }
}

package app.paper15

import app.paper15.core.CC_PER_DOLLAR
import app.paper15.core.Side
import app.paper15.data.TradeEntity
import app.paper15.data.TradeStatus
import app.paper15.live.TradingCore
import org.junit.Assert.assertEquals
import org.junit.Test

class AccountMathTest {
    private fun lot(status: String, pnl: Long? = null) = TradeEntity(
        ticker = "T", closeTs = 0, strike = 0.0, side = Side.UP.name, contracts = 10, entryPrice = 870,
        entryFeeCc = 791, entryTs = 0, auto = false, status = status, pnlCc = pnl,
    )

    @Test fun `cash is start plus realised pnl minus open cost`() {
        val start = 1_000 * CC_PER_DOLLAR
        val trades = listOf(
            lot(TradeStatus.OPEN), // costs 8.70 + 0.0791
            lot(TradeStatus.SETTLED, 12_209), // +1.2209
            lot(TradeStatus.SOLD, -20_000), // -2.00
            lot(TradeStatus.PROVISIONAL, 5_000), // +0.50 provisional
        )
        assertEquals(start - 87_791 + 12_209 - 20_000 + 5_000, TradingCore.cashFrom(trades, start))
        assertEquals(3, TradingCore.closedTrades(trades).size)
    }
}

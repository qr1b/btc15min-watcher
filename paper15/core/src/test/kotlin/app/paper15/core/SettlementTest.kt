package app.paper15.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettlementTest {
    @Test fun `winning contracts pay one dollar, no settlement fee`() {
        assertEquals(100 * CC_PER_DOLLAR, Settlement.payoutCc(Side.UP, 100, Side.UP))
        assertEquals(0L, Settlement.payoutCc(Side.UP, 100, Side.DOWN))
        val cost = 100L * 870 * CC_PER_MILLI + 7_917
        assertEquals(122_083L, Settlement.pnlCc(Side.UP, 100, cost, Side.UP)) // +$12.2083
        assertEquals(-cost, Settlement.pnlCc(Side.UP, 100, cost, Side.DOWN))
    }

    @Test fun `official result strings map to sides`() {
        assertEquals(Side.UP, Side.fromResult("yes"))
        assertEquals(Side.DOWN, Side.fromResult("no"))
        assertNull(Side.fromResult(""))
    }

    @Test fun `provisional result averages the final sixty seconds`() {
        val close = 10_000L
        val samples = listOf(
            (close - 120) * 1000 to 50.0, // outside the window, ignored
            (close - 59) * 1000 to 101.0,
            (close - 30) * 1000 to 99.0,
            (close - 1) * 1000 to 100.5,
            close * 1000 to 10.0, // at/after close, ignored
        )
        // avg(101, 99, 100.5) = 100.1667 >= 100 -> Up; at least means ties go Up
        assertEquals(Side.UP, Settlement.provisionalResult(samples, close, 100.0))
        assertEquals(Side.DOWN, Settlement.provisionalResult(samples, close, 100.2))
        assertEquals(Side.UP, Settlement.provisionalResult(listOf((close - 5) * 1000 to 100.0), close, 100.0))
        assertNull(Settlement.provisionalResult(emptyList(), close, 100.0))
    }

    @Test fun `provisional settlement waits 45 seconds after close`() {
        assertFalse(Settlement.shouldSettleProvisionally(1_044, 1_000))
        assertTrue(Settlement.shouldSettleProvisionally(1_045, 1_000))
    }
}

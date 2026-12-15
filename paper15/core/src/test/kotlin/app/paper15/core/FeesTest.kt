package app.paper15.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FeesTest {
    private val direct = FeeModel(precisionCc = FeeModel.PRECISION_DIRECT)
    private val cent = FeeModel(precisionCc = FeeModel.PRECISION_CENT)

    @Test fun `quadratic formula at 50c is 1_75c per contract`() {
        assertEquals(17_500L, direct.buyFee(100, 500)) // $1.75
        assertEquals(175L, direct.buyFee(1, 500)) // $0.0175
    }

    @Test fun `direct members round up to a centicent`() {
        // 7 contracts at 33c: 0.07*7*0.33*0.67 = 0.108339 -> $0.1084
        assertEquals(1_084L, direct.buyFee(7, 330))
        // 1 contract at 1c: 0.000693 -> $0.0007
        assertEquals(7L, direct.buyFee(1, 10))
        // 87c: 0.07*100*0.87*0.13 = 0.7917 exactly
        assertEquals(7_917L, direct.buyFee(100, 870))
    }

    @Test fun `broker accounts round to whole cents like the schedule's table`() {
        assertEquals(200L, cent.buyFee(1, 500)) // $0.02 for one contract at 50c
        assertEquals(3_400L, cent.buyFee(100, 50)) // 100 @ 5c: 0.3325 -> $0.34 (table)
        assertEquals(6_300L, cent.buyFee(100, 100)) // 100 @ 10c: $0.63 (table)
        assertEquals(100L, cent.buyFee(1, 10))
    }

    @Test fun `worked example from Kalshi fee rounding docs`() {
        // revenue -$0.055000, model fee $0.00363825, cent precision -> fee + rounding = $0.005
        val tradeFee = 3_639L // ceil_6dp(0.00363825) in micro-dollars
        assertEquals(5_000L, FeeModel.chargedFromMicro(-55_000, tradeFee, 10_000))
    }

    @Test fun `sell fee rounds so proceeds land on the grid`() {
        // sell 7 @ 33c: revenue 2.31, fee 0.108339 -> proceeds floor(2.201661) = 2.2016 -> fee 0.1084
        assertEquals(1_084L, direct.sellFee(7, 330))
        assertEquals(0L, direct.sellFee(0, 330))
    }

    @Test fun `multiplier scales the fee`() {
        val half = FeeModel(multiplier = java.math.BigDecimal("0.5"))
        assertEquals(8_750L, half.buyFee(100, 500))
    }
}

class FeeIntegerMathTest {
    @org.junit.Test fun `integer fee equals the BigDecimal model rounded up, for every price`() {
        for (mult in listOf("1", "0.5", "1.25", "0.035", "2")) {
            val f = FeeModel(multiplier = java.math.BigDecimal(mult))
            for (price in 0..1000) for (c in listOf(1, 2, 3, 7, 10, 33, 57, 100, 999, 1234, 50_000, 1_000_000)) {
                val exact = f.modelFeeDollars(c, price).movePointRight(6).setScale(0, java.math.RoundingMode.CEILING).toLong()
                org.junit.Assert.assertEquals("m=$mult p=$price c=$c", exact, f.tradeFeeMicro(c, price))
            }
        }
    }
}

package app.paper15.core

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Kalshi taker fee, as published in the fee schedule (effective 7 Jul 2026) and the
 * "Fee Rounding" page of docs.kalshi.com:
 *
 *   model fee   = M x 0.07 x C x P x (1 - P)          (P in dollars, C contracts)
 *   trade fee   = model fee rounded UP to $0.000001
 *   balance     = (signed revenue - trade fee) floored to the member's precision
 *   charged fee = (revenue - balance change)            i.e. "fee + positionCost is
 *                                                        rounded to a centicent"
 *
 * Direct members (accounts opened on kalshi.com / the app) are aligned to $0.0001,
 * FCM / broker accounts to $0.01. There is no settlement fee. Paper fills here are
 * always single fills, so the per-order rebate accumulator never comes into play.
 */
data class FeeModel(
    val feeType: String = "quadratic",
    val multiplier: BigDecimal = BigDecimal.ONE,
    /** Balance precision in centicents: 1 = $0.0001 (direct member), 100 = $0.01. */
    val precisionCc: Long = 1,
) {
    /** Unrounded fee in dollars (for display / tests). */
    fun modelFeeDollars(contracts: Int, price: Milli): BigDecimal {
        if (contracts <= 0) return BigDecimal.ZERO
        // Any fee type other than "quadratic" still uses this formula; Settings shows the
        // fee_type read from /series/KXBTC15M so a change on Kalshi's side is visible.
        val p = BigDecimal(price).movePointLeft(3)
        return multiplier * RATE * BigDecimal(contracts) * p * (BigDecimal.ONE - p)
    }

    /** Fee charged on a taker BUY of [contracts] at [price]. */
    fun buyFee(contracts: Int, price: Milli): Cc = charged(-(contracts.toLong() * price * CC_PER_MILLI), contracts, price)

    /** Fee charged on a taker SELL of [contracts] at [price]. */
    fun sellFee(contracts: Int, price: Milli): Cc = charged(contracts.toLong() * price * CC_PER_MILLI, contracts, price)

    /** The multiplier as an exact fraction num / den, for integer fee math. */
    private val multNum: Long
    private val multDen: Long

    init {
        val m = multiplier.stripTrailingZeros()
        val exact = runCatching {
            if (m.scale() <= 0) m.toBigIntegerExact().longValueExact() to 1L
            else m.unscaledValue().longValueExact() to BigDecimal.TEN.pow(m.scale()).longValueExact()
        }.getOrNull()
        multNum = exact?.first ?: -1
        multDen = exact?.second ?: -1
    }

    /**
     * Trade fee in micro-dollars, rounded up: the model fee is
     * M x 0.07 x C x (p/1000) x (1 - p/1000) dollars = M x 7 x C x p x (1000 - p) / 100 micro-dollars,
     * so the ceiling can be taken exactly on integers. Falls back to BigDecimal if a
     * product would overflow (absurd sizes) or the multiplier has no small exact fraction.
     */
    fun tradeFeeMicro(contracts: Int, price: Milli): Long {
        if (contracts <= 0) return 0
        if (multNum >= 0 && price in 0..1000) {
            try {
                val num = Math.multiplyExact(Math.multiplyExact(7L * price * (1000 - price), contracts.toLong()), multNum)
                val den = Math.multiplyExact(100L, multDen)
                return (num + den - 1) / den
            } catch (_: ArithmeticException) {
                // fall through
            }
        }
        return modelFeeDollars(contracts, price).movePointRight(6).setScale(0, RoundingMode.CEILING).toLong()
    }

    private fun charged(revenueCc: Long, contracts: Int, price: Milli): Cc {
        if (contracts <= 0) return 0
        // Work in micro-dollars ($0.000001): 1 cc = 100 micro.
        return chargedFromMicro(revenueCc * 100, tradeFeeMicro(contracts, price), precisionCc * 100) / 100
    }

    companion object {
        val RATE = BigDecimal("0.07")
        const val PRECISION_DIRECT: Long = 1
        const val PRECISION_CENT: Long = 100

        /**
         * The rounding mechanics from docs.kalshi.com/getting_started/fee_rounding, in
         * micro-dollars. Returns trade fee + rounding fee (also in micro-dollars).
         */
        fun chargedFromMicro(revenueMicro: Long, tradeFeeMicro: Long, precisionMicro: Long): Long {
            val raw = revenueMicro - tradeFeeMicro
            val aligned = Math.floorDiv(raw, precisionMicro) * precisionMicro
            return revenueMicro - aligned
        }
    }
}

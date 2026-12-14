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

    private fun charged(revenueCc: Long, contracts: Int, price: Milli): Cc {
        if (contracts <= 0) return 0
        // Work in micro-dollars ($0.000001): 1 cc = 100 micro.
        val tradeFeeMicro = modelFeeDollars(contracts, price).movePointRight(6).setScale(0, RoundingMode.CEILING).toLong()
        return chargedFromMicro(revenueCc * 100, tradeFeeMicro, precisionCc * 100) / 100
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

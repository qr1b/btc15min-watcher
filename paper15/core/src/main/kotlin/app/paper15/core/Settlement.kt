package app.paper15.core

/**
 * Settlement. Kalshi's official `result` ("yes"/"no") always wins. When it has not been
 * published 45 s after close we settle provisionally from the Coinbase proxy: the simple
 * average of BTC-USD over the final 60 seconds, compared with the price to beat (the
 * market resolves Up when that average is at least the strike). Provisional outcomes are
 * reconciled as soon as Kalshi publishes.
 */
object Settlement {
    const val PROVISIONAL_AFTER_SEC = 45L
    const val WINDOW_SEC = 60L

    fun payoutCc(side: Side, contracts: Int, result: Side): Cc =
        if (side == result) contracts * CC_PER_DOLLAR else 0

    /** P&L of a position held to settlement. No settlement fee on Kalshi. */
    fun pnlCc(side: Side, contracts: Int, costCc: Cc, result: Side): Cc = payoutCc(side, contracts, result) - costCc

    /** Samples are (epochMillis, price). Uses those within [close-60s, close). */
    fun provisionalResult(samples: List<Pair<Long, Double>>, closeEpochSec: Long, strike: Double): Side? {
        val from = (closeEpochSec - WINDOW_SEC) * 1000
        val to = closeEpochSec * 1000
        val w = samples.filter { it.first in from until to }.map { it.second }
        if (w.isEmpty()) return null
        return if (w.average() >= strike) Side.UP else Side.DOWN
    }

    fun shouldSettleProvisionally(nowEpochSec: Long, closeEpochSec: Long): Boolean =
        nowEpochSec - closeEpochSec >= PROVISIONAL_AFTER_SEC
}

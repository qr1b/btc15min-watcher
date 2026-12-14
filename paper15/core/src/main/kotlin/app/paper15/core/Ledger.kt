package app.paper15.core

/** Paper ledger arithmetic shared by the live account and the backtester. */
object Ledger {
    /** Cost of a buy: contracts x ask + fee. */
    fun buyCost(contracts: Int, price: Milli, fee: Cc): Cc = contracts.toLong() * price * CC_PER_MILLI + fee

    /** Splits one exit fee across lots pro rata by contracts; the last lot takes the remainder. */
    fun allocateFee(lotContracts: List<Int>, fee: Cc): List<Cc> {
        val total = lotContracts.sum()
        if (total == 0) return lotContracts.map { 0L }
        var left = fee
        return lotContracts.mapIndexed { i, c ->
            val f = if (i == lotContracts.lastIndex) left else fee * c / total
            left -= f
            f
        }
    }

    /** P&L of a lot sold at [price] carrying [exitFee] of the order's fee. */
    fun salePnl(contracts: Int, costCc: Cc, price: Milli, exitFee: Cc): Cc =
        contracts.toLong() * price * CC_PER_MILLI - exitFee - costCc
}

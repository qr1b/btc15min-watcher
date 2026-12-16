package app.paper15.core.net

import app.paper15.core.Cc
import app.paper15.core.Milli
import app.paper15.core.Side
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URLEncoder

/** Which Kalshi exchange an API key belongs to; keys do not work across the two. */
enum class KalshiEnv(val label: String, val base: String) {
    DEMO("Demo", "https://demo-api.kalshi.co/trade-api/v2"),
    PROD("Real money", "https://api.elections.kalshi.com/trade-api/v2"),
}

enum class OrderAction(val api: String) { BUY("buy"), SELL("sell") }

/**
 * What an order actually did. [filled] contracts traded at an average of [avgPrice]
 * (milli-dollars, rounded); [notionalCc] is the exact contracts x price total and
 * [feeCc] the exchange fee. An IOC order that found nothing has filled = 0.
 */
data class LiveFill(
    val orderId: String,
    val clientOrderId: String,
    val status: String,
    val filled: Int,
    val avgPrice: Milli,
    val notionalCc: Cc,
    val feeCc: Cc,
)

/**
 * Kalshi's authenticated trading API: balance, immediate-or-cancel limit orders, and
 * reading back fills. Every request is signed with [signer]; nothing here retries an
 * order on its own.
 */
open class KalshiTrading(
    private val http: Http,
    val env: KalshiEnv,
    private val signer: KalshiSigner,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Tests point this at a local fake. */
    private val base: String = env.base,
) {
    private suspend fun call(method: String, path: String, body: String? = null): JsonElement {
        val url = base + path
        val ts = clock()
        val sig = signer.sign(ts, method, url.toHttpUrl().encodedPath)
        return http.send(
            method, url,
            mapOf("KALSHI-ACCESS-KEY" to signer.keyId, "KALSHI-ACCESS-TIMESTAMP" to ts.toString(), "KALSHI-ACCESS-SIGNATURE" to sig),
            body,
        )
    }

    /** Cash available to trade. */
    open suspend fun balanceCc(): Cc {
        val o = call("GET", "/portfolio/balance").obj() ?: error("Empty balance response")
        o.str("balance_dollars")?.let { return dollarsCc(it) }
        val cents = o.dbl("balance") ?: error("No balance in response")
        return (cents * 100).toLong()
    }

    /**
     * Sends one limit order at [price] that fills what it can right away and cancels the
     * rest. Sells are reduce-only, so they can never open a short position.
     */
    open suspend fun place(ticker: String, side: Side, action: OrderAction, count: Int, price: Milli, clientOrderId: String): LiveFill {
        require(count > 0) { "Order size must be at least 1 contract" }
        require(price in 1..999) { "Price must be between 0.1% and 99.9%" }
        val body = buildJsonObject {
            put("ticker", ticker)
            put("client_order_id", clientOrderId)
            put("side", side.kalshi)
            put("action", action.api)
            put("count", count)
            put(if (side == Side.UP) "yes_price_dollars" else "no_price_dollars", priceDollars(price))
            put("time_in_force", "immediate_or_cancel")
            if (action == OrderAction.SELL) put("reduce_only", true)
        }.toString()
        val order = call("POST", "/portfolio/orders", body).obj()?.o("order") ?: error("No order in response")
        return withFills(parseOrder(order, side, price), side)
    }

    /**
     * Finds an order by the id we gave it. Used when a placement's answer was lost (a
     * timeout): the order may still have gone through, and must not be sent again.
     */
    open suspend fun findOrder(ticker: String, side: Side, clientOrderId: String, price: Milli): LiveFill? {
        val root = call("GET", "/portfolio/orders?ticker=${enc(ticker)}&limit=200").obj() ?: return null
        val o = root.a("orders")?.mapNotNull { it.obj() }?.firstOrNull { it.str("client_order_id") == clientOrderId } ?: return null
        return withFills(parseOrder(o, side, price), side)
    }

    /** Net contracts held in [ticker]: positive = Yes (Up), negative = No (Down). */
    open suspend fun position(ticker: String): Double {
        val root = call("GET", "/portfolio/positions?ticker=${enc(ticker)}&count_filter=position").obj() ?: return 0.0
        val p = root.a("market_positions")?.mapNotNull { it.obj() }?.firstOrNull { it.str("ticker") == ticker } ?: return 0.0
        return p.str("position_fp")?.toDoubleOrNull() ?: p.dbl("position") ?: 0.0
    }

    /**
     * The order response says how many contracts filled; the per-fill prices and fees
     * come from the fills list, which updates a moment later. If it has not caught up
     * after a few tries, the order's own totals are used.
     */
    private suspend fun withFills(base: LiveFill, side: Side): LiveFill {
        if (base.filled == 0) return base
        repeat(4) { attempt ->
            val fills = runCatching { call("GET", "/portfolio/fills?order_id=${enc(base.orderId)}&limit=100") }.getOrNull()
                ?.obj()?.a("fills")?.mapNotNull { it.obj() }.orEmpty()
            val count = fills.sumOf { countOf(it) }
            if (fills.isNotEmpty() && count >= base.filled) {
                val notional = fills.sumOf { f ->
                    val px = f.str(if (side == Side.UP) "yes_price_dollars" else "no_price_dollars")?.let(::bd) ?: BigDecimal.ZERO
                    px.multiply(BigDecimal.valueOf(countOf(f).toLong())).movePointRight(4).setScale(0, RoundingMode.HALF_UP).toLong()
                }
                val fee = fills.sumOf { f -> f.str("fee_cost")?.let(::dollarsCc) ?: 0L }
                return base.copy(notionalCc = notional, feeCc = fee, avgPrice = avg(notional, base.filled))
            }
            delay(300L * (attempt + 1))
        }
        return base
    }

    companion object {
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun bd(s: String) = BigDecimal(s.trim())

        fun priceDollars(m: Milli): String = BigDecimal.valueOf(m.toLong()).movePointLeft(3).setScale(4).toPlainString()

        fun dollarsCc(s: String): Cc = bd(s).movePointRight(4).setScale(0, RoundingMode.HALF_UP).toLong()

        private fun countOf(it: JsonObject): Int =
            (it.str("count_fp")?.toDoubleOrNull() ?: it.dbl("count") ?: 0.0).toInt()

        private fun avg(notionalCc: Cc, n: Int): Milli = if (n == 0) 0 else Math.round(notionalCc / 10.0 / n).toInt()

        /** Order totals; for sells "fill cost" is taken as the proceeds at our side's price. */
        fun parseOrder(o: JsonObject, side: Side, limit: Milli): LiveFill {
            val filled = (o.str("fill_count_fp")?.toDoubleOrNull() ?: o.dbl("fill_count") ?: 0.0).toInt()
            val cost = listOfNotNull(o.str("taker_fill_cost_dollars"), o.str("maker_fill_cost_dollars")).sumOf(::dollarsCc)
            val fee = listOfNotNull(o.str("taker_fees_dollars"), o.str("maker_fees_dollars")).sumOf(::dollarsCc)
            val notional = if (cost > 0) cost else filled.toLong() * limit * 10
            return LiveFill(
                orderId = o.str("order_id") ?: error("Order has no id"),
                clientOrderId = o.str("client_order_id") ?: "",
                status = o.str("status") ?: "",
                filled = filled,
                avgPrice = if (filled > 0) avg(notional, filled) else limit,
                notionalCc = if (filled > 0) notional else 0,
                feeCc = fee,
            )
        }
    }
}

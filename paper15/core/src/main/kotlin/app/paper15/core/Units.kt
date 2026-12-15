package app.paper15.core

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs

/*
 * Units used everywhere so that no money math touches floating point:
 *
 *  - Prices are Int "milli-dollars" (tenths of a cent). Kalshi quotes KXBTC15M on a
 *    tapered deci-cent grid (0.001 steps below 10c and above 90c, 0.01 in between),
 *    so 1/1000 of a dollar represents every possible price exactly. 870 = 87.0c = 87%.
 *  - Money is Long "centicents" ($0.0001), the precision Kalshi keeps direct-member
 *    balances at. 1 milli-dollar = 10 centicents; a $1 payout = 10_000 centicents.
 */
typealias Milli = Int
typealias Cc = Long

const val CC_PER_DOLLAR: Long = 10_000L
const val CC_PER_MILLI: Long = 10L
const val PAYOUT_MILLI: Int = 1000

object Units {
    fun dollarsToCc(d: Double): Cc = BigDecimal.valueOf(d).movePointRight(4).setScale(0, RoundingMode.HALF_UP).toLong()
    fun ccToDollars(cc: Cc): Double = cc / CC_PER_DOLLAR.toDouble()

    /** Parses Kalshi's "0.8700" style dollar strings into milli-dollars. */
    fun parseMilli(s: String?): Milli? {
        if (s.isNullOrBlank()) return null
        return try {
            BigDecimal(s).movePointRight(3).setScale(0, RoundingMode.HALF_UP).toInt()
        } catch (_: NumberFormatException) {
            null
        }
    }

    fun pctToMilli(pct: Double): Milli = Math.round(pct * 10).toInt()
}

object Fmt {
    private val L = Locale.US

    /** 870 -> "87%", 915 -> "91.5%" (sub-cent prices only exist near the edges). */
    fun pct(m: Milli?): String {
        if (m == null) return "--"
        return if (m % 10 == 0) "${m / 10}%" else String.format(L, "%.1f%%", m / 10.0)
    }

    fun cents(m: Milli?): String {
        if (m == null) return "--"
        return if (m % 10 == 0) "${m / 10}¢" else String.format(L, "%.1f¢", m / 10.0)
    }

    /** $1,234.56 ; shows sub-cent digits only when they exist and [exact] is set. */
    fun money(cc: Cc, exact: Boolean = false): String {
        val neg = cc < 0
        val a = abs(cc)
        val body = if (exact && a % 100 != 0L) {
            String.format(L, "%,.4f", a / 10_000.0)
        } else {
            String.format(L, "%,.2f", BigDecimal.valueOf(a).movePointLeft(4).setScale(2, RoundingMode.HALF_UP))
        }
        return (if (neg) "-$" else "$") + body
    }

    fun signedMoney(cc: Cc, exact: Boolean = false): String =
        if (cc > 0) "+" + money(cc, exact) else money(cc, exact)

    fun usd(d: Double?, decimals: Int = 2): String =
        if (d == null) "--" else String.format(L, "$%,.${decimals}f", d)

    fun signedUsd(d: Double): String = (if (d >= 0) "+" else "-") + String.format(L, "$%,.2f", abs(d))

    /** Rough duration: "45 s", "12 min", "1 h 20 min". */
    fun duration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        if (s < 60) return "$s s"
        val min = (s + 30) / 60
        return when {
            min < 60 -> "$min min"
            min % 60 == 0L -> "${min / 60} h"
            else -> "${min / 60} h ${min % 60} min"
        }
    }

    fun countdown(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return String.format(L, "%d:%02d", s / 60, s % 60)
    }
}

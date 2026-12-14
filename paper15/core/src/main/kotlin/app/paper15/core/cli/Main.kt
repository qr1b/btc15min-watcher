package app.paper15.core.cli

import app.paper15.core.AutoConfig
import app.paper15.core.CC_PER_DOLLAR
import app.paper15.core.FeeModel
import app.paper15.core.Fmt
import app.paper15.core.backtest.BacktestResult
import app.paper15.core.backtest.Backtester
import app.paper15.core.backtest.HistoryLoader
import app.paper15.core.backtest.MemoryHistoryCache
import app.paper15.core.net.CoinbaseApi
import app.paper15.core.net.KalshiApi
import kotlinx.coroutines.runBlocking
import java.time.Instant

/**
 * Developer harness over the same code the app runs:
 *   live            parse the current KXBTC15M market, book, BTC and a settled result
 *   backtest [days] the 85-90% / <=4 min / $40 cushion comparison, $20 stop vs no stop
 */
fun main(args: Array<String>) = runBlocking {
    when (args.firstOrNull() ?: "live") {
        "live" -> live()
        "backtest" -> backtest(args.getOrNull(1)?.toLongOrNull() ?: 7)
        else -> println("usage: live | backtest [days]")
    }
}

private suspend fun live() {
    val k = KalshiApi()
    val cb = CoinbaseApi()
    val series = k.series()
    println("series        ${series.ticker} \"${series.title}\" fee_type=${series.feeType} fee_multiplier=${series.feeMultiplier}")
    val m = k.openMarkets().first()
    val now = Instant.now().epochSecond
    println("open market   ${m.ticker}  \"${m.title}\"  status=${m.status}")
    println("close_time    ${Instant.ofEpochSecond(m.closeTs)}  (${Fmt.countdown(m.closeTs - now)} left)")
    println("price to beat ${Fmt.usd(m.strike)}")
    println("rules         ${m.rulesPrimary}")
    val q = k.orderBook(m.ticker)
    println("order book    Up  bid ${Fmt.pct(q.yesBid)} ask ${Fmt.pct(q.yesAsk)} | Down bid ${Fmt.pct(q.noBid)} ask ${Fmt.pct(q.noAsk)}")
    println("payload (lags) yes bid ${Fmt.pct(m.payloadYesBid)} ask ${Fmt.pct(m.payloadYesAsk)}")
    val btc = cb.spot()
    val dist = btc - (m.strike ?: btc)
    println("coinbase BTC  ${Fmt.usd(btc)}  ${Fmt.signedUsd(dist)} ${if (dist >= 0) "above" else "below"}")
    val fees = series.feeModel(FeeModel.PRECISION_DIRECT)
    q.yesAsk?.let { println("fee check     buy 100 Up @ ${Fmt.cents(it)} -> fee ${Fmt.money(fees.buyFee(100, it), exact = true)} (model ${fees.modelFeeDollars(100, it).toPlainString()})") }
    val settled = k.settledMarkets(now - 3600, now).last()
    println("last settled  ${settled.ticker} strike ${Fmt.usd(settled.strike)} expiration_value ${settled.expirationValue} result=${settled.result?.kalshi} (${settled.result?.label})")
}

private suspend fun backtest(days: Long) {
    val k = KalshiApi()
    val fees = k.series().feeModel(FeeModel.PRECISION_DIRECT)
    val to = Instant.now().epochSecond
    val from = to - days * 86_400
    val loader = HistoryLoader(k, CoinbaseApi(), MemoryHistoryCache())
    var lastStage = ""
    val t0 = System.currentTimeMillis()
    val markets = loader.load(from, to) { p -> if (p.stage != lastStage) { lastStage = p.stage; println("  .. ${p.stage}") } }
    val bars = markets.sumOf { it.bars.size }
    val withBtc = markets.sumOf { m -> m.bars.count { it.btc != null } }
    println("loaded ${markets.size} settled markets, $bars minute bars ($withBtc with BTC) in ${(System.currentTimeMillis() - t0) / 1000}s")
    println("window ${Instant.ofEpochSecond(markets.first().closeTs)} .. ${Instant.ofEpochSecond(markets.last().closeTs)}")
    val up = markets.count { it.result == app.paper15.core.Side.UP }
    println("results: Up ${up}, Down ${markets.size - up}")

    val base = AutoConfig(
        oddsEnabled = true, oddsMin = 850, oddsMax = 900,
        timeEnabled = true, maxSecondsLeft = 240,
        cushionEnabled = true, cushionUsd = 40.0,
        sizeDollarsCc = 50 * CC_PER_DOLLAR, maxEntriesPerMarket = 1,
        stopLossEnabled = true, stopLossCc = 20 * CC_PER_DOLLAR,
    )
    val bt = Backtester(fees)
    val start = 1000 * CC_PER_DOLLAR
    report("85-90% / <=4:00 / \$40 cushion / \$20 stop", bt.run(markets, base, start))
    report("85-90% / <=4:00 / \$40 cushion / no stop", bt.run(markets, base.copy(stopLossEnabled = false), start))
}

private fun report(name: String, r: BacktestResult) {
    val s = r.stats
    println()
    println("== $name  (\$50 per entry incl. fees, 1 entry/market, side = winning, \$1,000 start)")
    println("trades ${s.trades}  wins ${s.wins}  losses ${s.losses}  win rate ${"%.1f".format(s.winRate * 100)}%")
    println("net ${Fmt.signedMoney(s.netCc)}  ROI ${"%.2f".format(s.roi * 100)}%  max drawdown ${Fmt.money(s.maxDrawdownCc)}")
    println("avg win ${Fmt.signedMoney(s.avgWinCc)}  avg loss ${Fmt.signedMoney(s.avgLossCc)}  best ${Fmt.signedMoney(s.bestCc)}  worst ${Fmt.signedMoney(s.worstCc)}")
    println("avg entry ${"%.1f".format(s.avgEntry * 100)}c  break-even win rate ${"%.1f".format(s.breakEvenWinRate * 100)}%")
    val byReason = r.trades.groupBy { it.exitReason }.mapValues { (_, v) -> "${v.size} (${Fmt.signedMoney(v.sumOf { it.pnlCc })})" }
    println("exits $byReason  fees paid ${Fmt.money(r.trades.sumOf { it.entryFeeCc + it.exitFeeCc })}")
}

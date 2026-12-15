package app.paper15.core.cli

import app.paper15.core.AutoConfig
import app.paper15.core.CC_PER_DOLLAR
import app.paper15.core.FeeModel
import app.paper15.core.Fmt
import app.paper15.core.backtest.Axis
import app.paper15.core.backtest.BacktestResult
import app.paper15.core.backtest.Optimizer
import app.paper15.core.backtest.OptimizerRow
import app.paper15.core.backtest.OptimizerSpec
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
        "validate" -> validate(args.getOrNull(1)?.toLongOrNull() ?: 60, args.getOrNull(2)?.toLongOrNull() ?: 30)
        "optimize" -> optimize(args.getOrNull(1)?.toLongOrNull() ?: 30, args.getOrNull(2)?.toDoubleOrNull() ?: 0.3)
        "bench" -> bench(args.getOrNull(1)?.toLongOrNull() ?: 30)
        else -> println("usage: live | backtest [days] | optimize [days] [holdout] | validate [fromDaysAgo] [toDaysAgo] | bench [days]")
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

/** Wide grid search with a chronological holdout; prints what holds up on unseen days. */
private suspend fun optimize(days: Long, holdout: Double) {
    val k = KalshiApi()
    val fees = k.series().feeModel(FeeModel.PRECISION_DIRECT)
    val to = Instant.now().epochSecond
    val t0 = System.currentTimeMillis()
    val markets = HistoryLoader(k, CoinbaseApi(), MemoryHistoryCache()).load(to - days * 86_400, to)
    val split = Optimizer.split(markets, holdout)
    println("loaded ${markets.size} markets in ${(System.currentTimeMillis() - t0) / 1000}s")
    println("train ${split.train.size} markets ${day(split.train.first().closeTs)} .. ${day(split.train.last().closeTs)}")
    println("test  ${split.test.size} markets ${day(split.test.first().closeTs)} .. ${day(split.test.last().closeTs)}")

    val base = AutoConfig(sizeDollarsCc = 50 * CC_PER_DOLLAR, maxEntriesPerMarket = 1)
    val spec = OptimizerSpec(
        oddsMinPct = Axis(70.0, 90.0, 5.0),
        oddsMaxPct = Axis(89.0, 99.0, 5.0),
        minutesLeft = Axis(1.0, 9.0, 2.0),
        cushionUsd = Axis(0.0, 80.0, 20.0),
        stopLossUsd = Axis(10.0, 30.0, 10.0), includeNoStop = true,
        gapUsd = Axis(0.0, 30.0, 10.0), searchGap = true, includeNoGap = true,
        holdout = holdout,
    )
    val t1 = System.currentTimeMillis()
    var last = 0
    val rows = Optimizer(fees).run(markets, spec, base, 1000 * CC_PER_DOLLAR) { d, t ->
        val pct = d * 10 / t
        if (pct > last) { last = pct; println("  .. ${pct * 10}% ($d/$t)") }
    }
    println("searched ${rows.size} combinations in ${(System.currentTimeMillis() - t1) / 1000}s")

    fun line(r: OptimizerRow): String {
        val c = r.result.config
        val tr = r.result.stats
        val te = r.test?.stats
        val rules = "${Fmt.pct(c.oddsMin)}-${Fmt.pct(c.oddsMax)} <=${Fmt.countdown(c.maxSecondsLeft.toLong())} " +
            "cush ${if (c.cushionEnabled) "$" + c.cushionUsd.toLong() else "off"} " +
            "stop ${if (c.stopLossEnabled) "$" + c.stopLossCc / CC_PER_DOLLAR else "off"} " +
            "gap ${if (c.gapEnabled) "$" + c.gapUsd.toLong() else "off"}" +
            (if (c.lateExitEnabled) " late \$${c.lateExitUsd.toLong()}@${c.lateExitSecondsLeft}s" else "") +
            (if (c.takeProfitEnabled) " tp ${Fmt.money(c.takeProfitCc)}" else "")
        return "%-52s train %4d tr %5.1f%% %10s | test %3d tr %5.1f%% %10s dd %s".format(
            rules, tr.trades, tr.winRate * 100, Fmt.signedMoney(tr.netCc),
            te?.trades ?: 0, (te?.winRate ?: 0.0) * 100, te?.let { Fmt.signedMoney(it.netCc) } ?: "-", te?.let { Fmt.money(it.maxDrawdownCc) } ?: "-",
        )
    }
    val reliable = rows.filter { it.reliable }
    println()
    println("== Top 15 by TRAIN net (min 30 train trades) and how they did on the held-out days")
    reliable.take(15).forEach { println(line(it)) }
    val heldUp = reliable.filter { it.heldUp }
    println()
    println("${heldUp.size} of ${reliable.size} reliable settings made money on both parts (test >= ${OptimizerRow.MIN_TEST_TRADES} trades)")
    val top50 = reliable.take(50)
    println("of the top 50 by train, ${top50.count { (it.test?.stats?.netCc ?: 0) > 0 }} were profitable on test; " +
        "median test net ${Fmt.signedMoney(top50.mapNotNull { it.test?.stats?.netCc }.sorted().let { if (it.isEmpty()) 0 else it[it.size / 2] })}")
    println()
    println("== Robust candidates: profitable on both, ranked by the WORSE of train/test per trade")
    heldUp.sortedByDescending { minOf(it.result.stats.netCc / it.result.stats.trades, it.test!!.stats.netCc / it.test.stats.trades) }
        .take(10).forEach { println(line(it)) }
    println()
    println("== Baseline 85-90% <=4:00 \$40 cushion (same split)")
    val bt = Backtester(fees)
    for ((name, cfg) in listOf(
        "\$20 stop" to base.copy(stopLossEnabled = true, stopLossCc = 20 * CC_PER_DOLLAR),
        "no stop" to base.copy(stopLossEnabled = false),
    )) {
        val r = OptimizerRow(bt.run(split.train, cfg, 1000 * CC_PER_DOLLAR), bt.run(split.test, cfg, 1000 * CC_PER_DOLLAR))
        println("baseline $name: " + line(r))
    }
}

/**
 * Times the data load and the 7,000-combination optimizer grid. History is kept in
 * build/history-cache.json, so the second run measures the cached path like the app's.
 */
private suspend fun bench(days: Long) {
    val k = KalshiApi()
    val fees = k.series().feeModel(FeeModel.PRECISION_DIRECT)
    // Whole 15-minute periods, so a re-run inside the same period reuses the cache.
    val to = Instant.now().epochSecond / 900 * 900
    val cache = FileHistoryCache(java.io.File("build/history-cache.json")).restore()
    val t0 = System.currentTimeMillis()
    val seen = HashSet<String>()
    val markets = HistoryLoader(k, CoinbaseApi(), cache).load(to - days * 86_400, to) { p ->
        if (seen.add(p.stage) || p.done == p.total) println("  +${System.currentTimeMillis() - t0} ms  ${p.stage} ${p.done}/${p.total}")
    }
    val loadMs = System.currentTimeMillis() - t0
    cache.save()
    println("load     ${markets.size} markets, ${markets.sumOf { it.bars.size }} bars in ${loadMs} ms")
    val spec = OptimizerSpec(
        oddsMinPct = Axis(70.0, 90.0, 5.0), oddsMaxPct = Axis(89.0, 99.0, 5.0),
        minutesLeft = Axis(1.0, 9.0, 2.0), cushionUsd = Axis(0.0, 80.0, 20.0),
        stopLossUsd = Axis(10.0, 30.0, 10.0), includeNoStop = true,
        gapUsd = Axis(0.0, 30.0, 10.0), searchGap = true, includeNoGap = true, holdout = 0.3,
    )
    val base = AutoConfig(sizeDollarsCc = 50 * CC_PER_DOLLAR, maxEntriesPerMarket = 1)
    var rows = Optimizer(fees).run(markets, spec, base, 1000 * CC_PER_DOLLAR)
    val t1 = System.currentTimeMillis()
    val cpu0 = java.lang.management.ManagementFactory.getThreadMXBean().let { mx -> mx.allThreadIds.sumOf { mx.getThreadCpuTime(it).coerceAtLeast(0) } }
    rows = Optimizer(fees).run(markets, spec, base, 1000 * CC_PER_DOLLAR)
    val optMs = System.currentTimeMillis() - t1
    val cpu1 = java.lang.management.ManagementFactory.getThreadMXBean().let { mx -> mx.allThreadIds.sumOf { mx.getThreadCpuTime(it).coerceAtLeast(0) } }
    println("cpu      ${(cpu1 - cpu0) / 1_000_000} ms across threads (second run, JIT warm)")
    println("optimize ${rows.size} combinations in ${optMs} ms (${"%.2f".format(optMs.toDouble() / rows.size)} ms each)")
    // Fingerprint, to check a faster engine gives identical results.
    val fp = rows.sumOf { (it.result.stats.netCc * 31 + it.result.stats.trades) xor ((it.test?.stats?.netCc ?: 0) * 17) }
    println("fingerprint $fp  top ${rows.first().result.stats.netCc} / ${rows.first().result.stats.trades} trades")
    // Spot-check the fast replay against the plain one on real data.
    val sample = spec.grid(base).shuffled(java.util.Random(7)).take(25)
    val bt = Backtester(fees)
    val ref = app.paper15.core.backtest.ReferenceBacktester(fees)
    val mismatches = sample.count { cfg -> bt.run(markets, cfg, 1000 * CC_PER_DOLLAR).trades != ref.trades(markets, cfg, 1000 * CC_PER_DOLLAR) }
    println("check    fast vs plain replay on ${sample.size} random settings: ${if (mismatches == 0) "identical" else "$mismatches MISMATCHED"}")
}

/** Runs fixed candidate rules on an older window that no search has seen. */
private suspend fun validate(fromDaysAgo: Long, toDaysAgo: Long) {
    val k = KalshiApi()
    val fees = k.series().feeModel(FeeModel.PRECISION_DIRECT)
    val now = Instant.now().epochSecond
    val markets = HistoryLoader(k, CoinbaseApi(), MemoryHistoryCache()).load(now - fromDaysAgo * 86_400, now - toDaysAgo * 86_400)
    println("unseen window: ${markets.size} markets ${day(markets.first().closeTs)} .. ${day(markets.last().closeTs)}")
    val base = AutoConfig(sizeDollarsCc = 50 * CC_PER_DOLLAR, maxEntriesPerMarket = 1, stopLossEnabled = false)
    val c = listOf(
        "A 90-94% <=3:00 \$40 cush, gap \$0" to base.copy(oddsMin = 900, oddsMax = 940, maxSecondsLeft = 180, cushionUsd = 40.0, gapEnabled = true, gapUsd = 0.0),
        "B 90-94% <=3:00 \$60 cush, gap \$0" to base.copy(oddsMin = 900, oddsMax = 940, maxSecondsLeft = 180, cushionUsd = 60.0, gapEnabled = true, gapUsd = 0.0),
        "C 80-94% <=3:00 \$60 cush, gap \$0" to base.copy(oddsMin = 800, oddsMax = 940, maxSecondsLeft = 180, cushionUsd = 60.0, gapEnabled = true, gapUsd = 0.0),
        "D 90-94% <=3:00 \$40 cush, no gap" to base.copy(oddsMin = 900, oddsMax = 940, maxSecondsLeft = 180, cushionUsd = 40.0),
        "Top-by-train 80-99% <=3:00 \$80 cush" to base.copy(oddsMin = 800, oddsMax = 990, maxSecondsLeft = 180, cushionUsd = 80.0),
        "Baseline 85-90% <=4:00 \$40, \$20 stop" to base.copy(stopLossEnabled = true, stopLossCc = 20 * CC_PER_DOLLAR),
    )
    val bt = Backtester(fees)
    for ((name, cfg) in c) {
        val s = bt.run(markets, cfg, 1000 * CC_PER_DOLLAR).stats
        println("%-40s %4d tr  win %5.1f%%  net %10s  dd %9s  avg win %s  avg loss %s  break-even %.1f%%".format(
            name, s.trades, s.winRate * 100, Fmt.signedMoney(s.netCc), Fmt.money(s.maxDrawdownCc),
            Fmt.signedMoney(s.avgWinCc), Fmt.signedMoney(s.avgLossCc), s.breakEvenWinRate * 100))
    }
}

private fun day(ts: Long) = Instant.ofEpochSecond(ts).toString().take(16)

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

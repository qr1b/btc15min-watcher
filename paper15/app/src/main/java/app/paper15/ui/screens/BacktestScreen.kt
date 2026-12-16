package app.paper15.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.paper15.R
import app.paper15.core.AutoConfig
import app.paper15.core.CC_PER_DOLLAR
import app.paper15.core.Cc
import app.paper15.core.ExitReason
import app.paper15.core.Fmt
import app.paper15.core.Side
import app.paper15.core.backtest.Axis
import app.paper15.core.backtest.OptimizerRow
import app.paper15.core.backtest.OptimizerSpec
import app.paper15.ui.MainViewModel
import app.paper15.ui.components.AccentButton
import app.paper15.ui.components.Cell
import app.paper15.ui.components.Disclosure
import app.paper15.ui.components.Panel
import app.paper15.ui.components.SwitchRow
import app.paper15.ui.components.Hairline
import app.paper15.ui.components.LineChart
import app.paper15.ui.components.MetricPair
import app.paper15.ui.components.Note
import app.paper15.ui.components.NumberField
import app.paper15.ui.components.QuietButton
import app.paper15.ui.components.SectionLabel
import app.paper15.ui.components.Segmented
import app.paper15.ui.components.Tag
import app.paper15.ui.components.pnlColor
import app.paper15.ui.theme.P
import app.paper15.ui.theme.Space
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val DAY = DateTimeFormatter.ofPattern("MMM d").withZone(ZoneId.systemDefault())
private val WHEN = DateTimeFormatter.ofPattern("MMM d h:mm a").withZone(ZoneId.systemDefault())

fun describe(a: AutoConfig): String = buildList {
    add(if (a.oddsEnabled) "${Fmt.pct(a.oddsMin)}-${Fmt.pct(a.oddsMax)}" else "any odds")
    add(if (a.timeEnabled) "last ${Fmt.countdown(a.maxSecondsLeft.toLong())}" else "any time")
    add(if (a.cushionEnabled) "${Fmt.usd(a.cushionUsd, 0)} cushion" else "no cushion")
    add(if (a.stopLossEnabled) "${Fmt.money(a.stopLossCc)} stop" else "no stop")
    if (a.gapEnabled) add("${Fmt.usd(a.gapUsd, 0)} gap exit")
    if (a.lateExitEnabled) add("sell if ${Fmt.usd(a.lateExitUsd, 0)} past with ${Fmt.countdown(a.lateExitSecondsLeft.toLong())} left")
    if (a.takeProfitEnabled) add("${Fmt.money(a.takeProfitCc)} target")
    if (a.stopAfterLoss) add("stop after a loss")
}.joinToString("  ·  ")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BacktestScreen(bt: BacktestViewModel, vm: MainViewModel, onBack: () -> Unit) {
    val ui by bt.ui.collectAsStateWithLifecycle()
    val dl by bt.download.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf(false) }
    var showAllTrades by remember { mutableStateOf(false) }
    val pal = P.palette
    val on = MaterialTheme.colorScheme.onSurface
    fun col(cc: Cc) = pnlColor(cc, pal.up, pal.down, on)

    if (picking) {
        val st = rememberDateRangePickerState()
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(onClick = {
                    val a = st.selectedStartDateMillis
                    val b = st.selectedEndDateMillis ?: a
                    if (a != null && b != null) bt.setCustom(a / 1000, b / 1000 + 86_399)
                    picking = false
                }) { Text("Use range") }
            },
            dismissButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        ) { DateRangePicker(st, Modifier.height(480.dp)) }
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = Space.m)) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = Space.s), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), "Back", Modifier.size(22.dp)) }
                Text("Backtest", style = MaterialTheme.typography.headlineMedium)
            }
            Disclosure("How backtests work") {
            Note(
                "Replays settled KXBTC15M markets through the same rule engine, fills and fees as the live bot, settled on " +
                    "Kalshi's real result. Limits: decisions use 1-minute candle closes (moves inside a minute, including " +
                    "through a stop, are missed; fills assume enough size at the top of book), and the cushion uses Coinbase " +
                    "1-minute closes as a proxy for CF Benchmarks' BRTI.",
            )
            }
            Hairline()

            SectionLabel("Range")
            Segmented(RangeChoice.entries, ui.range, { it.label }, { r -> if (r == RangeChoice.CUSTOM) picking = true else bt.setRange(r) }, Modifier.fillMaxWidth())
            if (ui.range == RangeChoice.CUSTOM && ui.customFrom != null) {
                Note("${DAY.format(Instant.ofEpochSecond(ui.customFrom!!))} to ${DAY.format(Instant.ofEpochSecond(ui.customTo!!))}")
            }
            Note("${ui.cachedMarkets} markets cached on this device. Cached data loads instantly.")
            if (ui.range == RangeChoice.D90 || ui.range == RangeChoice.Y1 || ui.range == RangeChoice.CUSTOM) {
                Note(
                    "First download of older months is slow (about 10 min per month, 2 h for a year). " +
                        "It runs in the background and only happens once.",
                )
            }

            SectionLabel("Rules from the Auto tab")
            Panel {
            Text(describe(settings.auto), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(Space.xs))
            Text(
                "Size ${if (settings.auto.sizeMode.name == "DOLLARS") Fmt.money(settings.auto.sizeDollarsCc) else "${settings.auto.sizeContracts} ct"}" +
                    "  ·  ${settings.auto.maxEntriesPerMarket} entry/market  ·  ${settings.auto.sideMode.label}  ·  start ${Fmt.money(settings.startingCashCc)}",
                style = MaterialTheme.typography.bodySmall, color = pal.muted,
            )
            }
            Spacer(Modifier.height(Space.m))
            AccentButton("Run backtest", { bt.runBacktest() }, Modifier.fillMaxWidth(), enabled = ui.loading == null && !ui.optimizing)
            if (!ui.optimizing) LoadingPanel(ui.loading, dl) { bt.cancel() }
            ui.error?.let { Note("Error: $it") }
        }

        ui.result?.let { r ->
            val s = r.stats
            item {
                SectionLabel("Result  ·  ${r.markets} markets")
                Text(Fmt.signedMoney(s.netCc), style = MaterialTheme.typography.displaySmall, color = col(s.netCc))
                Text("ROI ${"%.2f".format(s.roi * 100)}%  ·  ${s.trades} trades", style = MaterialTheme.typography.bodySmall, color = pal.muted)
                r.stoppedAtTs?.let { ts ->
                    Note("Stopped after the first loss, ${WHEN.format(Instant.ofEpochSecond(ts))}. Nothing after that was traded (Stop after a loss is on).")
                }
                Spacer(Modifier.height(Space.m))
                LineChart(
                    listOf(0.0) + s.curve.map { it.second / CC_PER_DOLLAR.toDouble() }, Modifier.fillMaxWidth().height(160.dp),
                    label = { Fmt.signedUsd(it) }, empty = "No trades in this range",
                )
                Spacer(Modifier.height(Space.s))
                Hairline()
                MetricPair("Win rate" to "${"%.1f".format(s.winRate * 100)}%", "Break-even win rate" to "${"%.1f".format(s.breakEvenWinRate * 100)}%",
                    if (s.trades > 0 && s.winRate >= s.breakEvenWinRate) pal.up else if (s.trades > 0) pal.down else on)
                MetricPair("Average win" to Fmt.signedMoney(s.avgWinCc), "Average loss" to Fmt.signedMoney(s.avgLossCc), col(s.avgWinCc), col(s.avgLossCc))
                MetricPair("Max drawdown" to Fmt.money(s.maxDrawdownCc), "Avg entry" to "${"%.1f".format(s.avgEntry * 100)}%")
                if (s.trades in 1 until OptimizerRow.MIN_TRADES) Note("Only ${s.trades} trades: too few to trust.")
                SectionLabel("Trades")
            }
            val list = r.trades.asReversed().let { if (showAllTrades) it else it.take(20) }
            itemsIndexed(list) { _, t ->
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tag(t.side.label, if (t.side == Side.UP) pal.up else pal.down)
                    Spacer(Modifier.width(Space.s))
                    Column(Modifier.weight(1f)) {
                        Text(WHEN.format(Instant.ofEpochSecond(t.entryTs)), style = MaterialTheme.typography.bodySmall)
                        Text(
                            "${t.contracts} ct ${Fmt.pct(t.entryPrice)} → " +
                                if (t.exitReason == ExitReason.SETTLED) "settled" else "${Fmt.pct(t.exitPrice)} ${t.exitReason.label.lowercase()}",
                            style = MaterialTheme.typography.bodySmall, color = pal.muted,
                        )
                    }
                    Text(Fmt.signedMoney(t.pnlCc), style = MaterialTheme.typography.titleSmall, color = col(t.pnlCc))
                }
                Hairline()
            }
            if (!showAllTrades && r.trades.size > 20) {
                item { TextButton(onClick = { showAllTrades = true }) { Text("Show all ${r.trades.size} trades") } }
            }
        }

        item {
            SectionLabel("Optimizer")
            Note("Tries many versions of your rules and ranks them. Size, side and entries come from the Auto tab.")
            Spacer(Modifier.height(Space.s))
            Text("Search size", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(Space.s))
            Segmented(
                SearchSize.entries, ui.searchSize, { it?.label ?: "" }, { it?.let(bt::setSearchSize) }, Modifier.fillMaxWidth(),
            )
            Note(ui.searchSize?.blurb ?: "Custom ranges (set below).")

            Spacer(Modifier.height(Space.m))
            Text("Exit rules to try", style = MaterialTheme.typography.titleSmall)
            Text("Each is tried at a few levels and switched off.", style = MaterialTheme.typography.bodySmall, color = pal.muted)
            Spacer(Modifier.height(Space.xs))
            SwitchLine("Stop loss", ui.spec.searchStop) { v -> bt.setSpec { it.copy(searchStop = v) } }
            SwitchLine("Gap exit", ui.spec.searchGap) { v -> bt.setSpec { it.copy(searchGap = v) } }
            SwitchLine("Last-minute exit", ui.spec.searchLateExit) { v -> bt.setSpec { it.copy(searchLateExit = v) } }
            SwitchLine("Take profit", ui.spec.searchTakeProfit) { v -> bt.setSpec { it.copy(searchTakeProfit = v) } }

            Spacer(Modifier.height(Space.s))
            Hairline()
            SwitchLine("Check on unseen days", ui.spec.holdout > 0) { v -> bt.setSpec { it.copy(holdout = if (v) 0.3 else 0.0) } }
            Note(
                if (ui.spec.holdout > 0) "Tunes on the first ${(100 - ui.spec.holdout * 100).toInt()}% of the dates, then tests on the last " +
                    "${(ui.spec.holdout * 100).toInt()}%. Rules that only win on the first part were probably luck."
                else "Off: results are scored on the same days they were tuned on, so the top rows look better than they are.",
            )

            CustomizeRanges(ui.spec) { f -> bt.setSpec(custom = true, f = f) }

            val combos = remember(ui.spec) { ui.spec.grid(AutoConfig()).size }
            Spacer(Modifier.height(Space.s))
            Text(
                "%,d combinations".format(combos) + if (combos > MAX_COMBOS) "  ·  too many, use a smaller search" else "",
                style = MaterialTheme.typography.bodySmall, color = if (combos > MAX_COMBOS) pal.down else pal.muted,
            )
            Spacer(Modifier.height(Space.s))
            if (ui.optimizing) {
                val (d, t) = ui.optProgress ?: (0 to combos)
                if (ui.loading != null) {
                    LoadingPanel(ui.loading, dl, stopLabel = null) { bt.cancel() }
                } else {
                    LinearProgressIndicator(progress = { if (t == 0) 0f else d / t.toFloat() }, Modifier.fillMaxWidth())
                    Note("%,d of %,d".format(d, t))
                }
                QuietButton("Cancel", { bt.cancel() }, Modifier.fillMaxWidth())
            } else {
                AccentButton("Run optimizer", { bt.runOptimizer() }, Modifier.fillMaxWidth(), enabled = combos in 1..MAX_COMBOS && ui.loading == null)
            }
            if (ui.rows.isNotEmpty()) {
                Spacer(Modifier.height(Space.m))
                val tested = ui.rows.any { it.test != null }
                if (tested) {
                    val held = ui.rows.count { it.reliable && it.heldUp }
                    Text(
                        "$held of ${ui.rows.count { it.reliable }} settings with 30+ trades made money on both parts.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(Space.s))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Rank by", style = MaterialTheme.typography.bodySmall, color = pal.muted)
                        Spacer(Modifier.width(Space.m))
                        Segmented(listOf(false, true), ui.rankByTest, { if (it) "Test result" else "Training result" }, { bt.setRankByTest(it) }, Modifier.weight(1f))
                    }
                    if (ui.rankByTest) Note("Picking the best test row re-uses the test days for choosing, which overfits them too. Prefer rows that do well on both.")
                }
                Spacer(Modifier.height(Space.s))
                Hairline()
            }
        }
        itemsIndexed(ui.sortedRows.take(100)) { i, row -> OptRow(i + 1, row, onApply = { bt.apply(row); vm.toast("Applied to Auto settings") }) }
        item {
            if (ui.rows.isNotEmpty()) Note("Rows under ${OptimizerRow.MIN_TRADES} trades are flagged: too few to tell skill from luck, and the best of many settings on the same data is likely overfit.")
            Spacer(Modifier.height(Space.m))
            if (ui.cachedMarkets > 0) QuietButton("Clear cached data", { bt.clearCache() }, Modifier.fillMaxWidth(), color = pal.muted)
            Spacer(Modifier.height(Space.xl))
        }
    }
}

/** Progress for a history load: a determinate bar with time left while downloading. */
@Composable
private fun LoadingPanel(label: String?, dl: app.paper15.data.DownloadState, stopLabel: String? = "Stop download", onStop: () -> Unit) {
    if (label == null && !dl.running) return
    Spacer(Modifier.height(Space.s))
    val f = dl.fraction
    if (dl.running && f != null) LinearProgressIndicator(progress = { f }, Modifier.fillMaxWidth())
    else LinearProgressIndicator(Modifier.fillMaxWidth())
    if (dl.running) {
        val eta = dl.etaSec(System.currentTimeMillis())
        Note(
            buildString {
                append(dl.stage)
                if (dl.total > 1) append("  ·  ${dl.done} of ${dl.total}")
                if (eta != null) append("  ·  about ${Fmt.duration(eta)} left")
            },
        )
        if (dl.stage.contains("candles")) Note("Keeps going if you leave the app. If you stop, what's downloaded so far stays cached.")
        if (stopLabel != null) QuietButton(stopLabel, onStop, Modifier.fillMaxWidth())
    } else if (label != null) {
        Note(label)
    }
}

private const val MAX_COMBOS = 50_000

/** The detailed ranges, folded away: most people only need the presets above. */
@Composable
private fun CustomizeRanges(spec: OptimizerSpec, onChange: ((OptimizerSpec) -> OptimizerSpec) -> Unit) {
    Hairline()
    Disclosure("Customize ranges") { CustomizeBody(spec, onChange) }
    Hairline()
}

@Composable
private fun CustomizeBody(spec: OptimizerSpec, onChange: ((OptimizerSpec) -> OptimizerSpec) -> Unit) {
    Note("From, to and step for each setting.")
    AxisEditor("Odds min %", spec.oddsMinPct) { a -> onChange { it.copy(oddsMinPct = a) } }
    AxisEditor("Odds max %", spec.oddsMaxPct) { a -> onChange { it.copy(oddsMaxPct = a) } }
    AxisEditor("Minutes left", spec.minutesLeft) { a -> onChange { it.copy(minutesLeft = a) } }
    AxisEditor("Cushion $ (0 = off)", spec.cushionUsd) { a -> onChange { it.copy(cushionUsd = a) } }
    if (spec.searchStop) AxisEditor("Stop loss $", spec.stopLossUsd) { a -> onChange { it.copy(stopLossUsd = a) } }
    if (spec.searchGap) AxisEditor("Gap exit $", spec.gapUsd) { a -> onChange { it.copy(gapUsd = a) } }
    if (spec.searchLateExit) {
        AxisEditor("Last-minute $ past", spec.lateExitUsd) { a -> onChange { it.copy(lateExitUsd = a) } }
        AxisEditor("…with minutes left", spec.lateExitMinutes) { a -> onChange { it.copy(lateExitMinutes = a) } }
    }
    if (spec.searchTakeProfit) AxisEditor("Take profit $", spec.takeProfitUsd) { a -> onChange { it.copy(takeProfitUsd = a) } }
    if (spec.holdout > 0) {
        Spacer(Modifier.height(Space.s))
        Text("Unseen days held back", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(Space.s))
        Segmented(listOf(0.2, 0.3, 0.5), spec.holdout, { "Last ${(it * 100).toInt()}%" }, { h -> onChange { it.copy(holdout = h) } }, Modifier.fillMaxWidth())
    }
}

@Composable
private fun AxisEditor(label: String, a: Axis, onChange: (Axis) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1.3f))
        NumberField(a.from, { onChange(a.copy(from = it)) }, Modifier.weight(1f), decimals = 1)
        Text(" to ", style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
        NumberField(a.to, { onChange(a.copy(to = it)) }, Modifier.weight(1f), decimals = 1)
        Text(" by ", style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
        NumberField(a.step, { onChange(a.copy(step = it)) }, Modifier.weight(0.8f), decimals = 1)
    }
}

@Composable
private fun SwitchLine(text: String, value: Boolean, onChange: (Boolean) -> Unit) {
    SwitchRow(text, value, onChange, strong = false)
}

/** Two lines per setting: the rules, then training and test outcomes side by side. */
@Composable
private fun OptRow(rank: Int, row: OptimizerRow, onApply: () -> Unit) {
    val pal = P.palette
    val c = row.result.config
    val tr = row.result.stats
    val te = row.test?.stats
    val on = MaterialTheme.colorScheme.onSurface
    val dim = if (row.reliable) on else pal.muted
    Column(Modifier.fillMaxWidth().clickable(onClick = onApply).padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Text("#$rank", style = MaterialTheme.typography.labelMedium, color = pal.muted, modifier = Modifier.width(36.dp).padding(top = 2.dp))
            Column(Modifier.weight(1f)) {
                Text(entryLine(c), style = MaterialTheme.typography.bodyMedium, color = dim)
                Text(exitLine(c), style = MaterialTheme.typography.bodySmall, color = pal.muted)
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.padding(start = 36.dp), verticalAlignment = Alignment.Top) {
            OutcomeCell(if (te != null) "Train" else "Result", tr.netCc, "${tr.trades} tr · ${"%.0f".format(tr.winRate * 100)}% · DD ${Fmt.money(tr.maxDrawdownCc)}", dim, Modifier.weight(1f))
            if (te != null) {
                OutcomeCell("Test", te.netCc, "${te.trades} tr · ${"%.0f".format(te.winRate * 100)}% · DD ${Fmt.money(te.maxDrawdownCc)}", on, Modifier.weight(1f))
            }
        }
        Row(Modifier.padding(start = 36.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (row.heldUp && row.reliable) Tag("Held up", MaterialTheme.colorScheme.primary)
            if (!row.reliable) Tag("Low sample", pal.muted)
            Spacer(Modifier.weight(1f))
            Text("Apply", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
    Hairline()
}

/** Entry rules in words: "80%-95% · last 4:00 · $20 cushion". */
private fun entryLine(c: AutoConfig): String = buildList {
    add("${Fmt.pct(c.oddsMin)}-${Fmt.pct(c.oddsMax)}")
    add("last ${Fmt.countdown(c.maxSecondsLeft.toLong())}")
    add(if (c.cushionEnabled) "${Fmt.usd(c.cushionUsd, 0)} cushion" else "no cushion")
}.joinToString("  ·  ")

private fun whole(cc: Cc) = if (cc % CC_PER_DOLLAR == 0L) "$" + cc / CC_PER_DOLLAR else Fmt.money(cc)

/** Exit rules in words; only the ones that are on. */
private fun exitLine(c: AutoConfig): String = buildList {
    if (c.stopLossEnabled) add("stop ${whole(c.stopLossCc)}")
    if (c.gapEnabled) add(if (c.gapUsd <= 0) "exit on cross" else "gap ${Fmt.usd(c.gapUsd, 0)}")
    if (c.lateExitEnabled) {
        val past = if (c.lateExitUsd <= 0) "losing" else "${Fmt.usd(c.lateExitUsd, 0)} behind"
        add("sell if $past at ${Fmt.countdown(c.lateExitSecondsLeft.toLong())}")
    }
    if (c.takeProfitEnabled) add("target ${whole(c.takeProfitCc)}")
}.joinToString("  ·  ").ifEmpty { "hold to settlement" }

@Composable
private fun OutcomeCell(label: String, net: Cc, detail: String, base: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    val pal = P.palette
    Column(modifier) {
        Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, color = pal.muted)
        Text(Fmt.signedMoney(net), style = MaterialTheme.typography.titleSmall, color = pnlColor(net, pal.up, pal.down, base))
        Text(detail, style = MaterialTheme.typography.labelSmall, color = pal.muted)
    }
}

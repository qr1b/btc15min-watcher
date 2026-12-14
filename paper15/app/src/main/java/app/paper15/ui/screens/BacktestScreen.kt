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
import app.paper15.ui.MainViewModel
import app.paper15.ui.components.AccentButton
import app.paper15.ui.components.Cell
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
    add(if (a.timeEnabled) "<=${Fmt.countdown(a.maxSecondsLeft.toLong())}" else "any time")
    add(if (a.cushionEnabled) "${Fmt.usd(a.cushionUsd, 0)} cushion" else "no cushion")
    add(if (a.stopLossEnabled) "${Fmt.money(a.stopLossCc)} stop" else "no stop")
    if (a.takeProfitEnabled) add("${Fmt.money(a.takeProfitCc)} target")
}.joinToString("  ·  ")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BacktestScreen(bt: BacktestViewModel, vm: MainViewModel, onBack: () -> Unit) {
    val ui by bt.ui.collectAsStateWithLifecycle()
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
            Note(
                "Replays settled KXBTC15M markets through the same rule engine, fills and fees as the live bot, settled on " +
                    "Kalshi's real result. Limits: decisions use 1-minute candle closes (moves inside a minute, including " +
                    "through a stop, are missed; fills assume enough size at the top of book), and the cushion uses Coinbase " +
                    "1-minute closes as a proxy for CF Benchmarks' BRTI.",
            )

            SectionLabel("Range")
            Segmented(RangeChoice.entries, ui.range, { it.label }, { r -> if (r == RangeChoice.CUSTOM) picking = true else bt.setRange(r) }, Modifier.fillMaxWidth())
            if (ui.range == RangeChoice.CUSTOM && ui.customFrom != null) {
                Note("${DAY.format(Instant.ofEpochSecond(ui.customFrom!!))} to ${DAY.format(Instant.ofEpochSecond(ui.customTo!!))}")
            }
            Note("${ui.cachedMarkets} markets cached on this device. Cached data loads instantly.")

            SectionLabel("Rules (from the Auto tab)")
            Text(describe(settings.auto), style = MaterialTheme.typography.bodyMedium)
            Text(
                "Size ${if (settings.auto.sizeMode.name == "DOLLARS") Fmt.money(settings.auto.sizeDollarsCc) else "${settings.auto.sizeContracts} ct"}" +
                    "  ·  ${settings.auto.maxEntriesPerMarket} entry/market  ·  ${settings.auto.sideMode.label}  ·  start ${Fmt.money(settings.startingCashCc)}",
                style = MaterialTheme.typography.bodySmall, color = pal.muted,
            )
            Spacer(Modifier.height(Space.m))
            AccentButton("Run backtest", { bt.runBacktest() }, Modifier.fillMaxWidth(), enabled = ui.loading == null && !ui.optimizing)
            ui.loading?.let {
                Spacer(Modifier.height(Space.s))
                if (ui.loadProgress != null) LinearProgressIndicator(progress = { ui.loadProgress!! }, Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                Note(it)
            }
            ui.error?.let { Note("Error: $it") }
        }

        ui.result?.let { r ->
            val s = r.stats
            item {
                SectionLabel("Result  ·  ${r.markets} markets")
                Text(Fmt.signedMoney(s.netCc), style = MaterialTheme.typography.displaySmall, color = col(s.netCc))
                Text("ROI ${"%.2f".format(s.roi * 100)}%  ·  ${s.trades} trades", style = MaterialTheme.typography.bodySmall, color = pal.muted)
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
            val list = r.trades.asReversed().let { if (showAllTrades) it else it.take(50) }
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
            if (!showAllTrades && r.trades.size > 50) {
                item { TextButton(onClick = { showAllTrades = true }) { Text("Show all ${r.trades.size} trades") } }
            }
        }

        item {
            SectionLabel("Optimizer")
            Note("Grid search over the ranges below, on the selected date range. Size, side and entries come from the Auto tab.")
            AxisEditor("Odds min %", ui.spec.oddsMinPct) { a -> bt.setSpec { it.copy(oddsMinPct = a) } }
            AxisEditor("Odds max %", ui.spec.oddsMaxPct) { a -> bt.setSpec { it.copy(oddsMaxPct = a) } }
            AxisEditor("Minutes left", ui.spec.minutesLeft) { a -> bt.setSpec { it.copy(minutesLeft = a) } }
            AxisEditor("Cushion $ (0 = off)", ui.spec.cushionUsd) { a -> bt.setSpec { it.copy(cushionUsd = a) } }
            AxisEditor("Stop loss $", ui.spec.stopLossUsd) { a -> bt.setSpec { it.copy(stopLossUsd = a) } }
            Row(Modifier.fillMaxWidth().clickable { bt.setSpec { it.copy(includeNoStop = !it.includeNoStop) } }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Also test with no stop loss", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                app.paper15.ui.components.AppSwitch(ui.spec.includeNoStop) { v -> bt.setSpec { it.copy(includeNoStop = v) } }
            }
            val combos = remember(ui.spec) { ui.spec.grid(AutoConfig()).size }
            Note("$combos combinations")
            if (ui.optimizing) {
                val (d, t) = ui.optProgress ?: (0 to combos)
                if (ui.loading != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth()); Note(ui.loading!!)
                } else {
                    LinearProgressIndicator(progress = { if (t == 0) 0f else d / t.toFloat() }, Modifier.fillMaxWidth())
                    Note("$d of $t")
                }
                QuietButton("Cancel", { bt.cancel() }, Modifier.fillMaxWidth())
            } else {
                AccentButton("Run optimizer", { bt.runOptimizer() }, Modifier.fillMaxWidth(), enabled = combos in 1..20_000 && ui.loading == null)
                if (combos > 20_000) Note("Narrow the ranges: more than 20,000 combinations.")
            }
            if (ui.rows.isNotEmpty()) {
                Spacer(Modifier.height(Space.m))
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    val h = MaterialTheme.typography.labelSmall
                    Cell("ODDS", 1.3f, pal.muted, style = h); Cell("LEFT", 0.8f, pal.muted, style = h); Cell("CUSH", 0.8f, pal.muted, style = h)
                    Cell("STOP", 0.8f, pal.muted, style = h); Cell("N", 0.6f, pal.muted, TextAlign.End, h)
                    Cell("NET", 1.2f, pal.muted, TextAlign.End, h); Cell("DD", 1.1f, pal.muted, TextAlign.End, h)
                }
                Hairline()
            }
        }
        itemsIndexed(ui.rows.take(100)) { i, row -> OptRow(i + 1, row, onApply = { bt.apply(row); vm.toast("Applied to Auto settings") }) }
        item {
            if (ui.rows.isNotEmpty()) Note("Rows under ${OptimizerRow.MIN_TRADES} trades are flagged: too few to tell skill from luck, and the best of many settings on the same data is likely overfit.")
            Spacer(Modifier.height(Space.m))
            if (ui.cachedMarkets > 0) QuietButton("Clear cached data", { bt.clearCache() }, Modifier.fillMaxWidth(), color = pal.muted)
            Spacer(Modifier.height(Space.xl))
        }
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
private fun OptRow(rank: Int, row: OptimizerRow, onApply: () -> Unit) {
    val pal = P.palette
    val c = row.result.config
    val s = row.result.stats
    val dim = if (row.reliable) MaterialTheme.colorScheme.onSurface else pal.muted
    Column(Modifier.fillMaxWidth().clickable(onClick = onApply).padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Cell("${Fmt.pct(c.oddsMin)}-${Fmt.pct(c.oddsMax)}", 1.3f, dim)
            Cell(Fmt.countdown(c.maxSecondsLeft.toLong()), 0.8f, dim)
            Cell(if (c.cushionEnabled) "$${c.cushionUsd.toLong()}" else "off", 0.8f, dim)
            Cell(if (c.stopLossEnabled) "$${c.stopLossCc / CC_PER_DOLLAR}" else "off", 0.8f, dim)
            Cell("${s.trades}", 0.6f, dim, TextAlign.End)
            Cell(Fmt.signedMoney(s.netCc), 1.2f, pnlColor(s.netCc, pal.up, pal.down, dim), TextAlign.End)
            Cell(Fmt.money(s.maxDrawdownCc), 1.1f, dim, TextAlign.End)
        }
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("#$rank  ·  win ${"%.0f".format(s.winRate * 100)}%", style = MaterialTheme.typography.labelSmall, color = pal.muted)
            Spacer(Modifier.width(Space.s))
            if (!row.reliable) Tag("Low sample", pal.muted)
            Spacer(Modifier.weight(1f))
            Text("Apply", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
    Hairline()
}

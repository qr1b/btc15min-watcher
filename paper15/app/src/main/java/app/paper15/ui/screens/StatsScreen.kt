package app.paper15.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.paper15.core.Cc
import app.paper15.core.ExitReason
import app.paper15.core.Fmt
import app.paper15.core.TradeStats
import app.paper15.data.TradeEntity
import app.paper15.data.TradeStatus
import app.paper15.live.TradingCore
import app.paper15.ui.MainViewModel
import app.paper15.ui.components.Hairline
import app.paper15.ui.components.LineChart
import app.paper15.ui.components.MetricPair
import app.paper15.ui.components.NavRow
import app.paper15.ui.components.Note
import app.paper15.ui.components.ScreenTitle
import app.paper15.ui.components.SectionLabel
import app.paper15.ui.components.Segmented
import app.paper15.ui.components.Tag
import app.paper15.ui.components.pnlColor
import app.paper15.ui.theme.P
import app.paper15.ui.theme.Space
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val WHEN = DateTimeFormatter.ofPattern("MMM d, h:mm a").withZone(ZoneId.systemDefault())

@Composable
fun StatsScreen(vm: MainViewModel, openBacktest: () -> Unit) {
    val trades by vm.trades.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val hasLive = remember(trades) { trades.any { it.live } }
    var showLive by remember(settings.live.enabled) { mutableStateOf(settings.live.enabled) }
    val mine = remember(trades, showLive, hasLive) { trades.filter { it.live == (showLive && hasLive) } }
    val liveView = showLive && hasLive
    val stats = remember(mine, settings.startingCashCc) { TradeStats.of(TradingCore.closedTrades(mine), settings.startingCashCc) }
    val pal = P.palette
    val on = MaterialTheme.colorScheme.onSurface
    fun col(cc: Cc) = pnlColor(cc, pal.up, pal.down, on)

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = Space.m)) {
        item {
            ScreenTitle("Stats")
            if (hasLive) {
                Segmented(listOf(false, true), liveView, { if (it) "Live" else "Paper" }, { showLive = it }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(Space.m))
            }
            Text("Net P&L", style = MaterialTheme.typography.labelMedium, color = pal.muted)
            Text(Fmt.signedMoney(stats.netCc), style = MaterialTheme.typography.displayMedium, color = col(stats.netCc))
            Text(
                if (liveView) "${stats.trades} closed live trades on Kalshi"
                else "ROI ${"%.2f".format(stats.roi * 100)}% on ${Fmt.money(settings.startingCashCc)}  ·  ${stats.trades} closed trades",
                style = MaterialTheme.typography.bodySmall, color = pal.muted,
            )
            Spacer(Modifier.height(Space.m))
            LineChart(
                listOf(0.0) + stats.curve.map { it.second / 10_000.0 }, Modifier.fillMaxWidth().height(160.dp),
                label = { Fmt.signedUsd(it) },
            )
            SectionLabel("Performance")
            Hairline()
            MetricPair("Win rate" to (if (stats.trades == 0) "--" else "${"%.1f".format(stats.winRate * 100)}%"), "Trades" to "${stats.trades}  (${stats.wins}W ${stats.losses}L)")
            MetricPair("Average win" to Fmt.signedMoney(stats.avgWinCc), "Average loss" to Fmt.signedMoney(stats.avgLossCc), col(stats.avgWinCc), col(stats.avgLossCc))
            MetricPair("Best trade" to Fmt.signedMoney(stats.bestCc), "Worst trade" to Fmt.signedMoney(stats.worstCc), col(stats.bestCc), col(stats.worstCc))
            MetricPair(
                "Streak" to when {
                    stats.streak > 0 -> "${stats.streak} wins"
                    stats.streak < 0 -> "${-stats.streak} losses"
                    else -> "--"
                },
                "Max drawdown" to Fmt.money(stats.maxDrawdownCc),
            )
            NavRow("Backtest and optimize", "Test rules on past settled markets", openBacktest)
            SectionLabel("History")
            if (mine.isEmpty()) Note("No trades yet. Buy from the Market tab or switch on the auto bot.")
        }
        items(mine, key = { it.id }) { t -> TradeRow(t) }
        item { Spacer(Modifier.height(Space.xl)) }
    }
}

@Composable
private fun TradeRow(t: TradeEntity) {
    val pal = P.palette
    val side = t.sideEnum
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tag(side.label, if (side == app.paper15.core.Side.UP) pal.up else pal.down)
            Spacer(Modifier.width(6.dp))
            Tag(if (t.auto) "Auto" else "Manual", if (t.auto) MaterialTheme.colorScheme.primary else pal.muted)
            if (t.live) {
                Spacer(Modifier.width(6.dp))
                Tag("Live", MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.width(Space.s))
            Text(t.ticker.removePrefix("KXBTC15M-"), style = MaterialTheme.typography.labelMedium, color = pal.muted, modifier = Modifier.weight(1f))
            val p = t.pnlCc
            Text(
                when {
                    t.isOpen -> "Open"
                    p == null -> "--"
                    else -> Fmt.signedMoney(p)
                },
                style = MaterialTheme.typography.titleSmall,
                color = if (p == null || t.isOpen) pal.muted else pnlColor(p, pal.up, pal.down, MaterialTheme.colorScheme.onSurface),
            )
        }
        Spacer(Modifier.height(4.dp))
        val exit = when {
            t.isOpen -> "holding"
            t.exitReason == ExitReason.SETTLED.name -> {
                val r = app.paper15.core.Side.fromResult(t.result)?.label ?: "?"
                if (t.status == TradeStatus.PROVISIONAL) "settled $r (provisional)" else "settled $r"
            }
            else -> "${Fmt.pct(t.exitPrice)} ${runCatching { ExitReason.valueOf(t.exitReason!!).label.lowercase() }.getOrDefault("sold")}"
        }
        Text(
            "${t.contracts} ct  ·  ${Fmt.pct(t.entryPrice)} → $exit  ·  fees ${Fmt.money(t.entryFeeCc + t.exitFeeCc, exact = true)}",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(WHEN.format(Instant.ofEpochSecond(t.entryTs)), style = MaterialTheme.typography.bodySmall, color = pal.muted)
    }
    Hairline()
}

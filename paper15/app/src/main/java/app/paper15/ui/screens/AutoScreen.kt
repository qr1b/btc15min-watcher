package app.paper15.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import app.paper15.core.RuleEngine
import app.paper15.ui.components.PulseDot
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.paper15.core.CC_PER_DOLLAR
import app.paper15.core.Fmt
import app.paper15.core.SideMode
import app.paper15.core.SizeMode
import app.paper15.core.Units
import app.paper15.ui.MainViewModel
import app.paper15.ui.components.AppSwitch
import app.paper15.ui.components.Hairline
import app.paper15.ui.components.NavRow
import app.paper15.ui.components.Note
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import app.paper15.ui.components.Tag
import app.paper15.ui.components.Panel
import app.paper15.ui.components.NumberField
import app.paper15.ui.components.RuleRow
import app.paper15.ui.components.ScreenTitle
import app.paper15.ui.components.SectionLabel
import app.paper15.ui.components.Segmented
import app.paper15.ui.theme.P
import app.paper15.ui.theme.Space

fun isBatteryExempt(ctx: Context): Boolean =
    ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

@android.annotation.SuppressLint("BatteryLife")
fun requestBatteryExemption(ctx: Context) {
    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
    runCatching { ctx.startActivity(i) }.onFailure {
        ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}

@Composable
fun BatteryDialog(onAllow: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Keep the bot running") },
        text = {
            Text(
                "Android pauses apps to save battery when the screen is off. That would freeze the bot mid-market: " +
                    "it could miss its entry, a stop loss, or a settlement.\n\nOn the next screen, allow Paper 15 to " +
                    "ignore battery optimization. It only polls two public price feeds every 1.5 seconds while the bot is on.",
            )
        },
        confirmButton = { TextButton(onClick = onAllow) { Text("Continue") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not now") } },
    )
}

@Composable
fun AutoScreen(vm: MainViewModel, requestNotifications: () -> Unit, openBacktest: () -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val a = settings.auto
    var batteryAsk by remember { mutableStateOf(false) }

    if (batteryAsk) {
        BatteryDialog(
            onAllow = { batteryAsk = false; requestBatteryExemption(ctx) },
            onDismiss = { batteryAsk = false },
        )
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Space.m)) {
        ScreenTitle("Auto")

        // Master switch: the whole row toggles; the line under it says what the bot is doing.
        val liveOn = settings.live.enabled
        Row(Modifier.fillMaxWidth().padding(vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (settings.botEnabled) "Running" else "Off", style = MaterialTheme.typography.titleLarge)
                    if (liveOn) {
                        Spacer(Modifier.width(Space.s))
                        Tag(if (settings.live.env == app.paper15.core.net.KalshiEnv.PROD) "Live" else "Live demo", MaterialTheme.colorScheme.primary)
                    }
                }
                Spacer(Modifier.height(Space.xs))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PulseDot(settings.botEnabled, if (settings.botEnabled) MaterialTheme.colorScheme.primary else P.palette.muted)
                    Spacer(Modifier.width(Space.s))
                    Text(
                        if (settings.botEnabled) live.botStatus else "Rules are saved but not traded",
                        style = MaterialTheme.typography.bodySmall, color = P.palette.muted, maxLines = 2,
                    )
                }
            }
            AppSwitch(settings.botEnabled) { on ->
                if (on) {
                    requestNotifications()
                    if (!isBatteryExempt(ctx)) batteryAsk = true
                }
                vm.setBot(on)
            }
        }
        if (liveOn) {
            Text(
                (if (settings.live.env == app.paper15.core.net.KalshiEnv.PROD) "Real money" else "Kalshi demo") +
                    "  ·  up to ${Fmt.money(settings.live.maxOrderCc)} an order  ·  stops at -${Fmt.money(settings.live.dailyLossCapCc)} a day",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
            )
            liveCapWarning(a, settings.live.maxOrderCc)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = P.palette.down, modifier = Modifier.padding(top = Space.xs))
            }
        }
        live.lastBotAction?.let {
            Text("Last: $it", style = MaterialTheme.typography.bodySmall, color = P.palette.muted, maxLines = 2, modifier = Modifier.padding(top = Space.xs))
        }

        // The same checks the bot runs, on the current market.
        SectionLabel("Right now")
        Panel {
            val snap = live.snapshot()
            if (snap == null) {
                Text("Waiting for live prices", style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
            } else {
                val engine = remember(live.fees) { RuleEngine(live.fees) }
                val c = engine.checklist(snap, a)
                CheckRow("Side", c.side != null, c.side?.let { "${it.label} at ${Fmt.pct(c.ask)}" } ?: "No clear favourite")
                c.checks.forEach { CheckRow(it.name, it.ok, it.detail) }
                val ready = c.allPass && snap.secondsLeft > 0
                if (ready || c.checks.isEmpty()) {
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        if (ready) "All pass: it would buy ${c.side?.label} at ${Fmt.pct(c.ask)} now." else "No entry rules on: it buys as soon as it starts.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        SectionLabel("Entry rules")
        RuleRow("Odds range", "Side's ask within this range", a.oddsEnabled, { v -> vm.updateAuto { it.copy(oddsEnabled = v) } }) {
            if (a.oddsEnabled) Row(verticalAlignment = Alignment.CenterVertically) {
                NumberField(a.oddsMin / 10.0, { v -> vm.updateAuto { it.copy(oddsMin = Units.pctToMilli(v)) } }, Modifier.weight(1f), suffix = "%", decimals = 1, max = 99.9)
                Text("  to  ", color = P.palette.muted)
                NumberField(a.oddsMax / 10.0, { v -> vm.updateAuto { it.copy(oddsMax = Units.pctToMilli(v)) } }, Modifier.weight(1f), suffix = "%", decimals = 1, max = 99.9)
            }
        }
        RuleRow("Time left", "At most this long before the close", a.timeEnabled, { v -> vm.updateAuto { it.copy(timeEnabled = v) } }) {
            if (a.timeEnabled) Row(verticalAlignment = Alignment.CenterVertically) {
                NumberField((a.maxSecondsLeft / 60).toDouble(), { v -> vm.updateAuto { it.copy(maxSecondsLeft = v.toInt() * 60 + it.maxSecondsLeft % 60) } }, Modifier.weight(1f), suffix = " min", max = 15.0)
                Spacer(Modifier.width(Space.s))
                NumberField((a.maxSecondsLeft % 60).toDouble(), { v -> vm.updateAuto { it.copy(maxSecondsLeft = it.maxSecondsLeft / 60 * 60 + v.toInt()) } }, Modifier.weight(1f), suffix = " sec", max = 59.0)
            }
        }
        RuleRow("Cushion", "BTC at least this far past the price to beat", a.cushionEnabled, { v -> vm.updateAuto { it.copy(cushionEnabled = v) } }) {
            if (a.cushionEnabled) NumberField(a.cushionUsd, { v -> vm.updateAuto { it.copy(cushionUsd = v) } }, Modifier.fillMaxWidth(), prefix = "$", decimals = 2)
        }

        SectionLabel("Order")
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Size", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (a.sizeMode == SizeMode.DOLLARS) "Fee included" else "Per entry",
                    style = MaterialTheme.typography.bodySmall, color = P.palette.muted,
                )
            }
            Text(
                if (a.sizeMode == SizeMode.DOLLARS) "Use contracts" else "Use dollars",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clip(RoundedCornerShape(6.dp))
                    .clickable { vm.updateAuto { it.copy(sizeMode = if (it.sizeMode == SizeMode.DOLLARS) SizeMode.CONTRACTS else SizeMode.DOLLARS) } }
                    .padding(horizontal = Space.s, vertical = Space.s),
            )
            Spacer(Modifier.width(Space.s))
            if (a.sizeMode == SizeMode.DOLLARS) {
                NumberField(a.sizeDollarsCc / CC_PER_DOLLAR.toDouble(), { v -> vm.updateAuto { it.copy(sizeDollarsCc = Units.dollarsToCc(v)) } }, Modifier.width(112.dp), prefix = "$", decimals = 2)
            } else {
                NumberField(a.sizeContracts.toDouble(), { v -> vm.updateAuto { it.copy(sizeContracts = v.toInt()) } }, Modifier.width(112.dp), suffix = " ct")
            }
        }
        Hairline()
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Entries per market", style = MaterialTheme.typography.titleSmall)
                Text("Auto buys in one 15-minute market", style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
            }
            NumberField(a.maxEntriesPerMarket.toDouble(), { v -> vm.updateAuto { it.copy(maxEntriesPerMarket = v.toInt().coerceAtLeast(1)) } }, Modifier.width(112.dp), min = 1.0, max = 20.0)
        }
        Hairline()
        Column(Modifier.padding(vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("Side", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text("Winning = the side priced higher", style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
            }
            Spacer(Modifier.height(Space.s))
            Segmented(SideMode.entries, a.sideMode, { it.label }, { m -> vm.updateAuto { it.copy(sideMode = m) } }, Modifier.fillMaxWidth())
        }
        Hairline()

        SectionLabel("Exit rules", trailing = { Text("Auto positions only", style = MaterialTheme.typography.labelSmall, color = P.palette.muted) })
        RuleRow("Stop loss", "Sell when the loss reaches", a.stopLossEnabled, { v -> vm.updateAuto { it.copy(stopLossEnabled = v) } }) {
            if (a.stopLossEnabled) NumberField(a.stopLossCc / CC_PER_DOLLAR.toDouble(), { v -> vm.updateAuto { it.copy(stopLossCc = Units.dollarsToCc(v)) } }, Modifier.fillMaxWidth(), prefix = "$", decimals = 2)
        }
        RuleRow("Gap exit", "Sell if BTC gets this close to the price to beat", a.gapEnabled, { v -> vm.updateAuto { it.copy(gapEnabled = v) } }) {
            if (a.gapEnabled) Column {
                NumberField(a.gapUsd, { v -> vm.updateAuto { it.copy(gapUsd = v) } }, Modifier.fillMaxWidth(), prefix = "$", decimals = 2)
                Note("\$0 sells when it crosses.")
            }
        }
        RuleRow("Last-minute exit", "Near the close, sell if BTC is this far against you", a.lateExitEnabled, { v -> vm.updateAuto { it.copy(lateExitEnabled = v) } }) {
            if (a.lateExitEnabled) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                NumberField(a.lateExitUsd, { v -> vm.updateAuto { it.copy(lateExitUsd = v) } }, Modifier.weight(1f), prefix = "$", suffix = " past", decimals = 2)
                Spacer(Modifier.width(Space.s))
                NumberField(
                    a.lateExitSecondsLeft / 60.0, { v -> vm.updateAuto { it.copy(lateExitSecondsLeft = (v * 60).toInt().coerceAtLeast(1)) } },
                    Modifier.weight(1f), suffix = " min left", decimals = 1, max = 15.0,
                )
            }
        }
        RuleRow("Take profit", "Sell when the gain reaches", a.takeProfitEnabled, { v -> vm.updateAuto { it.copy(takeProfitEnabled = v) } }) {
            if (a.takeProfitEnabled) NumberField(a.takeProfitCc / CC_PER_DOLLAR.toDouble(), { v -> vm.updateAuto { it.copy(takeProfitCc = Units.dollarsToCc(v)) } }, Modifier.fillMaxWidth(), prefix = "$", decimals = 2)
        }
        Text("Losses and gains count the exit fee. Sales are at the bid.", style = MaterialTheme.typography.bodySmall, color = P.palette.muted, modifier = Modifier.padding(top = Space.s))

        SectionLabel("Safety")
        RuleRow(
            "Stop after a loss", "Turn Auto off when one of its trades loses. Backtests count it too.",
            a.stopAfterLoss, { v -> vm.updateAuto { it.copy(stopAfterLoss = v) } },
        )
        Spacer(Modifier.height(Space.s))
        NavRow("Backtest and optimize", "Replay these rules on settled markets", openBacktest)
        Spacer(Modifier.height(Space.xl))
    }
}


@Composable
private fun CheckRow(name: String, ok: Boolean, detail: String) {
    val accent = MaterialTheme.colorScheme.primary
    val muted = P.palette.muted
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        // Filled accent dot = passing, hollow ring = waiting. Green/red stay reserved for up/down and P&L.
        Box(
            Modifier.size(10.dp).clip(CircleShape)
                .then(if (ok) Modifier.background(accent) else Modifier.border(1.5.dp, muted, CircleShape)),
        )
        Spacer(Modifier.width(12.dp))
        Text(name, style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(68.dp))
        Text(detail, style = MaterialTheme.typography.bodySmall, color = if (ok) MaterialTheme.colorScheme.onSurface else muted, modifier = Modifier.weight(1f))
        Text(if (ok) "Pass" else "Wait", style = MaterialTheme.typography.labelMedium, color = if (ok) accent else muted)
    }
}

/**
 * The one way a live auto trade can differ from paper: the per-order cap from Settings.
 * Says so when the Auto size is bigger than the cap allows.
 */
internal fun liveCapWarning(a: app.paper15.core.AutoConfig, capCc: Long): String? {
    val m = app.paper15.core.Fmt::money
    return when (a.sizeMode) {
        app.paper15.core.SizeMode.DOLLARS ->
            if (a.sizeDollarsCc > capCc) "Your size is ${m(a.sizeDollarsCc, false)} but live orders are capped at ${m(capCc, false)}, " +
                "so live buys will be smaller than paper. Raise Max per order in Settings to match." else null
        app.paper15.core.SizeMode.CONTRACTS -> {
            // Worst case inside a typical range: a contract costs its price plus at most $0.0175 fee.
            val most = a.oddsMax.coerceIn(1, 999).let { capCc / (it * 10L + 175) }
            if (a.sizeContracts > most) "${a.sizeContracts} contracts at up to ${app.paper15.core.Fmt.pct(a.oddsMax)} can cost more than the " +
                "${m(capCc, false)} live cap, so live buys may be smaller than paper. Raise Max per order in Settings to match." else null
        }
    }
}

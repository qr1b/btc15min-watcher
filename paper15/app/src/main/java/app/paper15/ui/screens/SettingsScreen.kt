package app.paper15.ui.screens

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.paper15.Paper15App
import app.paper15.core.CC_PER_DOLLAR
import app.paper15.core.FeeModel
import app.paper15.core.Fmt
import app.paper15.core.net.KalshiEnv
import app.paper15.core.Units
import app.paper15.data.ThemeMode
import app.paper15.ui.MainViewModel
import app.paper15.ui.components.AccentButton
import app.paper15.ui.components.AppSwitch
import app.paper15.ui.components.Disclosure
import app.paper15.ui.components.SwitchRow
import app.paper15.ui.components.TextInput
import app.paper15.ui.components.Hairline
import app.paper15.ui.components.KeyValue
import app.paper15.ui.components.Note
import app.paper15.ui.components.NumberField
import app.paper15.ui.components.QuietButton
import app.paper15.ui.components.ScreenTitle
import app.paper15.ui.components.SectionLabel
import app.paper15.ui.components.Segmented
import app.paper15.ui.theme.P
import app.paper15.ui.theme.Space

@Composable
fun SettingsScreen(vm: MainViewModel, requestNotifications: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    var confirmReset by remember { mutableStateOf(false) }
    var newStart by remember(s.startingCashCc) { mutableDoubleStateOf(s.startingCashCc / CC_PER_DOLLAR.toDouble()) }
    var batteryAsk by remember { mutableStateOf(false) }
    // Re-check system states whenever the screen resumes (user may come back from Settings).
    var exempt by remember { mutableStateOf(isBatteryExempt(ctx)) }
    var notifOk by remember { mutableStateOf((ctx.applicationContext as Paper15App).container.notifier.canPost()) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            exempt = isBatteryExempt(ctx)
            notifOk = (ctx.applicationContext as Paper15App).container.notifier.canPost()
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Reset paper account?") },
            text = { Text("Deletes all trades and history and starts again with ${"$%,.2f".format(newStart)}. Backtest data is kept.") },
            confirmButton = {
                TextButton(onClick = { confirmReset = false; vm.resetAccount(Units.dollarsToCc(newStart)) }) {
                    Text("Reset", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
        )
    }
    if (batteryAsk) BatteryDialog(onAllow = { batteryAsk = false; requestBatteryExemption(ctx) }, onDismiss = { batteryAsk = false })

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Space.m)) {
        ScreenTitle("Settings")

        SectionLabel("Appearance")
        Segmented(ThemeMode.entries, s.theme, { it.label }, { t -> vm.updateSettings { it.copy(theme = t) } }, Modifier.fillMaxWidth())

        SectionLabel("Paper account")
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = Space.s)) {
            Column(Modifier.weight(1f)) {
                Text("Starting balance", style = MaterialTheme.typography.titleSmall)
                Text("Applied when you reset", style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
            }
            NumberField(newStart, { newStart = it }, Modifier.width(140.dp), prefix = "$", decimals = 2, min = 1.0)
        }
        Spacer(Modifier.height(Space.s))
        QuietButton("Reset account", { confirmReset = true }, Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.error)

        LiveTradingSection(vm)

        SectionLabel("Fees")
        Segmented(
            listOf(FeeModel.PRECISION_DIRECT, FeeModel.PRECISION_CENT), s.feePrecisionCc,
            { if (it == FeeModel.PRECISION_DIRECT) "Kalshi account" else "Broker account" },
            { p -> vm.updateSettings { it.copy(feePrecisionCc = p) } }, Modifier.fillMaxWidth(),
        )
        Note(
            "Direct Kalshi members are charged fees rounded up to \$0.0001; accounts through a broker (FCM) round to " +
                "whole cents. Series fee: ${live.series?.feeType ?: "quadratic"} x ${live.series?.feeMultiplier ?: 1}.",
        )

        SectionLabel("Notifications")
        Toggle("Trade alerts", "Every auto buy and sell", s.notifyTrades) { v -> vm.updateSettings { it.copy(notifyTrades = v) } }
        Toggle("Settlement alerts", "Results for markets you held", s.notifySettlements) { v -> vm.updateSettings { it.copy(notifySettlements = v) } }
        KeyValue("System permission", if (notifOk) "Allowed" else "Not allowed")
        if (!notifOk) {
            QuietButton("Allow notifications", {
                if (Build.VERSION.SDK_INT >= 33) requestNotifications()
                ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
            }, Modifier.fillMaxWidth())
        }
        Hairline()

        SectionLabel("Battery")
        KeyValue("Battery optimization", if (exempt) "Unrestricted" else "Optimized (bot may pause)")
        Note(
            "Exempting Paper 15 keeps the bot running with the screen off. Some phones (Samsung, Xiaomi, " +
                "OnePlus) also need Unrestricted in their own battery settings.",
        )
        if (!exempt) QuietButton("Allow background running", { batteryAsk = true }, Modifier.fillMaxWidth())

        SectionLabel("Data")
        KeyValue("Market data", "Kalshi public API")
        KeyValue("BTC price", "Coinbase (BRTI proxy)")
        Note("No Kalshi login and no real money. All trades are simulated against Kalshi's live order book.")
        Spacer(Modifier.height(Space.xl))
    }
}

@Composable
private fun Toggle(title: String, subtitle: String, value: Boolean, onChange: (Boolean) -> Unit) {
    app.paper15.ui.components.SwitchRow(title, value, onChange, subtitle = subtitle)
    Hairline()
}

/**
 * Real-money trading. Turning it on needs a tested API key for the chosen exchange and
 * a confirmation; switching exchange turns it off again.
 */
@Composable
private fun LiveTradingSection(vm: MainViewModel) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val keys by vm.keyVersion.collectAsStateWithLifecycle()
    val l = s.live
    val keyId = remember(keys, l.env) { vm.keyId(l.env) }
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    if (confirm) {
        val real = l.env == KalshiEnv.PROD
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(if (real) "Trade with real money?" else "Trade on the Kalshi demo?") },
            text = {
                Text(
                    "Buys and sells on the Market tab, and every Auto trade, will be placed on your Kalshi " +
                        "${if (real) "account with real money" else "demo account"}. Each order is capped at " +
                        "${Fmt.money(l.maxOrderCc)} and buying stops for the day after ${Fmt.money(l.dailyLossCapCc)} of losses. " +
                        "Paper positions stay in the paper account.",
                )
            },
            confirmButton = {
                TextButton(onClick = { confirm = false; vm.setLive(true) }) {
                    Text("Trade live", color = if (real) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }

    SectionLabel("Live trading")
    Note("Trade your own Kalshi account by hand and with Auto, using the same rules as paper. Off unless you turn it on.")
    SwitchRow(
        "Trade live", l.enabled,
        { on -> if (!on) vm.setLive(false) else if (keyId == null) vm.toast("Add and test an API key first") else confirm = true },
        subtitle = when {
            !l.enabled -> "Off. Market and Auto use the paper account."
            live.liveError != null -> live.liveError
            else -> "On  ·  ${l.env.label}  ·  balance ${live.liveBalanceCc?.let { Fmt.money(it) } ?: "loading"}"
        },
    )
    Hairline()
    Spacer(Modifier.height(Space.s))
    Text("Exchange", style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(Space.s))
    Segmented(KalshiEnv.entries, l.env, { it.label }, { vm.setLiveEnv(it) }, Modifier.fillMaxWidth())
    Note(
        if (l.env == KalshiEnv.DEMO) "Kalshi's practice exchange with play money. Make a demo account at demo.kalshi.co and try it here first."
        else "Your real Kalshi account. Orders spend real money.",
    )

    if (keyId != null) {
        KeyValue("API key", "…" + keyId.takeLast(8))
        QuietButton("Remove key", { vm.removeKey(l.env) }, Modifier.fillMaxWidth(), color = P.palette.muted)
    } else {
        var id by remember(l.env) { mutableStateOf("") }
        var pem by remember(l.env) { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var err by remember(l.env) { mutableStateOf<String?>(null) }
        Disclosure("Add an API key", initiallyOpen = true) {
            Note(
                "On ${if (l.env == KalshiEnv.DEMO) "demo.kalshi.co" else "kalshi.com"}: Account settings, API keys, Create. " +
                    "Copy the key ID, then open the private key file it downloads and paste all of its text below. " +
                    "The key is stored encrypted on this phone and only used to sign requests to Kalshi.",
            )
            TextInput(id, { id = it.trim() }, "Key ID", mono = true)
            Spacer(Modifier.height(Space.s))
            TextInput(pem, { pem = it }, "-----BEGIN PRIVATE KEY-----", minLines = 4, mono = true)
            err?.let { Note(it) }
            Spacer(Modifier.height(Space.s))
            AccentButton(
                if (busy) "Checking with Kalshi…" else "Save and test",
                {
                    busy = true
                    scope.launch {
                        err = vm.saveKey(l.env, id, pem)
                        busy = false
                    }
                },
                Modifier.fillMaxWidth(), enabled = !busy && id.isNotBlank() && pem.isNotBlank(),
            )
        }
        Hairline()
    }

    LimitRow("Max per order", "Fee included, manual and auto", l.maxOrderCc) { v -> vm.updateLive { it.copy(maxOrderCc = v) } }
    LimitRow("Daily loss limit", "Live buying and Auto stop for the day", l.dailyLossCapCc) { v -> vm.updateLive { it.copy(dailyLossCapCc = v) } }
    Note(
        "Live orders are limit orders at the current ask (buy) or bid (sell) that fill right away or cancel, so nothing " +
            "rests on the book. Fills, fees and settlement come from Kalshi; sells can only close what you hold.",
    )
}

@Composable
private fun LimitRow(title: String, subtitle: String, cc: Long, onSet: (Long) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = Space.s)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
        }
        NumberField(cc / CC_PER_DOLLAR.toDouble(), { onSet(Units.dollarsToCc(it)) }, Modifier.width(120.dp), prefix = "$", decimals = 2, min = 1.0)
    }
}

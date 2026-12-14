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
import app.paper15.core.Units
import app.paper15.data.ThemeMode
import app.paper15.ui.MainViewModel
import app.paper15.ui.components.AppSwitch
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
            "The bot runs as a foreground service with a quiet notification. Exempting Paper 15 from battery " +
                "optimization stops Android from pausing it when the screen is off. Some phones (Samsung, Xiaomi, " +
                "OnePlus) also need the app set to Unrestricted in their own battery settings.",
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
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
        }
        AppSwitch(value, onChange)
    }
    Hairline()
}

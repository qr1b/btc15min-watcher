package app.paper15.data

import android.content.Context
import android.content.SharedPreferences
import app.paper15.core.AutoConfig
import app.paper15.core.CC_PER_DOLLAR
import app.paper15.core.Cc
import app.paper15.core.FeeModel
import app.paper15.core.SideMode
import app.paper15.core.SizeMode
import app.paper15.core.net.KalshiEnv
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode(val label: String) { DARK("Dark"), LIGHT("Light"), SYSTEM("System") }

data class AppSettings(
    val theme: ThemeMode = ThemeMode.DARK,
    val startingCashCc: Cc = 1_000 * CC_PER_DOLLAR,
    /** $0.0001 (direct Kalshi member) or $0.01 (broker / FCM account). */
    val feePrecisionCc: Long = FeeModel.PRECISION_DIRECT,
    val auto: AutoConfig = AutoConfig(),
    val botEnabled: Boolean = false,
    val notifyTrades: Boolean = true,
    val notifySettlements: Boolean = true,
    val batteryPromptShown: Boolean = false,
    val live: LiveSettings = LiveSettings(),
)

/**
 * Real-money trading on Kalshi. Off unless the user turns it on in Settings; while on,
 * manual and auto trades go to Kalshi instead of the paper account. The limits apply
 * to every live order, manual or auto.
 */
data class LiveSettings(
    val enabled: Boolean = false,
    val env: KalshiEnv = KalshiEnv.DEMO,
    /** Most one order may cost, fee included. */
    val maxOrderCc: Cc = 10 * CC_PER_DOLLAR,
    /** Live buying stops for the day once closed live trades lose this much. */
    val dailyLossCapCc: Cc = 25 * CC_PER_DOLLAR,
)

/** SharedPreferences-backed settings, exposed as a StateFlow for UI and service alike. */
class SettingsStore(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("paper15", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(read())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val value: AppSettings get() = _state.value

    @Synchronized
    fun update(f: (AppSettings) -> AppSettings) {
        val n = f(_state.value)
        write(n)
        _state.value = n
    }

    fun updateAuto(f: (AutoConfig) -> AutoConfig) = update { it.copy(auto = f(it.auto)) }

    private fun read(): AppSettings {
        val d = AppSettings()
        val a = d.auto
        return AppSettings(
            theme = enumOr(p.getString("theme", null), d.theme),
            startingCashCc = p.getLong("startingCashCc", d.startingCashCc),
            feePrecisionCc = p.getLong("feePrecisionCc", d.feePrecisionCc),
            botEnabled = p.getBoolean("botEnabled", d.botEnabled),
            notifyTrades = p.getBoolean("notifyTrades", d.notifyTrades),
            notifySettlements = p.getBoolean("notifySettlements", d.notifySettlements),
            batteryPromptShown = p.getBoolean("batteryPromptShown", false),
            live = LiveSettings(
                enabled = p.getBoolean("l.enabled", false),
                env = enumOr(p.getString("l.env", null), KalshiEnv.DEMO),
                maxOrderCc = p.getLong("l.maxOrderCc", d.live.maxOrderCc),
                dailyLossCapCc = p.getLong("l.dailyLossCapCc", d.live.dailyLossCapCc),
            ),
            auto = AutoConfig(
                oddsEnabled = p.getBoolean("a.oddsEnabled", a.oddsEnabled),
                oddsMin = p.getInt("a.oddsMin", a.oddsMin),
                oddsMax = p.getInt("a.oddsMax", a.oddsMax),
                timeEnabled = p.getBoolean("a.timeEnabled", a.timeEnabled),
                maxSecondsLeft = p.getInt("a.maxSecondsLeft", a.maxSecondsLeft),
                cushionEnabled = p.getBoolean("a.cushionEnabled", a.cushionEnabled),
                cushionUsd = p.getFloat("a.cushionUsd", a.cushionUsd.toFloat()).toDouble(),
                sizeMode = enumOr(p.getString("a.sizeMode", null), a.sizeMode),
                sizeDollarsCc = p.getLong("a.sizeDollarsCc", a.sizeDollarsCc),
                sizeContracts = p.getInt("a.sizeContracts", a.sizeContracts),
                maxEntriesPerMarket = p.getInt("a.maxEntries", a.maxEntriesPerMarket),
                sideMode = enumOr(p.getString("a.sideMode", null), a.sideMode),
                stopLossEnabled = p.getBoolean("a.stopLossEnabled", a.stopLossEnabled),
                stopLossCc = p.getLong("a.stopLossCc", a.stopLossCc),
                takeProfitEnabled = p.getBoolean("a.takeProfitEnabled", a.takeProfitEnabled),
                takeProfitCc = p.getLong("a.takeProfitCc", a.takeProfitCc),
                gapEnabled = p.getBoolean("a.gapEnabled", a.gapEnabled),
                gapUsd = p.getFloat("a.gapUsd", a.gapUsd.toFloat()).toDouble(),
                lateExitEnabled = p.getBoolean("a.lateExitEnabled", a.lateExitEnabled),
                lateExitUsd = p.getFloat("a.lateExitUsd", a.lateExitUsd.toFloat()).toDouble(),
                lateExitSecondsLeft = p.getInt("a.lateExitSecondsLeft", a.lateExitSecondsLeft),
                // Older versions kept this outside the Auto rules, under "stopAfterLoss".
                stopAfterLoss = p.getBoolean("a.stopAfterLoss", p.getBoolean("stopAfterLoss", a.stopAfterLoss)),
            ),
        )
    }

    private fun write(s: AppSettings) {
        val a = s.auto
        p.edit()
            .putString("theme", s.theme.name)
            .putLong("startingCashCc", s.startingCashCc)
            .putLong("feePrecisionCc", s.feePrecisionCc)
            .putBoolean("botEnabled", s.botEnabled)
            .putBoolean("notifyTrades", s.notifyTrades)
            .putBoolean("notifySettlements", s.notifySettlements)
            .putBoolean("batteryPromptShown", s.batteryPromptShown)
            .putBoolean("l.enabled", s.live.enabled)
            .putString("l.env", s.live.env.name)
            .putLong("l.maxOrderCc", s.live.maxOrderCc)
            .putLong("l.dailyLossCapCc", s.live.dailyLossCapCc)
            .putBoolean("a.oddsEnabled", a.oddsEnabled)
            .putInt("a.oddsMin", a.oddsMin)
            .putInt("a.oddsMax", a.oddsMax)
            .putBoolean("a.timeEnabled", a.timeEnabled)
            .putInt("a.maxSecondsLeft", a.maxSecondsLeft)
            .putBoolean("a.cushionEnabled", a.cushionEnabled)
            .putFloat("a.cushionUsd", a.cushionUsd.toFloat())
            .putString("a.sizeMode", a.sizeMode.name)
            .putLong("a.sizeDollarsCc", a.sizeDollarsCc)
            .putInt("a.sizeContracts", a.sizeContracts)
            .putInt("a.maxEntries", a.maxEntriesPerMarket)
            .putString("a.sideMode", a.sideMode.name)
            .putBoolean("a.stopLossEnabled", a.stopLossEnabled)
            .putLong("a.stopLossCc", a.stopLossCc)
            .putBoolean("a.takeProfitEnabled", a.takeProfitEnabled)
            .putLong("a.takeProfitCc", a.takeProfitCc)
            .putBoolean("a.gapEnabled", a.gapEnabled)
            .putFloat("a.gapUsd", a.gapUsd.toFloat())
            .putBoolean("a.lateExitEnabled", a.lateExitEnabled)
            .putFloat("a.lateExitUsd", a.lateExitUsd.toFloat())
            .putInt("a.lateExitSecondsLeft", a.lateExitSecondsLeft)
            .putBoolean("a.stopAfterLoss", a.stopAfterLoss)
            .apply()
    }

    private inline fun <reified E : Enum<E>> enumOr(s: String?, d: E): E =
        s?.let { runCatching { enumValueOf<E>(it) }.getOrNull() } ?: d
}

package app.paper15.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.paper15.Paper15App
import app.paper15.core.AutoConfig
import app.paper15.core.Cc
import app.paper15.core.Side
import app.paper15.core.Fmt
import app.paper15.core.net.KalshiEnv
import app.paper15.core.net.KalshiSigner
import app.paper15.data.ApiKey
import app.paper15.data.AppSettings
import app.paper15.data.LiveSettings
import app.paper15.data.TradeEntity
import app.paper15.live.BotService
import app.paper15.live.LiveState
import app.paper15.live.TradeResult
import app.paper15.live.TradingCore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as Paper15App).container

    val live: StateFlow<LiveState> = c.core.state
    val settings: StateFlow<AppSettings> = c.settings.state
    val trades: StateFlow<List<TradeEntity>> = c.db.trades().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    /** Cash of the account trades go to: Kalshi's balance when live, else the paper ledger. */
    val cash: StateFlow<Cc> = combine(trades, settings, live) { t, s, l ->
        if (s.live.enabled) l.liveBalanceCc ?: 0 else TradingCore.cashFrom(t, s.startingCashCc)
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), c.settings.value.startingCashCc)

    /** Wall clock in ms, ticking 4x a second so the countdown is smooth between polls. */
    val clock: StateFlow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(250)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(1_000), System.currentTimeMillis())

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    fun buy(side: Side, contracts: Int) = viewModelScope.launch { report(c.core.buy(side, contracts)) }
    fun sell(side: Side) = viewModelScope.launch { report(c.core.sell(side)) }

    private fun report(r: TradeResult) {
        _messages.tryEmit(
            when (r) {
                is TradeResult.Ok -> r.message
                is TradeResult.Rejected -> r.reason
            },
        )
    }

    fun setBot(on: Boolean) {
        c.settings.update { it.copy(botEnabled = on) }
        if (on) BotService.start(getApplication()) else BotService.stop(getApplication())
    }

    fun updateAuto(f: (AutoConfig) -> AutoConfig) = c.settings.updateAuto(f)
    fun updateSettings(f: (AppSettings) -> AppSettings) = c.settings.update(f)

    fun resetAccount(startingCashCc: Cc) = viewModelScope.launch {
        c.core.resetAccount()
        c.settings.update { it.copy(startingCashCc = startingCashCc) }
        _messages.tryEmit("Paper account reset")
    }

    // ---- Live trading ----

    private val _keys = MutableStateFlow(0)
    /** Bumps when an API key is saved or removed, so screens re-read [keyId]. */
    val keyVersion: StateFlow<Int> = _keys

    fun keyId(env: KalshiEnv): String? = c.secrets.apiKey(env)?.keyId

    /** Checks the key with a signed balance request; saves it only if Kalshi accepts it. Returns an error or null. */
    suspend fun saveKey(env: KalshiEnv, keyId: String, pem: String): String? {
        val key = ApiKey(keyId.trim(), pem.trim())
        runCatching { KalshiSigner.from(key.keyId, key.pem) }.exceptionOrNull()?.let { return it.message }
        return c.core.testKey(env, key).fold(
            onSuccess = { bal ->
                c.secrets.setApiKey(env, key)
                _keys.value++
                c.core.onLiveSettingsChanged()
                _messages.tryEmit("Key works. ${env.label} balance ${Fmt.money(bal)}")
                null
            },
            onFailure = { "Kalshi did not accept it: ${it.message ?: it.javaClass.simpleName}" },
        )
    }

    fun removeKey(env: KalshiEnv) {
        c.secrets.setApiKey(env, null)
        _keys.value++
        if (settings.value.live.env == env) setLive(false)
        c.core.onLiveSettingsChanged()
    }

    fun setLive(on: Boolean) {
        c.settings.update { it.copy(live = it.live.copy(enabled = on && keyId(it.live.env) != null)) }
        c.core.onLiveSettingsChanged()
    }

    fun setLiveEnv(env: KalshiEnv) {
        // Switching exchange turns live off: the user confirms the new one separately.
        c.settings.update { it.copy(live = it.live.copy(env = env, enabled = false)) }
        c.core.onLiveSettingsChanged()
    }

    fun updateLive(f: (LiveSettings) -> LiveSettings) = c.settings.update { it.copy(live = f(it.live)) }

    fun toast(msg: String) {
        _messages.tryEmit(msg)
    }
}

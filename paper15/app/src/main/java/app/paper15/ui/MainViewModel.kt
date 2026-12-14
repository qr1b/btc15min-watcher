package app.paper15.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.paper15.Paper15App
import app.paper15.core.AutoConfig
import app.paper15.core.Cc
import app.paper15.core.Side
import app.paper15.data.AppSettings
import app.paper15.data.TradeEntity
import app.paper15.live.BotService
import app.paper15.live.LiveState
import app.paper15.live.TradeResult
import app.paper15.live.TradingCore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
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
    val cash: StateFlow<Cc> = combine(trades, settings) { t, s -> TradingCore.cashFrom(t, s.startingCashCc) }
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

    fun toast(msg: String) {
        _messages.tryEmit(msg)
    }
}

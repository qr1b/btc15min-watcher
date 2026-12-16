package app.paper15

import android.app.Application
import android.content.Context
import app.paper15.core.backtest.HistoryLoader
import app.paper15.core.net.CoinbaseApi
import app.paper15.core.net.Http
import app.paper15.core.net.KalshiApi
import app.paper15.data.AppDb
import app.paper15.data.HistoryDownloads
import app.paper15.data.KeystoreSecretStore
import app.paper15.data.RoomHistoryCache
import app.paper15.data.SettingsStore
import app.paper15.live.Notifier
import app.paper15.live.TradingCore

class AppContainer(ctx: Context) {
    val db = AppDb.create(ctx)
    val settings = SettingsStore(ctx)
    private val http = Http()
    val kalshi = KalshiApi(http)
    val coinbase = CoinbaseApi(http)
    val notifier = Notifier(ctx)
    val secrets = KeystoreSecretStore(ctx)
    val core = TradingCore(db, settings, kalshi, coinbase, notifier, secrets)
    val historyCache = RoomHistoryCache(db)
    val history = HistoryLoader(kalshi, coinbase, historyCache)
    val downloads = HistoryDownloads(ctx.applicationContext, history)
}

class Paper15App : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.notifier.ensureChannels()
    }
}

package app.paper15.live

import android.os.SystemClock
import android.util.Log
import app.paper15.core.AutoConfig
import app.paper15.core.Cc
import app.paper15.core.ClosedTrade
import app.paper15.core.EntryDecision
import app.paper15.core.ExitDecision
import app.paper15.core.ExitReason
import app.paper15.core.FeeModel
import app.paper15.core.Fmt
import app.paper15.core.Ledger
import app.paper15.core.MarketSnapshot
import app.paper15.core.OpenPosition
import app.paper15.core.Quote
import app.paper15.core.RuleEngine
import app.paper15.core.Settlement
import app.paper15.core.Side
import app.paper15.core.net.CoinbaseApi
import app.paper15.core.net.KMarket
import app.paper15.core.net.KSeries
import app.paper15.core.net.KalshiApi
import app.paper15.core.net.HttpException
import app.paper15.core.net.Http
import app.paper15.core.net.KalshiEnv
import app.paper15.core.net.KalshiSigner
import app.paper15.core.net.KalshiTrading
import app.paper15.core.net.LiveFill
import app.paper15.core.net.OrderAction
import app.paper15.data.ApiKey
import app.paper15.data.MemorySecretStore
import app.paper15.data.SecretStore
import app.paper15.data.AppDb
import app.paper15.data.SettingsStore
import app.paper15.data.TradeEntity
import app.paper15.data.TradeStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class LiveState(
    val market: KMarket? = null,
    val quote: Quote = Quote.EMPTY,
    /** Wall-clock ms of the last successful order book read. */
    val quoteAtMs: Long = 0,
    val btc: Double? = null,
    val btcAtMs: Long = 0,
    val nowSec: Long = System.currentTimeMillis() / 1000,
    val series: KSeries? = null,
    val fees: FeeModel = FeeModel(),
    val error: String? = null,
    val botStatus: String = "Off",
    /** Up (Yes) mid in percent, sampled each poll, for the current market only. */
    val upHistory: List<Pair<Long, Double>> = emptyList(),
    val lastBotAction: String? = null,
    /** Kalshi cash, when trading live; null until first read. */
    val liveBalanceCc: Cc? = null,
    /** Why the live account can't be reached, if it can't. */
    val liveError: String? = null,
) {
    val secondsLeft: Long get() = market?.let { it.closeTs - nowSec } ?: 0
    val quoteFresh: Boolean get() = System.currentTimeMillis() - quoteAtMs < STALE_MS
    val btcFresh: Boolean get() = System.currentTimeMillis() - btcAtMs < STALE_MS

    fun snapshot(): MarketSnapshot? {
        val m = market ?: return null
        val k = m.strike ?: return null
        return MarketSnapshot(m.ticker, nowSec, m.closeTs, k, if (quoteFresh) quote else Quote.EMPTY, btc.takeIf { btcFresh })
    }

    companion object {
        const val STALE_MS = 6_000L
    }
}

sealed interface TradeResult {
    data class Ok(val message: String) : TradeResult
    data class Rejected(val reason: String) : TradeResult
}

/**
 * The live paper-trading engine. Polls Kalshi's public order book and Coinbase spot every
 * 1.5 s while anyone holds it (the visible UI, or the foreground service), runs the auto
 * bot through the shared [RuleEngine], settles closed markets and rolls to the next one.
 */
class TradingCore(
    private val db: AppDb,
    private val settings: SettingsStore,
    private val kalshi: KalshiApi,
    private val coinbase: CoinbaseApi,
    private val notifier: Notifier,
    private val secrets: SecretStore = MemorySecretStore(),
    private val tradingFactory: (KalshiEnv, ApiKey) -> KalshiTrading = { env, k ->
        KalshiTrading(Http(), env, KalshiSigner.from(k.keyId, k.pem))
    },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ledgerLock = Mutex()
    private val _state = MutableStateFlow(LiveState())
    val state: StateFlow<LiveState> = _state.asStateFlow()

    private val holders = HashSet<String>()
    private var loop: Job? = null

    /** (epoch ms, price) samples for the provisional 60 s average. */
    private val btcSamples = ArrayDeque<Pair<Long, Double>>()
    private var lastSettleCheck = 0L
    private var lastMarketRefresh = 0L
    private var lastSeriesRefresh = 0L

    @Synchronized
    fun acquire(who: String) {
        holders += who
        if (loop?.isActive != true) loop = scope.launch { run() }
    }

    @Synchronized
    fun release(who: String) {
        holders -= who
        if (holders.isEmpty()) {
            loop?.cancel()
            loop = null
        }
    }

    private suspend fun run() {
        while (scope.isActive) {
            val t0 = SystemClock.elapsedRealtime()
            try {
                tick()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "tick failed", e)
                _state.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
            }
            delay((POLL_MS - (SystemClock.elapsedRealtime() - t0)).coerceAtLeast(200))
        }
    }

    private suspend fun tick() = kotlinx.coroutines.coroutineScope {
        val nowMs = System.currentTimeMillis()
        val now = nowMs / 1000

        if (_state.value.series == null || nowMs - lastSeriesRefresh > 30 * 60_000) {
            runCatching { kalshi.series() }.onSuccess { s ->
                lastSeriesRefresh = nowMs
                _state.update { it.copy(series = s) }
            }
        }
        val fees = (_state.value.series?.feeModel(settings.value.feePrecisionCc)) ?: FeeModel(precisionCc = settings.value.feePrecisionCc)

        // Roll over to the current market when the old one has closed (or none is loaded).
        var market = _state.value.market
        if (market == null || now >= market.closeTs || nowMs - lastMarketRefresh > 60_000) {
            val open = kalshi.openMarkets().firstOrNull { it.closeTs > now }
            if (open != null) {
                market = open
                lastMarketRefresh = nowMs
            } else if (market != null && now >= market.closeTs) {
                market = null
            }
        }

        val book = market?.let { m -> async { runCatching { kalshi.orderBook(m.ticker) } } }
        val spot = async { runCatching { coinbase.spot() } }
        val q = book?.await()
        val b = spot.await()

        b.getOrNull()?.let { p ->
            synchronized(btcSamples) {
                btcSamples.addLast(nowMs to p)
                while (btcSamples.isNotEmpty() && btcSamples.first().first < nowMs - 20 * 60_000) btcSamples.removeFirst()
            }
        }
        val prev = _state.value
        val newQuote = q?.getOrNull()
        val marketChanged = prev.market?.ticker != market?.ticker
        val mid = newQuote?.mid(Side.UP)
        val hist = (if (marketChanged) emptyList() else prev.upHistory).let { h ->
            if (mid != null) (h + (nowMs to mid / 10.0)).takeLast(MAX_HISTORY) else h
        }
        _state.value = prev.copy(
            upHistory = hist,
            market = market,
            quote = newQuote ?: if (marketChanged) Quote.EMPTY else prev.quote,
            quoteAtMs = if (newQuote != null) nowMs else if (marketChanged) 0 else prev.quoteAtMs,
            btc = b.getOrNull() ?: prev.btc,
            btcAtMs = if (b.isSuccess) nowMs else prev.btcAtMs,
            nowSec = now,
            fees = fees,
            error = q?.exceptionOrNull()?.message ?: b.exceptionOrNull()?.message
                ?: if (market == null) "Waiting for the next market to open" else null,
        )

        refreshBalance()
        if (settings.value.botEnabled) runBot(fees) else _state.update { it.copy(botStatus = "Off") }

        if (nowMs - lastSettleCheck > 5_000) {
            lastSettleCheck = nowMs
            settlePending(now)
        }
    }

    /** Tests set the market and quote directly instead of polling. */
    internal fun injectState(f: (LiveState) -> LiveState) = _state.update(f)

    // ---------------- Account ----------------

    /** True while trades go to Kalshi with real money. */
    val isLive: Boolean get() = settings.value.live.enabled

    /** Cash of the account trades go to now: Kalshi's balance, or the paper ledger's. */
    suspend fun cashCc(): Cc =
        if (isLive) _state.value.liveBalanceCc ?: 0 else cashFrom(db.trades().all(), settings.value.startingCashCc)

    private var cachedClient: Pair<String, KalshiTrading>? = null

    /** The signed Kalshi client for the chosen exchange, or null without a usable key. */
    private fun liveClient(): KalshiTrading? {
        val env = settings.value.live.env
        val key = secrets.apiKey(env) ?: return null
        val tag = "${env.name}|${key.keyId}|${key.pem.hashCode()}"
        cachedClient?.let { if (it.first == tag) return it.second }
        val c = runCatching { tradingFactory(env, key) }.getOrNull() ?: return null
        cachedClient = tag to c
        return c
    }

    /** Checks a key before it is saved: signs a balance request with it. */
    suspend fun testKey(env: KalshiEnv, key: ApiKey): Result<Cc> = runCatching { tradingFactory(env, key).balanceCc() }

    private var lastBalanceAt = 0L

    internal suspend fun refreshBalance(force: Boolean = false) {
        if (!isLive) {
            if (_state.value.liveBalanceCc != null || _state.value.liveError != null) {
                _state.update { it.copy(liveBalanceCc = null, liveError = null) }
            }
            return
        }
        val now = System.currentTimeMillis()
        if (!force && now - lastBalanceAt < BALANCE_MS) return
        lastBalanceAt = now
        val c = liveClient()
        if (c == null) {
            _state.update { it.copy(liveError = "Add your ${settings.value.live.env.label.lowercase()} API key in Settings") }
            return
        }
        runCatching { c.balanceCc() }
            .onSuccess { b -> _state.update { it.copy(liveBalanceCc = b, liveError = null) } }
            .onFailure { e -> _state.update { it.copy(liveError = "Kalshi: ${e.message ?: e.javaClass.simpleName}") } }
    }

    /** Called by Settings after the account mode or key changes. */
    fun onLiveSettingsChanged() {
        cachedClient = null
        lastBalanceAt = 0
        scope.launch { refreshBalance(force = true) }
    }

    /** Closed live P&L since local midnight. */
    private fun liveTodayPnl(trades: List<TradeEntity>): Cc {
        val midnight = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond()
        return trades.filter { it.live && !it.isOpen && (it.exitTs ?: 0) >= midnight }.sumOf { it.pnlCc ?: 0 }
    }

    /** Why a live buy costing [cost] may not go out, or null if it may. */
    private suspend fun liveGate(cost: Cc): String? {
        val l = settings.value.live
        if (cost > l.maxOrderCc) return "Over your live order limit of ${Fmt.money(l.maxOrderCc)}"
        val day = liveTodayPnl(db.trades().all())
        if (day <= -l.dailyLossCapCc) return "Daily live loss limit reached (${Fmt.signedMoney(day)} today)"
        val bal = _state.value.liveBalanceCc ?: return "Kalshi balance not loaded yet"
        if (cost > bal) return "Not enough cash on Kalshi"
        return null
    }

    private class Refused(msg: String) : Exception(msg)

    /**
     * Sends an order once. If the answer is lost (timeout, dropped connection) the order
     * may still have gone through, so it is looked up by its client id instead of resent.
     */
    private suspend fun sendOnce(c: KalshiTrading, place: suspend () -> LiveFill, find: suspend () -> LiveFill?): LiveFill {
        try {
            return place()
        } catch (e: HttpException) {
            throw Refused("Kalshi refused the order: ${e.message}")
        } catch (e: java.io.IOException) {
            repeat(3) { i ->
                delay(1_000L * (i + 1))
                runCatching { find() }.getOrNull()?.let { return it }
            }
            throw Refused("No answer from Kalshi, and the order was not found. Check the Kalshi app before trading again.")
        }
    }

    /** Buys on the current account. Paper fills at [ask]; live sends an IOC limit there. */
    private suspend fun executeBuy(m: KMarket, side: Side, n: Int, ask: Int, fee: Cc, auto: Boolean): TradeEntity {
        if (!isLive) {
            val lot = newLot(m, side, n, ask, fee, auto)
            return lot.copy(id = db.trades().insert(lot))
        }
        liveGate(Ledger.buyCost(n, ask, fee))?.let { throw Refused(it) }
        val c = liveClient() ?: throw Refused("Add your Kalshi API key in Settings")
        val cid = "p15-" + java.util.UUID.randomUUID()
        val f = sendOnce(c, { c.place(m.ticker, side, OrderAction.BUY, n, ask, cid) }, { c.findOrder(m.ticker, side, cid, ask) })
        refreshBalance(force = true)
        if (f.filled == 0) throw Refused("Nothing filled at ${Fmt.pct(ask)}: the price moved. No money was spent.")
        val lot = newLot(m, side, f.filled, f.avgPrice, f.feeCc, auto).copy(
            live = true, costOverrideCc = f.notionalCc + f.feeCc, orderId = f.orderId,
        )
        return lot.copy(id = db.trades().insert(lot))
    }

    /** What a sale did: contracts sold (may be fewer than held when live) and their P&L. */
    private data class Sold(val contracts: Int, val pnlCc: Cc, val price: Int)

    /** Sells [lots] (one side, one account) at [bid]. */
    private suspend fun executeSell(m: KMarket, side: Side, lots: List<TradeEntity>, bid: Int, fee: Cc, reason: ExitReason): Sold {
        val n = lots.sumOf { it.contracts }
        if (lots.none { it.live }) return Sold(n, closeLots(lots, bid, fee, reason), bid)
        val c = liveClient() ?: throw Refused("Add your Kalshi API key in Settings")
        val cid = "p15-" + java.util.UUID.randomUUID()
        val f = sendOnce(c, { c.place(m.ticker, side, OrderAction.SELL, n, bid, cid) }, { c.findOrder(m.ticker, side, cid, bid) })
        refreshBalance(force = true)
        if (f.filled == 0) throw Refused("Nothing sold at ${Fmt.pct(bid)}: the bid moved. Still holding $n.")
        return Sold(f.filled, closeFilled(lots, f.filled, f.notionalCc, f.feeCc, f.avgPrice, reason), f.avgPrice)
    }

    // ---------------- Manual trading ----------------

    suspend fun buy(side: Side, contracts: Int): TradeResult = ledgerLock.withLock {
        val s = _state.value
        val m = s.market ?: return TradeResult.Rejected("No open market")
        if (s.secondsLeft <= 0) return TradeResult.Rejected("Market closed")
        if (!s.quoteFresh) return TradeResult.Rejected("Prices are stale")
        val ask = s.quote.ask(side) ?: return TradeResult.Rejected("No ${side.label} ask on the book")
        if (contracts <= 0) return TradeResult.Rejected("Enter a size")
        val fee = s.fees.buyFee(contracts, ask)
        val cost = Ledger.buyCost(contracts, ask, fee)
        if (!isLive && cost > cashCc()) return TradeResult.Rejected("Not enough paper cash")
        try {
            val lot = executeBuy(m, side, contracts, ask, fee, auto = false)
            val part = if (lot.contracts < contracts) " (${lot.contracts} of $contracts filled)" else ""
            TradeResult.Ok("${if (lot.live) "Live: bought" else "Bought"} ${lot.contracts} ${side.label} at ${Fmt.pct(lot.entryPrice)}$part")
        } catch (e: Refused) {
            TradeResult.Rejected(e.message ?: "Order refused")
        }
    }

    /** Sells every open lot of [side] in the current market, on the current account, at the bid. */
    suspend fun sell(side: Side): TradeResult = ledgerLock.withLock {
        val s = _state.value
        val m = s.market ?: return TradeResult.Rejected("No open market")
        if (!s.quoteFresh) return TradeResult.Rejected("Prices are stale")
        val bid = s.quote.bid(side) ?: return TradeResult.Rejected("No ${side.label} bid on the book")
        val live = isLive
        val lots = db.trades().forTicker(m.ticker).filter { it.isOpen && it.sideEnum == side && it.live == live }
        if (lots.isEmpty()) return TradeResult.Rejected("Nothing to sell")
        val fee = s.fees.sellFee(lots.sumOf { it.contracts }, bid)
        try {
            val r = executeSell(m, side, lots, bid, fee, ExitReason.MANUAL)
            TradeResult.Ok("${if (live) "Live: sold" else "Sold"} ${r.contracts} ${side.label} at ${Fmt.pct(r.price)}, ${Fmt.signedMoney(r.pnlCc)}")
        } catch (e: Refused) {
            TradeResult.Rejected(e.message ?: "Order refused")
        }
    }

    /** Clears the paper account only; live records stay. */
    suspend fun resetAccount() = ledgerLock.withLock { db.trades().clearPaper() }

    // ---------------- Bot ----------------

    private var liveCooldownUntil = 0L

    private suspend fun runBot(fees: FeeModel) = ledgerLock.withLock {
        val s = _state.value
        val snap = s.snapshot()
        if (snap == null || !s.quoteFresh) {
            _state.update { it.copy(botStatus = "Waiting for live prices") }
            return
        }
        val cfg: AutoConfig = settings.value.auto
        val engine = RuleEngine(fees)
        val m = s.market!!
        val lots = db.trades().forTicker(snap.ticker)

        // Exits on auto positions of both accounts, so a stop loss keeps working on a
        // live position even after switching back to paper (manual positions are the user's).
        for (live in listOf(false, true)) for (side in Side.entries) {
            val open = lots.filter { it.isOpen && it.auto && it.sideEnum == side && it.live == live }
            if (open.isEmpty()) continue
            if (live && System.currentTimeMillis() < liveCooldownUntil) continue
            val pos = OpenPosition(side, open.sumOf { it.contracts }, open.sumOf { it.costCc })
            val d = engine.evaluateExit(pos, snap, cfg)
            if (d is ExitDecision.Sell) {
                try {
                    val r = executeSell(m, side, open, d.price, d.fee, d.reason)
                    val msg = "${d.reason.label}: sold ${r.contracts} ${side.label} at ${Fmt.pct(r.price)}, ${Fmt.signedMoney(r.pnlCc)}"
                    _state.update { it.copy(lastBotAction = (if (live) "Live. " else "") + msg) }
                    if (settings.value.notifyTrades) notifier.trade(if (live) "Live auto sell" else "Auto sell", msg)
                    onAutoClosed(r.pnlCc, "${d.reason.label} on ${side.label}")
                } catch (e: Refused) {
                    liveCooldownUntil = System.currentTimeMillis() + LIVE_RETRY_MS
                    _state.update { it.copy(lastBotAction = "Live sell failed: ${e.message}") }
                }
            }
        }
        if (!settings.value.botEnabled) return@withLock

        val live = isLive
        if (live) {
            val day = liveTodayPnl(db.trades().all())
            if (day <= -settings.value.live.dailyLossCapCc) {
                settings.update { it.copy(botEnabled = false) }
                val msg = "Live losses today are ${Fmt.signedMoney(day)}, at your daily limit. Auto is off."
                _state.update { it.copy(botStatus = "Off", lastBotAction = msg) }
                notifier.trade("Auto stopped: daily live loss limit", msg)
                return@withLock
            }
            if (System.currentTimeMillis() < liveCooldownUntil) return@withLock
        }
        val mine = lots.filter { it.live == live }
        // One entry per buy: a live lot split by a partial sale keeps its order id.
        val entries = mine.filter { it.auto }.distinctBy { it.orderId ?: "#${it.id}" }.size
        val cash = if (live) minOf(cashCc(), settings.value.live.maxOrderCc) else cashCc()
        when (val e = engine.evaluateEntry(snap, cfg, entries, cash)) {
            is EntryDecision.Buy -> try {
                val lot = executeBuy(m, e.side, e.contracts, e.price, e.fee, auto = true)
                val msg = "Bought ${lot.contracts} ${e.side.label} at ${Fmt.pct(lot.entryPrice)} for ${Fmt.money(lot.costCc)}"
                _state.update { it.copy(botStatus = "Entered", lastBotAction = (if (live) "Live. " else "") + msg) }
                if (settings.value.notifyTrades) notifier.trade(if (live) "Live auto buy" else "Auto buy", msg)
            } catch (x: Refused) {
                liveCooldownUntil = System.currentTimeMillis() + LIVE_RETRY_MS
                _state.update { it.copy(botStatus = x.message ?: "Order refused", lastBotAction = "Live buy not filled: ${x.message}") }
            }
            is EntryDecision.Wait -> _state.update { it.copy(botStatus = e.reason) }
        }
    }

    // ---------------- Settlement ----------------

    internal suspend fun settlePending(now: Long) {
        val pending = db.trades().awaitingSettlement(now)
        if (pending.isEmpty()) return
        for ((ticker, lots) in pending.groupBy { it.ticker }) {
            val official = runCatching { kalshi.market(ticker) }.getOrNull()?.result
            ledgerLock.withLock {
                // Re-read inside the lock in case a sale raced us.
                val fresh = db.trades().forTicker(ticker).filter { it.status == TradeStatus.OPEN || it.status == TradeStatus.PROVISIONAL }
                if (fresh.isEmpty()) return@withLock
                val close = fresh.first().closeTs
                val strike = fresh.first().strike
                // Only a first close counts for "stop after a loss": lots already settled
                // provisionally were counted then.
                val autoOpen = fresh.filter { it.isOpen && it.auto }
                if (official != null) {
                    val changed = fresh.filter { it.status == TradeStatus.PROVISIONAL && it.result != official.kalshi }
                    val pnl = settleLots(fresh, official, TradeStatus.SETTLED)
                    if (autoOpen.isNotEmpty()) {
                        onAutoClosed(autoOpen.sumOf { Settlement.pnlCc(it.sideEnum, it.contracts, it.costCc, official) }, "Settled ${official.label}")
                    }
                    if (settings.value.notifySettlements) {
                        val note = if (changed.isNotEmpty()) " (corrected from provisional)" else ""
                        if (fresh.any { it.isOpen } || changed.isNotEmpty()) {
                            notifier.settlement("Settled ${official.label}$note", "$ticker: ${Fmt.signedMoney(pnl)}")
                        }
                    }
                } else if (Settlement.shouldSettleProvisionally(now, close) && fresh.any { it.isOpen && !it.live }) {
                    val samples = synchronized(btcSamples) { btcSamples.toList() }
                    val guess = Settlement.provisionalResult(samples, close, strike)
                        ?: runCatching { coinbase.minuteCloses(close - 60, close - 60)[close] }.getOrNull()
                            ?.let { if (it >= strike) Side.UP else Side.DOWN }
                    if (guess != null) {
                        val pnl = settleLots(fresh.filter { it.isOpen && !it.live }, guess, TradeStatus.PROVISIONAL)
                        val autoPaper = autoOpen.filter { !it.live }
                        if (autoPaper.isNotEmpty()) {
                            onAutoClosed(autoPaper.sumOf { Settlement.pnlCc(it.sideEnum, it.contracts, it.costCc, guess) }, "Provisionally settled ${guess.label}")
                        }
                        if (settings.value.notifySettlements) {
                            notifier.settlement("Provisionally ${guess.label}", "$ticker: ${Fmt.signedMoney(pnl)} from Coinbase; awaiting Kalshi")
                        }
                    }
                }
            }
        }
    }

    // ---------------- Helpers ----------------

    /**
     * Called when auto positions close (sold or settled) with their combined P&L. With
     * "stop after a loss" on, a loss switches the bot off; the foreground service sees
     * that and stops itself. The user turns it back on in the Auto tab.
     */
    private fun onAutoClosed(pnlCc: Cc, what: String) {
        val st = settings.value
        if (pnlCc >= 0 || !st.auto.stopAfterLoss || !st.botEnabled) return
        settings.update { it.copy(botEnabled = false) }
        val msg = "$what: ${Fmt.signedMoney(pnlCc)}. Auto is off until you turn it back on."
        _state.update { it.copy(botStatus = "Off", lastBotAction = "Stopped after a loss. $msg") }
        notifier.trade("Auto stopped after a loss", msg)
    }

    private fun newLot(m: KMarket, side: Side, contracts: Int, price: Int, fee: Cc, auto: Boolean) = TradeEntity(
        ticker = m.ticker, closeTs = m.closeTs, strike = m.strike ?: 0.0, side = side.name, contracts = contracts,
        entryPrice = price, entryFeeCc = fee, entryTs = System.currentTimeMillis() / 1000, auto = auto,
    )

    private suspend fun closeLots(lots: List<TradeEntity>, price: Int, fee: Cc, reason: ExitReason): Cc {
        val fees = Ledger.allocateFee(lots.map { it.contracts }, fee)
        val now = System.currentTimeMillis() / 1000
        val closed = lots.mapIndexed { i, t ->
            t.copy(
                status = TradeStatus.SOLD, exitPrice = price, exitFeeCc = fees[i], exitTs = now, exitReason = reason.name,
                pnlCc = Ledger.salePnl(t.contracts, t.costCc, price, fees[i]),
            )
        }
        db.trades().update(closed)
        return closed.sumOf { it.pnlCc ?: 0 }
    }

    /**
     * Closes [filled] contracts of [lots], oldest first, for a live sale that may be
     * partial. A lot sold in part is split: the sold share becomes its own closed row
     * and the rest stays open with the rest of the cost.
     */
    private suspend fun closeFilled(lots: List<TradeEntity>, filled: Int, proceedsCc: Cc, feeCc: Cc, price: Int, reason: ExitReason): Cc {
        var left = filled
        val take = lots.sortedBy { it.entryTs }.map { t -> val k = minOf(t.contracts, left); left -= k; t to k }.filter { it.second > 0 }
        val proceeds = Ledger.allocateFee(take.map { it.second }, proceedsCc)
        val fees = Ledger.allocateFee(take.map { it.second }, feeCc)
        val now = System.currentTimeMillis() / 1000
        var pnl = 0L
        take.forEachIndexed { i, (t, k) ->
            if (k == t.contracts) {
                val p = proceeds[i] - fees[i] - t.costCc
                db.trades().update(listOf(t.copy(status = TradeStatus.SOLD, exitPrice = price, exitFeeCc = fees[i], exitTs = now, exitReason = reason.name, pnlCc = p)))
                pnl += p
            } else {
                val cost = t.costCc * k / t.contracts
                val entryFee = t.entryFeeCc * k / t.contracts
                val p = proceeds[i] - fees[i] - cost
                db.trades().insert(
                    t.copy(
                        id = 0, contracts = k, entryFeeCc = entryFee, costOverrideCc = cost, status = TradeStatus.SOLD,
                        exitPrice = price, exitFeeCc = fees[i], exitTs = now, exitReason = reason.name, pnlCc = p,
                    ),
                )
                db.trades().update(listOf(t.copy(contracts = t.contracts - k, entryFeeCc = t.entryFeeCc - entryFee, costOverrideCc = t.costCc - cost)))
                pnl += p
            }
        }
        return pnl
    }

    private suspend fun settleLots(lots: List<TradeEntity>, result: Side, status: String): Cc {
        val settled = lots.map { t ->
            t.copy(
                status = status, exitPrice = if (t.sideEnum == result) 1000 else 0, exitFeeCc = 0,
                exitTs = t.closeTs, exitReason = ExitReason.SETTLED.name, result = result.kalshi,
                pnlCc = Settlement.pnlCc(t.sideEnum, t.contracts, t.costCc, result),
            )
        }
        db.trades().update(settled)
        return settled.sumOf { it.pnlCc ?: 0 }
    }

    companion object {
        private const val TAG = "Paper15"
        const val POLL_MS = 1_500L
        private const val BALANCE_MS = 10_000L
        /** After a live order fails or fills nothing, the bot waits this long before another. */
        private const val LIVE_RETRY_MS = 5_000L
        private const val MAX_HISTORY = 700

        /** Cash = starting balance + realised P&L - cost of open lots. */
        fun cashFrom(trades: List<TradeEntity>, startingCashCc: Cc): Cc =
            startingCashCc + trades.filter { !it.live }.sumOf { if (it.isOpen) -it.costCc else it.pnlCc ?: 0 }

        fun closedTrades(trades: List<TradeEntity>): List<ClosedTrade> = trades.filter { !it.isOpen && it.pnlCc != null }.map {
            ClosedTrade(it.exitTs ?: it.entryTs, it.pnlCc!!, it.contracts, it.entryPrice, it.entryFeeCc)
        }
    }
}

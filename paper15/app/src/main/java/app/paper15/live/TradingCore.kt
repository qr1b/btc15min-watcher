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

        if (settings.value.botEnabled) runBot(fees) else _state.update { it.copy(botStatus = "Off") }

        if (nowMs - lastSettleCheck > 5_000) {
            lastSettleCheck = nowMs
            settlePending(now)
        }
    }

    // ---------------- Account ----------------

    suspend fun cashCc(): Cc = cashFrom(db.trades().all(), settings.value.startingCashCc)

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
        if (cost > cashCc()) return TradeResult.Rejected("Not enough paper cash")
        db.trades().insert(newLot(m, side, contracts, ask, fee, auto = false))
        TradeResult.Ok("Bought $contracts ${side.label} at ${Fmt.pct(ask)}")
    }

    /** Sells every open lot of [side] in the current market at the bid. */
    suspend fun sell(side: Side): TradeResult = ledgerLock.withLock {
        val s = _state.value
        val m = s.market ?: return TradeResult.Rejected("No open market")
        if (!s.quoteFresh) return TradeResult.Rejected("Prices are stale")
        val bid = s.quote.bid(side) ?: return TradeResult.Rejected("No ${side.label} bid on the book")
        val lots = db.trades().forTicker(m.ticker).filter { it.isOpen && it.sideEnum == side }
        if (lots.isEmpty()) return TradeResult.Rejected("Nothing to sell")
        val fee = s.fees.sellFee(lots.sumOf { it.contracts }, bid)
        val pnl = closeLots(lots, bid, fee, ExitReason.MANUAL)
        TradeResult.Ok("Sold ${lots.sumOf { it.contracts }} ${side.label} at ${Fmt.pct(bid)}, ${Fmt.signedMoney(pnl)}")
    }

    suspend fun resetAccount() = ledgerLock.withLock { db.trades().clear() }

    // ---------------- Bot ----------------

    private suspend fun runBot(fees: FeeModel) = ledgerLock.withLock {
        val s = _state.value
        val snap = s.snapshot()
        if (snap == null || !s.quoteFresh) {
            _state.update { it.copy(botStatus = "Waiting for live prices") }
            return
        }
        val cfg: AutoConfig = settings.value.auto
        val engine = RuleEngine(fees)
        val lots = db.trades().forTicker(snap.ticker)

        // Exits on auto positions (manual positions are left to the user).
        for (side in Side.entries) {
            val open = lots.filter { it.isOpen && it.auto && it.sideEnum == side }
            if (open.isEmpty()) continue
            val pos = OpenPosition(side, open.sumOf { it.contracts }, open.sumOf { it.costCc })
            val d = engine.evaluateExit(pos, snap, cfg)
            if (d is ExitDecision.Sell) {
                val pnl = closeLots(open, d.price, d.fee, d.reason)
                val msg = "${d.reason.label}: sold ${pos.contracts} ${side.label} at ${Fmt.pct(d.price)}, ${Fmt.signedMoney(pnl)}"
                _state.update { it.copy(lastBotAction = msg) }
                if (settings.value.notifyTrades) notifier.trade("Auto sell", msg)
                onAutoClosed(pnl, "${d.reason.label} on ${side.label}")
            }
        }
        if (!settings.value.botEnabled) return@withLock

        val entries = lots.count { it.auto }
        when (val e = engine.evaluateEntry(snap, cfg, entries, cashCc())) {
            is EntryDecision.Buy -> {
                val m = s.market!!
                db.trades().insert(newLot(m, e.side, e.contracts, e.price, e.fee, auto = true))
                val msg = "Bought ${e.contracts} ${e.side.label} at ${Fmt.pct(e.price)} for ${Fmt.money(e.totalCost)}"
                _state.update { it.copy(botStatus = "Entered", lastBotAction = msg) }
                if (settings.value.notifyTrades) notifier.trade("Auto buy", msg)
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
                } else if (Settlement.shouldSettleProvisionally(now, close) && fresh.any { it.isOpen }) {
                    val samples = synchronized(btcSamples) { btcSamples.toList() }
                    val guess = Settlement.provisionalResult(samples, close, strike)
                        ?: runCatching { coinbase.minuteCloses(close - 60, close - 60)[close] }.getOrNull()
                            ?.let { if (it >= strike) Side.UP else Side.DOWN }
                    if (guess != null) {
                        val pnl = settleLots(fresh.filter { it.isOpen }, guess, TradeStatus.PROVISIONAL)
                        if (autoOpen.isNotEmpty()) {
                            onAutoClosed(autoOpen.sumOf { Settlement.pnlCc(it.sideEnum, it.contracts, it.costCc, guess) }, "Provisionally settled ${guess.label}")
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
        private const val MAX_HISTORY = 700

        /** Cash = starting balance + realised P&L - cost of open lots. */
        fun cashFrom(trades: List<TradeEntity>, startingCashCc: Cc): Cc =
            startingCashCc + trades.sumOf { if (it.isOpen) -it.costCc else it.pnlCc ?: 0 }

        fun closedTrades(trades: List<TradeEntity>): List<ClosedTrade> = trades.filter { !it.isOpen && it.pnlCc != null }.map {
            ClosedTrade(it.exitTs ?: it.entryTs, it.pnlCc!!, it.contracts, it.entryPrice, it.entryFeeCc)
        }
    }
}

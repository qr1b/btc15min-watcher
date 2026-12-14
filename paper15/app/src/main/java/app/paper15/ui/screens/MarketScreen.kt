package app.paper15.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.paper15.R
import app.paper15.core.FeeModel
import app.paper15.core.Fmt
import app.paper15.core.Ledger
import app.paper15.core.OpenPosition
import app.paper15.core.RuleEngine
import app.paper15.core.Side
import app.paper15.core.Units
import app.paper15.data.TradeEntity
import app.paper15.data.TradeStatus
import app.paper15.live.LiveState
import app.paper15.ui.MainViewModel
import app.paper15.ui.components.Chips
import app.paper15.ui.components.DistanceTrack
import app.paper15.ui.components.Hairline
import app.paper15.ui.components.LineChart
import app.paper15.ui.components.ProbabilityBar
import app.paper15.ui.components.KeyValue
import app.paper15.ui.components.Note
import app.paper15.ui.components.NumberField
import app.paper15.ui.components.QuietButton
import app.paper15.ui.components.SectionLabel
import app.paper15.ui.components.Segmented
import app.paper15.ui.components.SideButton
import app.paper15.ui.components.Tag
import app.paper15.ui.components.TickingText
import app.paper15.ui.components.pnlColor
import app.paper15.ui.theme.P
import app.paper15.ui.theme.Space
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val TIME = DateTimeFormatter.ofPattern("h:mm a").withZone(ZoneId.systemDefault())

@Composable
fun MarketScreen(vm: MainViewModel) {
    val s by vm.live.collectAsStateWithLifecycle()
    val trades by vm.trades.collectAsStateWithLifecycle()
    val cash by vm.cash.collectAsStateWithLifecycle()
    val clock by vm.clock.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val m = s.market
    val left = m?.let { (it.closeTs * 1000 - clock).coerceAtLeast(0) / 1000 } ?: 0

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Space.m),
    ) {
        // Header: live state + cash, then the question and its 15-minute window
        Row(Modifier.fillMaxWidth().padding(top = Space.m), verticalAlignment = Alignment.CenterVertically) {
            LiveDot(s)
            Spacer(Modifier.width(Space.s))
            Text(
                when {
                    m == null -> "Connecting"
                    s.quoteFresh -> "Live"
                    else -> "Reconnecting"
                },
                style = MaterialTheme.typography.labelMedium, color = P.palette.muted, modifier = Modifier.weight(1f),
            )
            Text("Cash ", style = MaterialTheme.typography.labelMedium, color = P.palette.muted)
            Text(Fmt.money(cash), style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.height(Space.m))
        Text(m?.title ?: "BTC price up or down in next 15 mins", style = MaterialTheme.typography.titleLarge)
        Text(
            m?.let { "${TIME.format(Instant.ofEpochSecond(it.openTs))} - ${TIME.format(Instant.ofEpochSecond(it.closeTs))}  ·  ${it.ticker}" } ?: "KXBTC15M",
            style = MaterialTheme.typography.bodySmall, color = P.palette.muted,
        )

        // Countdown
        Spacer(Modifier.height(Space.l))
        Text(
            if (m == null) "--:--" else Fmt.countdown(left),
            style = MaterialTheme.typography.displayLarge,
            color = if (m != null && left <= 60) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
        Text(
            if (m == null) (s.error ?: "Loading market") else "until close",
            style = MaterialTheme.typography.bodySmall, color = P.palette.muted,
        )
        if (m != null) {
            Spacer(Modifier.height(Space.s))
            ProgressLine(fraction = 1f - left / 900f)
        }

        // Odds
        SectionLabel("Odds")
        Row(Modifier.fillMaxWidth()) {
            OddsColumn("Up", "Yes", s.quote.yesAsk, s.quote.yesBid, true, Modifier.weight(1f))
            Box(Modifier.width(1.dp).height(88.dp).background(P.palette.hairline))
            OddsColumn("Down", "No", s.quote.noAsk, s.quote.noBid, false, Modifier.weight(1f).padding(start = Space.m))
        }
        Spacer(Modifier.height(Space.m))
        ProbabilityBar(s.quote.mid(Side.UP)?.let { it / 10.0 }, Modifier.fillMaxWidth())
        if (!s.quoteFresh && m != null) Note("Order book not updated for a few seconds; trading paused until it refreshes.")
        Spacer(Modifier.height(Space.m))
        LineChart(
            s.upHistory.map { it.second }, Modifier.fillMaxWidth().height(96.dp),
            baseline = 50.0, color = MaterialTheme.colorScheme.primary, range = 0.0..100.0,
            label = { "${it.toInt()}%" }, empty = "Up odds chart fills in as prices stream",
        )
        Text("Up odds since you opened this market", style = MaterialTheme.typography.labelSmall, color = P.palette.muted)

        // BTC vs price to beat
        SectionLabel("Bitcoin")
        val strike = m?.strike
        val dist = if (s.btc != null && strike != null) s.btc!! - strike else null
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                TickingText(Fmt.usd(s.btc), s.btc, MaterialTheme.typography.headlineMedium)
                Text("Coinbase BTC-USD (proxy)", style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    dist?.let { "${Fmt.signedUsd(it)} ${if (it >= 0) "above" else "below"}" } ?: "--",
                    style = MaterialTheme.typography.titleMedium,
                    color = when {
                        dist == null -> P.palette.muted
                        dist >= 0 -> P.palette.up
                        else -> P.palette.down
                    },
                )
                Text("vs price to beat", style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
            }
        }
        Spacer(Modifier.height(Space.m))
        DistanceTrack(dist, settings.auto.cushionUsd.takeIf { settings.auto.cushionEnabled }, Modifier.fillMaxWidth())
        Spacer(Modifier.height(Space.s))
        Hairline()
        KeyValue("Price to beat", Fmt.usd(strike))

        // Ticket
        SectionLabel("Trade")
        Ticket(vm, s, cash, settings.feePrecisionCc)

        // Positions in this market
        val here = trades.filter { it.ticker == m?.ticker && it.isOpen }
        if (here.isNotEmpty()) {
            SectionLabel("Position")
            for (side in Side.entries) {
                val lots = here.filter { it.sideEnum == side }
                if (lots.isNotEmpty()) PositionRow(side, lots, s, onSell = { vm.sell(side) })
            }
        }

        // Positions in closed markets awaiting a result
        val waiting = trades.filter { (it.isOpen && it.ticker != m?.ticker) || it.status == TradeStatus.PROVISIONAL }
        if (waiting.isNotEmpty()) {
            SectionLabel("Awaiting settlement")
            waiting.groupBy { it.ticker }.forEach { (t, lots) ->
                val prov = lots.any { it.status == TradeStatus.PROVISIONAL }
                KeyValue(
                    "$t  ${lots.first().sideEnum.label}",
                    if (prov) "Provisional ${Fmt.signedMoney(lots.sumOf { it.pnlCc ?: 0 })}" else "Waiting for Kalshi",
                )
                Hairline()
            }
        }

        // Rules
        SectionLabel("Settlement rule")
        RulesBlock(m?.rulesPrimary, m?.rulesSecondary)
        Spacer(Modifier.height(Space.xl))
    }
}

@Composable
private fun LiveDot(s: LiveState) {
    val ok = s.market != null && s.quoteFresh
    val alpha by animateFloatAsState(if (ok) 1f else 0.35f, label = "dot")
    Box(
        Modifier.size(8.dp).clip(CircleShape)
            .background((if (ok) MaterialTheme.colorScheme.primary else P.palette.muted).copy(alpha = alpha)),
    )
}

@Composable
private fun ProgressLine(fraction: Float) {
    Box(Modifier.fillMaxWidth().height(2.dp).background(P.palette.hairline)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(2.dp).background(MaterialTheme.colorScheme.primary))
    }
}

@Composable
private fun OddsColumn(name: String, kalshi: String, ask: Int?, bid: Int?, up: Boolean, modifier: Modifier) {
    val c = if (up) P.palette.up else P.palette.down
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = MaterialTheme.typography.titleSmall, color = c)
            Spacer(Modifier.width(6.dp))
            Text(kalshi, style = MaterialTheme.typography.labelSmall, color = P.palette.muted)
        }
        TickingText(Fmt.pct(ask), ask?.toDouble(), MaterialTheme.typography.displaySmall)
        Text("Bid ${Fmt.pct(bid)}  ·  Ask ${Fmt.pct(ask)}", style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
    }
}

@Composable
private fun Ticket(vm: MainViewModel, s: LiveState, cash: Long, precision: Long) {
    var byDollars by rememberSaveable { mutableStateOf(true) }
    var dollars by rememberSaveable { mutableStateOf(25.0) }
    var contracts by rememberSaveable { mutableStateOf(25.0) }
    val fees: FeeModel = s.fees.copy(precisionCc = precision)
    val engine = RuleEngine(fees)
    val tradable = s.market != null && s.quoteFresh && s.secondsLeft > 0

    Row(verticalAlignment = Alignment.CenterVertically) {
        Segmented(listOf(true, false), byDollars, { if (it) "Dollars" else "Contracts" }, { byDollars = it }, Modifier.weight(1f))
        Spacer(Modifier.width(Space.m))
        if (byDollars) {
            NumberField(dollars, { dollars = it }, Modifier.weight(1f), prefix = "$", decimals = 2)
        } else {
            NumberField(contracts, { contracts = it }, Modifier.weight(1f), suffix = " ct")
        }
    }
    Spacer(Modifier.height(Space.s))
    val presets = listOf(10.0, 25.0, 50.0, 100.0)
    Chips(
        presets, { if (byDollars) "$${it.toInt()}" else "${it.toInt()} ct" },
        if (byDollars) dollars else contracts,
        { if (byDollars) dollars = it else contracts = it }, Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(Space.m))

    fun qty(side: Side): Int {
        val ask = s.quote.ask(side) ?: return 0
        return if (byDollars) engine.contractsFor(minOf(Units.dollarsToCc(dollars), cash), ask) else contracts.toInt()
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        for (side in Side.entries) {
            val ask = s.quote.ask(side)
            val n = qty(side)
            val fee = if (ask != null) fees.buyFee(n, ask) else 0
            val cost = if (ask != null) Ledger.buyCost(n, ask, fee) else 0
            Column(Modifier.weight(1f)) {
                SideButton(
                    "Buy ${side.label} ${Fmt.pct(ask)}", side == Side.UP,
                    enabled = tradable && ask != null && n > 0 && cost <= cash,
                    onClick = { vm.buy(side, n) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    if (ask == null || n == 0) " " else "$n ct · ${Fmt.money(cost)} incl. ${Fmt.money(fee, exact = true)} fee",
                    style = MaterialTheme.typography.bodySmall, color = P.palette.muted,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
    Note("Buys fill at the ask, sells at the bid. Kalshi taker fee 0.07 x C x P x (1-P), no settlement fee.")
}

@Composable
private fun PositionRow(side: Side, lots: List<TradeEntity>, s: LiveState, onSell: () -> Unit) {
    val qty = lots.sumOf { it.contracts }
    val cost = lots.sumOf { it.costCc }
    val avg = lots.sumOf { it.entryPrice.toLong() * it.contracts } / qty.toDouble()
    val bid = s.quote.bid(side)
    val pnl = bid?.let { RuleEngine(s.fees).markToBid(OpenPosition(side, qty, cost), it) }
    val pal = P.palette
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tag(side.label, if (side == Side.UP) pal.up else pal.down)
            Spacer(Modifier.width(Space.s))
            if (lots.any { it.auto }) Tag("Auto", MaterialTheme.colorScheme.primary)
            Spacer(Modifier.weight(1f))
            TickingText(
                pnl?.let { Fmt.signedMoney(it) } ?: "--", pnl?.toDouble(), MaterialTheme.typography.titleLarge,
                base = if (pnl == null) pal.muted else pnlColor(pnl, pal.up, pal.down, MaterialTheme.colorScheme.onSurface),
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$qty ct · avg ${Fmt.pct(Math.round(avg).toInt())} · cost ${Fmt.money(cost)}\nMarked at bid ${Fmt.pct(bid)}, after exit fee",
                style = MaterialTheme.typography.bodySmall, color = pal.muted, modifier = Modifier.weight(1f),
            )
            QuietButton("Sell ${Fmt.pct(bid)}", onSell, color = MaterialTheme.colorScheme.onSurface)
        }
    }
    Hairline()
}

@Composable
private fun RulesBlock(primary: String?, secondary: String?) {
    var open by rememberSaveable { mutableStateOf(false) }
    val rot by animateFloatAsState(if (open) 180f else 0f, label = "chev")
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { open = !open }.padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Resolves Up if the BRTI 60-second average at close is at least the price to beat.",
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
            )
            Icon(painterResource(R.drawable.ic_expand), null, tint = P.palette.muted, modifier = Modifier.size(20.dp).rotate(rot))
        }
        if (open) {
            if (!primary.isNullOrBlank()) Text(primary, style = MaterialTheme.typography.bodySmall)
            if (!secondary.isNullOrBlank()) {
                Spacer(Modifier.height(Space.s))
                Text(secondary, style = MaterialTheme.typography.bodySmall, color = P.palette.muted)
            }
            Spacer(Modifier.height(Space.s))
            Note(
                "Paper 15 settles on Kalshi's official result. If none is published 45 s after close, it settles " +
                    "provisionally from the Coinbase 60-second average (a proxy for BRTI) and corrects itself when Kalshi publishes.",
            )
        }
        Hairline()
    }
}


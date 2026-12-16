# Paper 15

A native Android app (Kotlin, Jetpack Compose, Material 3, Room) that **paper trades** Kalshi's
Bitcoin 15-minute up/down markets (series `KXBTC15M`, "BTC price up or down in next 15 mins").
By default there is no real money and no Kalshi login: it reads only Kalshi's public, unauthenticated market data. Live trading on your own Kalshi account is optional and off until you turn it on (see [Live trading](#live-trading)).

| Market | Auto | Stats | Backtest |
|---|---|---|---|
| ![](docs/screens/market.png) | ![](docs/screens/auto.png) | ![](docs/screens/stats.png) | ![](docs/screens/backtest.png) |

(The screenshots are rendered from the real Compose screens in a JVM test with live data, on an extra-tall canvas. The Stats history is sample data.)

## Install (sideload)

1. Build it (below) or take `app/build/outputs/apk/debug/app-debug.apk`.
2. Copy the APK to the phone (USB, cloud drive, or `adb install app-debug.apk`).
3. Open it on the phone. When Android asks, allow your file manager or browser to
   **Install unknown apps** (Settings > Apps > Special app access > Install unknown apps), then tap Install.
4. Open Paper 15 and allow notifications when asked.

Requires Android 8.0 (API 26) or newer. Targets API 37.

## Keep the bot running with the screen off

The auto bot runs in a foreground service with a quiet, persistent notification and a partial wake lock.
Android can still pause apps to save battery, so:

1. Turn the bot on in **Auto**. Paper 15 explains why, then opens the system prompt
   *Allow app to always run in background?* Choose **Allow**.
   (You can also do this later from **Settings > Battery > Allow background running**.)
2. Some manufacturers add their own battery manager on top of Android's:
   - **Samsung:** Settings > Apps > Paper 15 > Battery > **Unrestricted**. Also remove it from *Sleeping apps*.
   - **Xiaomi / Redmi / POCO:** App info > Battery saver > **No restrictions**, and enable **Autostart**.
   - **OnePlus / OPPO / realme:** App info > Battery usage > **Allow background activity**.
   - **Pixel:** App info > App battery usage > **Unrestricted**.
3. Leave the notification visible. Dismissing the app from Recents does not stop the bot.
   After a reboot (or an app update) it restarts by itself if it was on.

You get a notification for every auto buy, auto sell, and settlement. You can turn them off in **Settings**.

## Live trading

Settings → Live trading sends the same trades to your Kalshi account instead of the paper account: buys and sells on the Market tab, and every Auto entry and exit. The rules, sizing and stop-after-a-loss work exactly as on paper.

- **Exchange.** *Demo* is Kalshi's practice exchange with play money (make an account at demo.kalshi.co). *Real money* is your real account. Keys only work on the exchange that made them; switching exchange turns live trading off.
- **API key.** On Kalshi: Account settings → API keys → Create. Paste the key ID and the whole private key file. Both RSA and Ed25519 keys work. The key is checked with a signed balance request before it is saved, then kept encrypted with an Android Keystore key; it is never sent anywhere, only used to sign requests to Kalshi.
- **Turning it on** needs a working key and a confirmation. The Market header then shows a *Live* tag and your Kalshi balance; Auto shows that it trades real money.
- **Orders** are immediate-or-cancel limit orders at the ask (buy) or bid (sell) the app is showing, so nothing ever rests on the book. Partial fills are recorded as what filled; sells are reduce-only, so they can only close what you hold. Fill prices and fees are read back from Kalshi's fills.
- **Limits.** *Max per order* (default $10, fee included) applies to manual and auto orders. *Daily loss limit* (default $25): once closed live trades lose that much since midnight, live buys are refused and Auto switches itself off.
- **Lost answers.** If an order's response is lost (timeout), the app looks the order up by its client id instead of sending it again. If it can't find it, it says so and asks you to check the Kalshi app.
- **Same Auto options.** Live Auto runs the exact rules on the Auto tab (odds, time, cushion, size, max entries, side, every exit, stop after a loss). The only difference is the per-order cap; the Auto tab warns when your size is above it.
- **Exits keep working.** Auto stop loss, gap, last-minute and take-profit exits keep managing live auto positions even if you switch back to paper.
- **Settlement** of live positions uses Kalshi's official result only (no Coinbase provisional settle). Stats has a Paper / Live switch once you have live trades. Resetting the paper account never deletes live records.

Not checked against the real exchange: this build was tested against a fake Kalshi server, not real orders. Start on Demo.

## How prices, fees and settlement are modeled

**Market and odds.** The current market comes from `GET /markets?series_ticker=KXBTC15M&status=open`
(close time, `floor_strike` = price to beat, rules text). Bid and ask come from the **order book**
(`GET /markets/{ticker}/orderbook`), polled every 1.5 s, not from the market payload, which can lag the
book (during testing the payload showed 58/59¢ while the book was at 68/69¢). The book lists resting bids
only, so:

- Up (Yes) bid = best yes bid; Up ask = $1 − best no bid
- Down (No) bid = best no bid; Down ask = $1 − best yes bid

Kalshi cents equal percent (87¢ shows as 87%). Prices are stored as tenths of a cent because KXBTC15M
uses a sub-penny grid below 10¢ and above 90¢. If the book has not refreshed for 6 seconds, trading pauses.

**BTC price.** Kalshi settles on CF Benchmarks' BRTI, which requires a licence key. Paper 15 shows
Coinbase BTC-USD spot instead, labeled as a proxy, with the dollar distance from the price to beat.

**Fills.** A paper buy fills at the current ask of the side bought; a sell fills at the current bid. Fills
assume the top of the book has enough size.

**Fees.** Read from `GET /series/KXBTC15M` (`fee_type: quadratic`, `fee_multiplier: 1` at the time of writing).
Taker fee = `multiplier × 0.07 × contracts × P × (1 − P)`, P in dollars. Rounding follows Kalshi's
[fee schedule](https://kalshi.com/docs/kalshi-fee-schedule.pdf) and
[fee rounding docs](https://docs.kalshi.com/getting_started/fee_rounding): the fee is computed to
$0.000001 and then rounded up so that cost + fee lands on the account's balance precision. That is
$0.0001 for accounts opened directly with Kalshi (the default) and $0.01 for broker (FCM) accounts. You can switch between them in Settings.
Examples: 100 contracts at 50¢ = $1.75; 7 at 33¢ = $0.1084 (direct) ; 1 at 50¢ = $0.0175 (direct) or $0.02 (broker).
There is no settlement fee. Winning contracts pay $1.

**Settlement.** After close, the app settles on Kalshi's official `result` field. If it is still missing
45 seconds after close, the app settles **provisionally** from the simple average of Coinbase prices
sampled over the final 60 seconds (Up if the average is at least the strike). It reconciles, and notifies you,
as soon as Kalshi publishes. Then it rolls to the next market automatically.

**Auto rules.** Each rule has its own toggle; a rule that is off is ignored.
Odds range (side's ask between min and max, inclusive), time left (≤ m:ss), cushion (BTC ≥ strike + X for
Up, ≤ strike − X for Down), size in dollars (fees included) or contracts, max entries per market, side
(Winning = whichever side the market prices higher, Up only, Down only), stop loss and take profit (on the
bot's own position, marked at the bid after the exit fee), and a **gap exit**: sell at the bid when BTC comes
back within $X of the price to beat on the position's side (Up: BTC − strike ≤ X; Down: strike − BTC ≤ X;
$0 = sell when it crosses). A **last-minute exit** sells at the bid when, with a set time left (1:00 by
default), BTC is $X or more past the price to beat against the position (Up: strike − BTC ≥ X; Down:
BTC − strike ≥ X; $0 = on the losing side at all). In backtests the last bar before the close is 1:00 out,
so "1 minute" means one final check. Exits are checked in the order stop loss, gap, last-minute, take profit. Manual positions
are never auto-closed. The Auto tab also shows a live checklist of each entry rule, computed by the same
`RuleEngine.checklist` the bot uses.

## Backtest and optimizer

Reachable from Auto and Stats. Pulls settled `KXBTC15M` markets (strike, close, result), their 1-minute
candlesticks (`GET /markets/candlesticks`, which include yes bid and yes ask; No = 1 − Yes), and Coinbase
1-minute BTC-USD candles for the cushion rule. Everything is cached in Room so re-runs are instant.

Replay uses the **same** `RuleEngine`, fill model, fee model and ledger math as the live bot
(`core/src/main/kotlin/app/paper15/core`), settling on Kalshi's real result. Ranges: 1, 7, 30 or 90 days, 1 year, or a custom
date range (history goes back to December 2025).

**A year of history.** Kalshi moves markets settled more than about two months ago into a separate
historical archive (`/historical/...`), which only serves candles one market per request. Each candle request
costs 50 of a 600-point rate budget, so the first download of a full year (about 35,000 markets) takes roughly
1.5–2 hours. It is paced to Kalshi's budget, runs in a foreground service (type `dataSync`) with a progress
notification and time estimate so it keeps going if you leave the app, fetches newest markets first, and saves
each market as it arrives: stopping and restarting picks up where it left off. After that, a year loads from
the on-device cache in seconds.
Results: trades, win rate, net profit, ROI, max drawdown, average win and loss, break-even win rate for the
average entry price (entry price + fee per contract), equity curve and trade list.

The optimizer menu is short. Pick a **search size** (Quick, Standard or Deep), which sets the odds, time and
cushion levels. Then switch on the **exit rules to try**: stop loss, gap exit, last-minute exit and take
profit, each tried at a few levels and also off. Finally choose whether to **check on unseen days**. The exact
from/to/step ranges are under a folded **Customize ranges** section. With stop loss and gap on, Quick is 540
combinations, Standard 3,150 and Deep 28,080; each extra exit rule triples the count (the limit is 50,000).
Runs are spread across CPU cores, off the main thread, with a progress bar. It ranks results by
net profit with trade count and drawdown, and flags rows under 30 trades as unreliable or likely overfit.
Tap a row to apply it to the Auto settings.

**Train / test split.** Optionally hold out the latest 20%, 30% or 50% of the markets in the range. Every
setting is tuned on the earlier part and then run once on the held-out part, which the search never saw.
Each row shows both results, and rows that made money on both (with 30+ training and 10+ test trades) are
tagged **Held up**. You can rank by the test result, but that re-uses the test days for choosing, so prefer
settings that do well on both.

**Speed.** History is downloaded once and kept in Room, so only new markets are fetched later.
Recent Kalshi candles come in batches, archived ones one market at a time, alongside the Coinbase prices, all
paced to each API's limits. The optimizer:

- stores bars as flat arrays of numbers (a year is about half a million bars),
- works out each bar's entry signal once per set of entry rules and shares it across every exit setting
  (stop loss, gap exit) that uses those rules,
- replays only markets with a signal, starting from the first signal, since nothing can happen before an entry,
- computes the Kalshi fee with exact integer arithmetic (checked against the decimal formula for every price),
- and keeps only summary numbers for each of the thousands of rows, not their trade lists.

A plain reference replay (every bar, full rule check) is kept in the code. A randomized test and the bench
command check that the fast replay matches it trade for trade. On a 4-core machine with the JIT warm, 7,000 settings
take about 1.4 s on 30 days (originally 191 s) and about 3 s on 75 days. `./gradlew :core:run --args="bench 30"`
measures it on real data and caches the history in `core/build/history-cache.json`.

**Limitations** (also shown in the app): one decision per minute at candle-close quotes, so moves
inside a minute are missed, including a gap through a stop level. That is why the average stopped loss below is larger than
$20. The cushion uses Coinbase, not BRTI.

### 7-day result: 85–90% / ≤ 4:00 / $40 cushion, $20 stop vs no stop

Run on Dec 14 2026 over 664 settled markets (Dec 7 19:45 UTC to Dec 14 19:30 UTC), $50 per entry
including fees, one entry per market, side = Winning, $1,000 start. Full log: [`docs/backtest-7d.txt`](docs/backtest-7d.txt).

| | $20 stop | No stop |
|---|---:|---:|
| Trades | 127 | 127 |
| Win rate | 81.9% | 87.4% |
| Net P&L | **−$173.34** | **−$86.30** |
| ROI | −17.3% | −8.6% |
| Max drawdown | $266.70 | $245.43 |
| Avg win / avg loss | +$6.36 / −$36.29 | +$6.37 / −$49.61 |
| Break-even win rate | 88.4% | 88.4% |
| Fees paid | $67.13 | $53.71 |

Both lost money over this week. Entries averaged 87.7¢, so the strategy needs to win about 88.4% of
the time after fees. It won 87.4% holding to settlement. The stop made it worse: 19 stop-outs cost $635.53,
and 7 of them would have settled as winners. Because of 1-minute granularity, stops filled well past $20
(average stopped loss about −$33). Treat this as one week of data, not a verdict.

## Build

Needs JDK 17+ and the Android SDK (platform `android-37.2`, build-tools 37).

```
./gradlew :app:assembleDebug          # APK -> app/build/outputs/apk/debug/app-debug.apk
./gradlew :core:test :app:testDebugUnitTest   # unit tests
./gradlew :core:run --args="live"     # parse the current market, book, BTC and last result
./gradlew :core:run --args="backtest 7"       # the comparison above
./gradlew :core:run --args="bench 30"         # time the history load and a 7,000-setting optimizer run
./gradlew :app:testDebugUnitTest -Pscreenshots --tests '*ScreenshotTest*'   # re-render docs/screens (live network)
```

Layout: `core/` is plain Kotlin/JVM (API clients, rule engine, fees, settlement, ledger, backtester,
optimizer) and is unit-tested on the JVM; `app/` is the Android app (Room, foreground service, Compose UI).

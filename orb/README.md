# ORB Strategy Lab

A desktop app for two intraday strategies, the 15-minute Opening Range Breakout and a TJR-style liquidity sweep: backtest them on 1-minute data, compare settings, and paper trade them on an Alpaca **paper** account (fake money). It never connects to a live-money account.

## Start it

You need Python 3.9 or newer ([python.org](https://www.python.org/downloads/)). Nothing else to install.

- **Windows:** double-click `Start ORB Lab (Windows).bat`
- **Mac:** double-click `Start ORB Lab (Mac).command` (first time: right-click, Open)
- **Any computer:** `python orb_app.py`

The app opens in your browser at `http://127.0.0.1:8765`. It only runs on your own computer. Keep the black window open while you use it; close it to quit.

## On Android

There's also a phone app with the same engine and screen (`orblab/`). Download `orb-strategy-lab.apk` from the [Releases page](https://github.com/qr1b/btc15min-watcher/releases) (the "ORB Strategy Lab" release) on a 64-bit Android phone and open it to install.

- Backtests, Compare and signals use the same `orb_bot.py`, so results match the desktop app exactly.
- Paper trading keeps running with the screen off, with a notification you can stop it from. Tap **Allow** on the Paper trade tab so Android doesn't pause it to save battery. If Android still closes the app, it starts the trader again and won't repeat orders it already placed.
- Your Alpaca keys are encrypted with a key kept in the phone's secure keystore. Nothing is backed up off the phone.
- The app has no web server: the screen talks to the engine through a private in-app connection that other apps can't reach.

## Strategies

Pick one at the top of the rules panel. Results, Compare and Paper trade all use the one picked.

- **Opening range:** wait for the first 15 minutes after the open. Enter when a 5-minute candle closes above the high (long) or below the low (short). The stop goes on the other side of the range; the target is a multiple of the risk.
- **TJR sweep:** our reading of TJR's published model (sweep, then break of structure, then fair value gap entry), adapted to US stocks:
  1. *Liquidity:* the previous day's high/low and today's premarket (4:00 to 9:30 ET) high/low.
  2. *Sweep:* after the open, a candle (5 minutes by default) trades through one of those levels.
  3. *Break of structure:* within 6 candles, a candle closes past the swing the sweep started from (the lowest low or highest high of the 5 candles before it), in the opposite direction.
  4. *Entry:* a limit order in the fair value gap that move left (a gap between candle 1 and candle 3), at its middle or its near edge. It is cancelled if it doesn't fill within 6 candles, if price reaches the target first, or at the last entry time.
  5. *Exits:* the stop goes just past the sweep's high or low; the target is a multiple of the risk.

  TJR trades forex and futures by feel, so no rule set matches him exactly. Every step above is a setting you can change. Downloaded data includes premarket bars; an uploaded CSV without them can only use the previous day's levels.

## Futures (backtests only)

Set **Trade size** to **Futures** to see results in ES, MES, NQ or MNQ contracts. Picking a contract fills in its point value ($50, $5, $20, $2), tick size (0.25) and typical commission and margin. You can change any of them under More rules.

- **SPY, converted:** run the rules on SPY (or QQQ) data and turn each move into futures points. A $1 SPY move is about 10 ES points, which is $500 on ES or $50 on MES; QQQ to NQ is about 41 points per $1. Intraday they move almost together, so this is a close estimate. The breakout candles and opening range won't match the futures chart exactly.
- **Futures prices:** upload 1-minute ES or NQ data, for example from Databento, FirstRate Data, NinjaTrader or TradingView, and choose its time zone (often Chicago). Entries, stops and exits then happen on the real futures prices. For TJR, "premarket" becomes the whole overnight session (6 pm to the open).

In both modes, prices are rounded to the tick, and slippage (in ticks) and commission per contract come out of every trade. The results show points, P&L after costs, contract value and return on margin. Alpaca can't paper trade futures, so Paper trade still needs Dollars or Shares.

## Use it

1. **Setup & data:** paste your Alpaca paper API keys (make them on the Paper Trading dashboard at alpaca.markets), then download 1-minute bars (for example SPY for the last year) or upload your own CSV.
2. **Backtest:** set the rules in the left panel and press Run. You get the totals, an equity curve, and every trade. Click a trade to see that day's chart: the range (or the liquidity levels, sweep and gap for TJR), entry, stop, target and exit.
3. **Compare settings:** test many combinations at once (for example target, range length or candle size, entry point, cutoff). Click a row to load those settings. Check winners on a date range you didn't tune on.
4. **Paper trading:** start in *Signals only* to watch what it would do, then switch to *Place paper orders*. It must be running during market hours (9:30 to 3:55 ET) to trade. Bracket orders carry the stop and target (TJR uses limit entries that it cancels if they go stale); it closes everything at the flat-by time (or 5 minutes before an early close).

## Files

- `orb_app.py`: the app (a small local web server).
- `app.html`: the app's screen.
- `orb_bot.py`: the strategy engine. It also works from the command line, e.g. `python orb_bot.py backtest --strategy tjr --data data/your.csv` (see `--help`).
- `data/`: your downloaded data and the paper-trading log (not uploaded to GitHub).
- `orb_keys.json`: your saved keys, if you chose "Remember" (not uploaded to GitHub).

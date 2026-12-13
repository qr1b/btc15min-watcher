# ORB Strategy Lab

A desktop app for the 15-minute Opening Range Breakout strategy: backtest it on 1-minute data, compare settings, and paper trade it on an Alpaca **paper** account (fake money). It never connects to a live-money account.

## Start it

You need Python 3.9 or newer ([python.org](https://www.python.org/downloads/)). Nothing else to install.

- **Windows:** double-click `Start ORB Lab (Windows).bat`
- **Mac:** double-click `Start ORB Lab (Mac).command` (first time: right-click, Open)
- **Any computer:** `python orb_app.py`

The app opens in your browser at `http://127.0.0.1:8765`. It only runs on your own computer. Keep the black window open while you use it; close it to quit.

## Use it

1. **Setup & data:** paste your Alpaca paper API keys (make them on the Paper Trading dashboard at alpaca.markets), then download 1-minute bars (for example SPY for the last year) or upload your own CSV.
2. **Backtest:** set the rules in the left panel and press Run. You get the totals, an equity curve, and every trade. Click a trade to see that day's chart with the range, entry, stop, target and exit.
3. **Compare settings:** test many combinations at once (target R, stop type, confirm candle, range length, cutoff). Click a row to load those settings. Check winners on a date range you didn't tune on.
4. **Paper trading:** start in *Signals only* to watch what it would do, then switch to *Place paper orders*. It must be running during market hours (9:30 to 3:55 ET) to trade. Bracket orders carry the stop and target; it closes everything at the flat-by time (or 5 minutes before an early close).

## Files

- `orb_app.py`: the app (a small local web server).
- `app.html`: the app's screen.
- `orb_bot.py`: the strategy engine. Also works on its own from the command line (`python orb_bot.py --help`).
- `data/`: your downloaded data and the paper-trading log (not uploaded to GitHub).
- `orb_keys.json`: your saved keys, if you chose "Remember" (not uploaded to GitHub).

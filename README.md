# btc15min-watcher

Watches the Bitcoin 15-minute market on Polymarket and gives alerts when the odds hit a set percent.
It includes TradingView-style charts, an AI chart analyst, and paper trading.

## Use it

- **Website:** https://qr1b.github.io/btc15min-watcher/
- **Android app:** open the [Releases page](https://github.com/qr1b/btc15min-watcher/releases/latest), download `btc15min-watcher.apk` on your phone, open it, allow installing from this source if asked, then tap Install. Install new versions the same way; they update over the old one.

## How it's built

- `www/index.html` is the whole app (one self-contained page).
- `android/` is a [Capacitor](https://capacitorjs.com) wrapper that turns the page into an Android app.
- On every push to `main`, GitHub Actions:
  - builds a signed APK and publishes it to Releases (`.github/workflows/android.yml`)
  - publishes `www/` to GitHub Pages (`.github/workflows/pages.yml`)

The APK is signed with a key stored as repository secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`), never in the files.

## NQ ORB Backtester (separate app)

`orb/` is a separate Android app that backtests the 8 AM opening range breakout on Nasdaq-100 futures: the range is 8:00–8:15 New York time by default (7:00, 8:30, 9:00 or the 9:30 stock open can be chosen instead).

- **Install:** on the [Releases page](https://github.com/qr1b/btc15min-watcher/releases), open the newest **NQ ORB Backtester** release and download `nq-orb-backtester.apk`.
- **Data:** `orb/tools/fetch_data.py` downloads 5-minute bars from 7:00 to 16:00 New York time into `orb/data/`, and the app ships with them:
  - `nq_5m.csv`: CME NQ futures (Yahoo Finance `NQ=F`). Yahoo keeps only 60 days of 5-minute bars, so the workflow runs every Saturday and adds the new days, and the history grows. The app's **Data** tab can also download the latest bars on the phone.
  - Nasdaq-100 index CFD from Dukascopy (`USATECHIDXUSD`) for the past year. It tracks NQ point for point, so it covers the year that free futures data doesn't. Dukascopy refuses GitHub's servers, so the app downloads this year on the phone (Data tab, **Download 1 year of Nasdaq-100 bars**); the workflow still tries, and bundles it as `ndx_5m.csv` if it gets through.
- **Settings:** range start time, range length, stop-order or close entry, stop (other side, middle of range, fixed points), target in R, breakeven, last entry time, flat-by time, range-size filters, weekdays, NQ/MNQ, commission and slippage.
- **Results:** P&L, win rate, profit factor, Sharpe, drawdown, equity curve, monthly heatmap, breakdowns, a chart of every trade day, and a sweep of range length × target.
- **Build:** `.github/workflows/orb.yml` downloads the data, commits it to `orb/data`, then builds the signed APK with the same signing secrets as the other apps.

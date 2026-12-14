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

## NQ Gap Fill Backtester (separate app)

`orb/` is a separate Android app that backtests an opening gap fill strategy on Nasdaq-100 futures.

- **Strategy:** when NQ opens at 9:30 New York time between 0.15% and 1% away from the previous day's 16:00 close, trade against the gap (sell gap-ups, buy gap-downs). Target: the previous close (100% of the gap). Stop: as far past the open as the gap itself (1×). Anything still open is closed at 12:00.
- **Install:** on the [Releases page](https://github.com/qr1b/btc15min-watcher/releases), open the newest **NQ Gap Fill Backtester** release and download `nq-gap-fill-backtester.apk`. It installs over the earlier ORB test builds.
- **Data:** `orb/tools/fetch_data.py` downloads 5-minute bars from 7:00 to 16:00 New York time into `orb/data/`, and the app ships with them:
  - `nq_5m.csv`: CME NQ futures (Yahoo Finance `NQ=F`). Yahoo keeps only 60 days of 5-minute bars, so the workflow runs every Saturday and adds the new days, and the history grows. The app's **Data** tab can also download the latest bars on the phone.
  - Nasdaq-100 index CFD from Dukascopy (`USATECHIDXUSD`) for the past year. It tracks NQ point for point, so it covers the year that free futures data doesn't. Dukascopy often refuses GitHub's servers, so the app can download this year on the phone (Data tab, **Download 1 year of Nasdaq-100 bars**); the workflow fetches what it can within 15 minutes and bundles it as `ndx_5m.csv`.
- **Settings:** smallest and largest gap, entry at the open or after the first bar confirms, direction, target (% of the gap), stop (× the gap), exit time, weekdays, NQ/MNQ, commission and slippage.
- **Results:** P&L, win rate, profit factor, Sharpe, drawdown, equity curve, monthly heatmap, breakdowns (including by gap size), a chart of every trade day, and a sweep of target × stop.
- **Build:** `.github/workflows/orb.yml` downloads the data, commits it to `orb/data`, then builds the signed APK with the same signing secrets as the other apps.

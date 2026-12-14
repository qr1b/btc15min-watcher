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

## ORB Strategy Lab

`orb/` is a separate app for backtesting and paper trading the ORB and TJR-style stock strategies on an Alpaca paper account: a desktop version (see `orb/README.md`) and an Android app (`orblab/`, built by `.github/workflows/orblab.yml` and published to Releases as `orb-strategy-lab.apk`).

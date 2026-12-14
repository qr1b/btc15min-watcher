#!/usr/bin/env python3
"""Downloads Nasdaq-100 futures intraday bars for the NQ Gap Fill Backtester app.

Writes two files under orb/data (bundled into the APK):
  nq_5m.csv   CME E-mini Nasdaq-100 futures (Yahoo Finance NQ=F, continuous front month).
              Yahoo only serves the last 60 days of 5-minute bars, so every run merges
              the new days into the file and the history grows week by week.
  ndx_5m.csv  Nasdaq-100 index CFD from Dukascopy (USATECHIDXUSD), the past year (kept as it grows).
              It tracks the futures tick for tick (offset by the futures basis), so it
              gives years of history that free futures data does not.

Bars from 07:00 to 16:00 New York time are kept (the strategy uses 9:30 to 16:00; the earlier bars are kept for other uses), NYSE trading days.
Row format: date(YYYYMMDD, New York),time(HHMM, bar start),open,high,low,close,volume
Standard library only. A source that fails leaves its file as it was.
"""
import datetime as dt
import json
import lzma
import os
import struct
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from zoneinfo import ZoneInfo

ET = ZoneInfo("America/New_York")
UTC = dt.timezone.utc
DATA = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "data")
UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
OPEN, CLOSE = 7 * 60, 16 * 60  # window kept, New York time
DUKA_SYMBOL = "USATECHIDXUSD"
DUKA_START = dt.date.today() - dt.timedelta(days=366)  # one year of history
DUKA_BUDGET = float(os.environ.get("DUKA_MINUTES", "15")) * 60  # per run; later runs fetch the rest
HEADER = "date,time,open,high,low,close,volume"


def get(url, tries=4, timeout=30):
    err = None
    for i in range(tries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return b""
            err = e
        except Exception as e:  # network hiccup: retry
            err = e
        time.sleep(2 * (i + 1))
    raise err


# ---------- NYSE calendar ----------
def easter(y):
    a, b, c = y % 19, y // 100, y % 100
    d, e = b // 4, b % 4
    f = (b + 8) // 25
    g = (b - f + 1) // 3
    h = (19 * a + b - d - g + 15) % 30
    i, k = c // 4, c % 4
    l = (32 + 2 * e + 2 * i - h - k) % 7
    m = (a + 11 * h + 22 * l) // 451
    month = (h + l - 7 * m + 114) // 31
    return dt.date(y, month, (h + l - 7 * m + 114) % 31 + 1)


def nth_weekday(y, month, weekday, n):
    d = dt.date(y, month, 1)
    d += dt.timedelta((weekday - d.weekday()) % 7)
    return d + dt.timedelta(weeks=n - 1)


def last_weekday(y, month, weekday):
    d = dt.date(y + (month == 12), month % 12 + 1, 1) - dt.timedelta(1)
    return d - dt.timedelta((d.weekday() - weekday) % 7)


def observed(d):
    if d.weekday() == 5:
        return d - dt.timedelta(1)
    if d.weekday() == 6:
        return d + dt.timedelta(1)
    return d


def nyse_holidays(y):
    h = {
        nth_weekday(y, 1, 0, 3),            # Martin Luther King Jr. Day
        nth_weekday(y, 2, 0, 3),            # Presidents Day
        easter(y) - dt.timedelta(2),        # Good Friday
        last_weekday(y, 5, 0),              # Memorial Day
        observed(dt.date(y, 7, 4)),         # Independence Day
        nth_weekday(y, 9, 0, 1),            # Labor Day
        nth_weekday(y, 11, 3, 4),           # Thanksgiving
        observed(dt.date(y, 12, 25)),       # Christmas
    }
    ny = dt.date(y, 1, 1)
    if ny.weekday() != 5:                   # NYSE skips New Year when it falls on Saturday
        h.add(observed(ny))
    if y >= 2022:
        h.add(observed(dt.date(y, 6, 19)))  # Juneteenth
    return h


SPECIAL_CLOSED = {dt.date(2018, 12, 5), dt.date(2025, 1, 9)}  # national days of mourning


def trading_day(d):
    return d.weekday() < 5 and d not in nyse_holidays(d.year) and d not in SPECIAL_CLOSED


# ---------- file helpers ----------
def fmt(x):
    s = f"{x:.2f}".rstrip("0").rstrip(".")
    return s if s != "-0" else "0"


def load(path):
    rows = {}
    if os.path.exists(path):
        with open(path) as f:
            for line in f:
                p = line.strip().split(",")
                if len(p) == 7 and p[0].isdigit():
                    rows[(p[0], p[1])] = p[2:]
    return rows


def save(path, rows):
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        f.write(HEADER + "\n")
        for k in sorted(rows):
            f.write(",".join(k) + "," + ",".join(rows[k]) + "\n")
    os.replace(tmp, path)


def add_bar(buckets, t_utc, o, h, l, c, v):
    """Adds a 1- or 5-minute bar to its 5-minute bucket (New York time) if it falls in the kept window."""
    d = t_utc.astimezone(ET)
    if not trading_day(d.date()):
        return
    m = d.hour * 60 + d.minute
    if not OPEN <= m < CLOSE:
        return
    m -= m % 5
    key = (d.strftime("%Y%m%d"), f"{m // 60:02d}{m % 60:02d}")
    b = buckets.get(key)
    if b is None:
        buckets[key] = [o, h, l, c, v, d]
    else:
        if d < b[5]:
            b[0], b[5] = o, d
        b[1], b[2], b[4] = max(b[1], h), min(b[2], l), b[4] + v
        b[3] = c if d >= b[5] else b[3]
    return key


def finish(buckets):
    return {k: [fmt(b[0]), fmt(b[1]), fmt(b[2]), fmt(b[3]), str(int(round(b[4])))] for k, b in buckets.items()}


def session_complete(date_str):
    """A day is safe to keep once its session is over (16:15 New York time)."""
    now = dt.datetime.now(ET)
    return date_str < now.strftime("%Y%m%d") or now.hour * 60 + now.minute >= 16 * 60 + 15


# ---------- Yahoo Finance NQ=F ----------
def fetch_yahoo(symbol="NQ=F"):
    """Uses the yfinance library when installed (it handles Yahoo's cookie check), else the raw chart API."""
    try:
        import yfinance as yf
    except ImportError:
        yf = None
    if yf is not None:
        try:
            df = yf.Ticker(symbol).history(period="60d", interval="5m", prepost=True, auto_adjust=False)
            if len(df):
                buckets = {}
                for ts, r in df.iterrows():
                    o, h, l, c = (float(r[k]) for k in ("Open", "High", "Low", "Close"))
                    if any(x != x for x in (o, h, l, c)):
                        continue
                    v = float(r.get("Volume", 0) or 0)
                    add_bar(buckets, ts.to_pydatetime().astimezone(UTC), o, h, l, c, 0 if v != v else v)
                print(f"Yahoo via yfinance: {len(df)} rows")
                return {k: v for k, v in finish(buckets).items() if session_complete(k[0])}
            print("yfinance returned no rows; trying the chart API")
        except Exception as e:
            print(f"yfinance failed ({e}); trying the chart API")
    last = None
    for host in ("query1", "query2"):
        try:
            raw = get(f"https://{host}.finance.yahoo.com/v8/finance/chart/{symbol}?interval=5m&range=60d&includePrePost=true")
            res = json.loads(raw)["chart"]["result"][0]
            break
        except Exception as e:
            last = e
    else:
        raise last
    q = res["indicators"]["quote"][0]
    buckets = {}
    for i, t in enumerate(res.get("timestamp") or []):
        o, h, l, c, v = (q[k][i] for k in ("open", "high", "low", "close", "volume"))
        if None in (o, h, l, c):
            continue
        add_bar(buckets, dt.datetime.fromtimestamp(t, UTC), o, h, l, c, v or 0)
    rows = {k: v for k, v in finish(buckets).items() if session_complete(k[0])}
    return rows


# ---------- Dukascopy Nasdaq-100 CFD ----------
_divisor = None


def duka_day(day):
    global _divisor
    url = (f"https://datafeed.dukascopy.com/datafeed/{DUKA_SYMBOL}/{day.year}/"
           f"{day.month - 1:02d}/{day.day:02d}/BID_candles_min_1.bi5")
    try:
        raw = get(url, tries=3, timeout=20)
    except Exception as e:
        return day, None, str(e)
    if not raw:
        return day, {}, 0
    data = lzma.decompress(raw, format=lzma.FORMAT_AUTO)
    start = dt.datetime(day.year, day.month, day.day, tzinfo=UTC)
    recs = [struct.unpack(">5if", data[i:i + 24]) for i in range(0, len(data) - 23, 24)]
    if not recs:
        return day, {}, 0
    if _divisor is None:  # prices come as integers; pick the scale that gives Nasdaq-100 levels
        raw_px = recs[0][1]
        _divisor = next(d for d in (1, 10, 100, 1000, 10000, 100000) if raw_px / d < 60000)
    bad = 0
    buckets = {}
    for secs, o, c, lo, hi, vol in recs:
        o, c, lo, hi = (x / _divisor for x in (o, c, lo, hi))
        if not (lo <= min(o, c) and hi >= max(o, c)):
            bad += 1
        add_bar(buckets, start + dt.timedelta(seconds=secs), o, hi, lo, c, vol)
    return day, finish(buckets), bad


def fetch_dukascopy(existing):
    have = {k[0] for k in existing}
    today = dt.datetime.now(UTC).date()
    days = []
    d = DUKA_START
    while d < today:  # today's daily file does not exist yet
        if trading_day(d) and d.strftime("%Y%m%d") not in have:
            days.append(d)
        d += dt.timedelta(1)
    days.reverse()  # newest first, so the recent years arrive in the first runs
    print(f"Dukascopy: {len(days)} trading days to download (up to {DUKA_BUDGET / 60:.0f} minutes this run)", flush=True)
    rows, bad, empty, failed = {}, 0, 0, []
    if not days:
        return rows
    # Find the scale on one day first, then go parallel (gently: the server resets busy clients)
    first = duka_day(days[0])
    if first[1] is None:
        raise RuntimeError(f"first day failed: {first[2]}")
    results = [first]
    t0 = time.time()
    with ThreadPoolExecutor(3) as ex:
        todo = iter(days[1:])
        running = set()
        from concurrent.futures import wait, FIRST_COMPLETED
        while True:
            while len(running) < 3 and time.time() - t0 < DUKA_BUDGET:
                d = next(todo, None)
                if d is None:
                    break
                running.add(ex.submit(duka_day, d))
            if not running:
                break
            done, running = wait(running, return_when=FIRST_COMPLETED)
            for f in done:
                results.append(f.result())
                if len(results) % 100 == 0:
                    print(f"  {len(results)}/{len(days)} days, {time.time() - t0:.0f}s", flush=True)
    if len(results) < len(days):
        print(f"Dukascopy: time budget used; {len(days) - len(results)} older days left for the next runs")
    for day, r, b in results:
        if r is None:  # download failed: left out, so the next run tries it again
            failed.append(day)
            continue
        bad += b
        if not r:
            empty += 1
        rows.update(r)
    print(f"Dukascopy: scale 1/{_divisor}, {len(rows)} bars, {empty} days without data, {bad} odd candles, {len(failed)} days failed (retried next run)")
    return rows


def main():
    os.makedirs(DATA, exist_ok=True)
    meta_path = os.path.join(DATA, "meta.json")
    meta = json.load(open(meta_path)) if os.path.exists(meta_path) else {}
    ok = False

    path = os.path.join(DATA, "nq_5m.csv")
    rows = load(path)
    try:
        new = fetch_yahoo()
        added = len(set(new) - set(rows))
        rows.update(new)
        save(path, rows)
        print(f"Yahoo NQ=F: {len(new)} bars fetched, {added} new, {len(rows)} stored")
        ok = True
    except Exception as e:
        print(f"::warning::Yahoo NQ=F download failed: {e}")
    if rows:
        days = sorted({k[0] for k in rows})
        meta["nq"] = {"from": days[0], "to": days[-1], "days": len(days), "bars": len(rows)}

    path = os.path.join(DATA, "ndx_5m.csv")
    rows = load(path)
    try:
        new = fetch_dukascopy(rows)
        rows.update(new)
        save(path, rows)
        ok = True
    except Exception as e:
        print(f"::warning::Dukascopy download failed: {e}")
    if rows:
        days = sorted({k[0] for k in rows})
        meta["ndx"] = {"from": days[0], "to": days[-1], "days": len(days), "bars": len(rows)}

    meta["updated"] = dt.datetime.now(UTC).strftime("%Y-%m-%dT%H:%MZ")
    with open(meta_path, "w") as f:
        json.dump(meta, f, indent=1)
    print(json.dumps(meta, indent=1))
    if not ok and not meta.get("nq") and not meta.get("ndx"):
        sys.exit("No data could be downloaded and none is stored")


if __name__ == "__main__":
    main()

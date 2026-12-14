#!/usr/bin/env python3
"""
orb_bot.py - strategy engine for the ORB Strategy Lab: the 15-minute Opening Range
Breakout (ORB) and a TJR-style liquidity sweep / break of structure / fair value gap model.

The easiest way to use it is the app:  python orb_app.py  (opens in your browser).
This file also works on its own from the command line, in three modes:

  download  Fetch 1-minute bars from Alpaca's free market-data API into a CSV.
  backtest  Run the ORB rules over a CSV of 1-minute bars and report results.
  paper     Trade the rules live on an Alpaca PAPER account (fake money).
            The live-money endpoint is deliberately not supported.

Strategy "orb" (default; all adjustable):
  * Opening range = high/low of the first 15 minutes after 9:30 AM ET.
  * Signal = a 5-minute candle (aligned to 9:45) CLOSES above the range high
    (long) or below the range low (short). Wicks through the range don't count.
  * Entry = next bar's open (backtest) / market order (paper).
  * Stop = other side of the range (or the range midpoint with --stop-mode mid).
  * Target = entry +/- reward_risk x risk (default 2R).
  * No new entries after 11:30 AM ET, max 1 trade per day, flat by 3:55 PM ET
    (or 5 minutes before an early close).

Strategy "tjr" (--strategy tjr), an interpretation of TJR's published model:
  * Liquidity = previous day's high/low and the premarket (4:00-9:30) high/low.
  * Sweep: a 5-minute candle trades through one of them.
  * Break of structure: within 6 candles, a candle closes past the swing the
    sweep came from (lowest low / highest high of the 5 candles before it).
  * Entry: limit order in the fair value gap that move left (its middle by
    default), waiting 6 candles. Stop beyond the sweep's extreme; target 2R.

Setup:
  1. Make a free account at https://alpaca.markets and open the Paper Trading
     dashboard. Generate API keys there (paper keys).
  2. export ALPACA_API_KEY=...   export ALPACA_SECRET_KEY=...
     (or type them into the app)
  3. Python 3.9+ only; no packages to install (standard library only).

Examples:
  python orb_bot.py download --symbol SPY --start 2025-01-01 --end 2025-12-31 --out spy_1min.csv
  python orb_bot.py backtest --data spy_1min.csv
  python orb_bot.py backtest --data spy_1min.csv --stop-mode mid --rr 1.5 --long-only
  python orb_bot.py paper --symbol SPY --dry-run     # signals only, no orders
  python orb_bot.py paper --symbol SPY               # places paper orders

CSV format for backtest: header timestamp,open,high,low,close[,volume].
Timestamps are ISO 8601 bar START times. Timezone-aware values are converted
to New York time; naive values are assumed to already be New York time.
"""

import argparse
import csv
import json
import math
import os
import sys
import threading
import urllib.error
import urllib.parse
import urllib.request
from collections import OrderedDict
from dataclasses import dataclass, asdict
from datetime import date, datetime, timedelta, timezone, tzinfo
from datetime import time as dtime


# --------------------------------------------------------------------------
# New York time. zoneinfo needs the "tzdata" package on Windows, so fall back
# to the US Eastern rules (DST 2nd Sunday of March to 1st Sunday of November).
# --------------------------------------------------------------------------

class _USZone(tzinfo):
    """A US time zone with today's DST rules; std = hours behind UTC in winter (-5 New York)."""

    def __init__(self, std, names):
        self.std, self.names = std, names

    def _dst_bounds_utc(self, year):
        mar1 = datetime(year, 3, 1)
        second_sun = mar1 + timedelta(days=(6 - mar1.weekday()) % 7 + 7)
        nov1 = datetime(year, 11, 1)
        first_sun = nov1 + timedelta(days=(6 - nov1.weekday()) % 7)
        return second_sun + timedelta(hours=2 - self.std), first_sun + timedelta(hours=1 - self.std)

    def _is_dst_local(self, dt):
        naive = dt.replace(tzinfo=None)
        start, end = self._dst_bounds_utc(naive.year)
        return start + timedelta(hours=self.std) <= naive < end + timedelta(hours=self.std)

    def utcoffset(self, dt):
        if dt is None:
            return timedelta(hours=self.std)
        return timedelta(hours=self.std + (1 if self._is_dst_local(dt) else 0))

    def dst(self, dt):
        if dt is None:
            return timedelta(0)
        return timedelta(hours=1) if self._is_dst_local(dt) else timedelta(0)

    def tzname(self, dt):
        return self.names[1] if self.dst(dt) else self.names[0]

    def fromutc(self, dt):
        naive = dt.replace(tzinfo=None)
        start, end = self._dst_bounds_utc(naive.year)
        off = timedelta(hours=self.std + (1 if start <= naive < end else 0))
        return (naive + off).replace(tzinfo=self)


try:
    from zoneinfo import ZoneInfo
    ET = ZoneInfo("America/New_York")
    CT = ZoneInfo("America/Chicago")
except Exception:  # no tz database (typical on Windows without tzdata)
    ET = _USZone(-5, ("EST", "EDT"))
    CT = _USZone(-6, ("CST", "CDT"))

# Time zones a data file's plain (offset-less) times can be in. Results are always New York time.
CSV_ZONES = {"ny": ET, "chicago": CT, "utc": timezone.utc}

ONE_MIN = timedelta(minutes=1)

PAPER_TRADING_URL = "https://paper-api.alpaca.markets"
DATA_URL = "https://data.alpaca.markets"


# --------------------------------------------------------------------------
# Config and data types
# --------------------------------------------------------------------------

# --------------------------------------------------------------------------
# Config and data types
# --------------------------------------------------------------------------

STRATEGIES = {
    "orb": "Opening range breakout",
    "tjr": "TJR-style sweep, break of structure, fair value gap",
}


# Futures contracts the app knows. point = $ per 1.00 point, tick = smallest price step,
# commission = typical all-in $ per contract round trip, margin = rough overnight margin per
# contract (it changes often and day-trade margin at many brokers is far lower),
# etf/ratio = the ETF that tracks it and about how many futures points one $1 of it is.
FUTURES = {
    "ES":  {"name": "E-mini S&P 500",       "point": 50.0, "tick": 0.25, "commission": 4.5, "margin": 25000.0, "etf": "SPY", "ratio": 10.0},
    "MES": {"name": "Micro E-mini S&P 500", "point": 5.0,  "tick": 0.25, "commission": 1.5, "margin": 2500.0,  "etf": "SPY", "ratio": 10.0},
    "NQ":  {"name": "E-mini Nasdaq-100",    "point": 20.0, "tick": 0.25, "commission": 4.5, "margin": 35000.0, "etf": "QQQ", "ratio": 41.0},
    "MNQ": {"name": "Micro E-mini Nasdaq-100", "point": 2.0, "tick": 0.25, "commission": 1.5, "margin": 3500.0, "etf": "QQQ", "ratio": 41.0},
}


@dataclass
class Config:
    strategy: str = "orb"           # "orb" or "tjr"
    symbol: str = "SPY"
    session_open: str = "09:30"
    entry_cutoff: str = "11:30"
    flatten_time: str = "15:55"
    reward_risk: float = 2.0
    max_trades_per_day: int = 1
    long_only: bool = False
    qty: int = 1                    # shares per trade (size_mode "shares")
    size_mode: str = "shares"       # "shares" = fixed qty, "dollars" = trade_dollars worth of shares,
                                    # "futures" = fut_contracts futures contracts (backtest only)
    trade_dollars: float = 10000.0  # $ put into each trade when size_mode is "dollars"
    slippage: float = 0.0           # backtest only: $ per share lost on entry AND on exit
    # --- futures mode (size_mode "futures", backtest only) ---
    fut_contract: str = "MES"       # label: ES, MES, NQ, MNQ (see FUTURES for their specs)
    fut_contracts: int = 1          # contracts per trade
    fut_data: str = "etf"           # "etf" = SPY/QQQ bars converted to futures points,
                                    # "futures" = the data file holds the futures prices themselves
    fut_ratio: float = 10.0         # futures points per $1 of the ETF ("etf" data only)
    fut_point_value: float = 5.0    # $ per 1.00 point per contract
    fut_tick: float = 0.25          # minimum price step, in points
    fut_commission: float = 1.5     # $ per contract for the round trip (in and out), fees included
    fut_slip_ticks: float = 0.0     # ticks lost on entry AND on exit
    fut_margin: float = 2500.0      # $ per contract the broker holds (only shown, never used in P&L)
    # --- opening range breakout ---
    range_minutes: int = 15
    confirm_minutes: int = 5
    stop_mode: str = "range"        # "range" = opposite side, "mid" = midpoint
    max_range_pct: float = 0.0      # skip day if range is wider than this % of price (0 = off)
    min_range_pct: float = 0.0      # skip day if range is narrower than this % (0 = off)
    # --- TJR-style sweep + break of structure + fair value gap ---
    tjr_tf: int = 5                 # candle size (minutes) for sweeps, structure and gaps
    tjr_use_pd: bool = True         # previous day's high/low are liquidity
    tjr_use_pm: bool = True         # premarket (4:00-9:30) high/low are liquidity
    tjr_swing: int = 5              # candles before the sweep that set the structure level
    tjr_bos_within: int = 6         # candles after the sweep allowed for the break of structure
    tjr_entry: str = "mid"          # "edge" of the gap or its "mid"dle (50%)
    tjr_expiry: int = 6             # candles the limit order waits to fill
    tjr_stop_buffer: float = 0.0    # $ beyond the sweep's extreme for the stop

    @classmethod
    def from_dict(cls, d):
        """Build a Config from a dict of (possibly string) values, ignoring unknown keys."""
        base = cls()
        kw = {}
        for k, default in asdict(base).items():
            if k not in d or d[k] is None or d[k] == "":
                continue
            v = d[k]
            if isinstance(default, bool):
                v = v if isinstance(v, bool) else str(v).lower() in ("1", "true", "yes", "on")
            elif isinstance(default, int):
                v = int(float(v))
            elif isinstance(default, float):
                v = float(v)
            else:
                v = str(v).strip()
            kw[k] = v
        cfg = cls(**kw)
        cfg.symbol = cfg.symbol.upper()
        cfg.validate()
        return cfg

    def validate(self):
        if self.strategy not in STRATEGIES:
            raise ValueError("strategy must be one of: " + ", ".join(STRATEGIES))
        for name in ("session_open", "entry_cutoff", "flatten_time"):
            try:
                hm(getattr(self, name))
            except Exception:
                raise ValueError(f"{name} must look like HH:MM")
        if self.stop_mode not in ("range", "mid"):
            raise ValueError("stop_mode must be 'range' or 'mid'")
        if self.tjr_entry not in ("edge", "mid"):
            raise ValueError("tjr_entry must be 'edge' or 'mid'")
        if min(self.range_minutes, self.confirm_minutes, self.tjr_tf, self.tjr_swing,
               self.tjr_bos_within, self.tjr_expiry) < 1:
            raise ValueError("minutes and candle counts must be at least 1")
        if self.reward_risk <= 0:
            raise ValueError("reward:risk must be above 0")
        if self.qty < 1 or self.max_trades_per_day < 1:
            raise ValueError("qty and max trades must be at least 1")
        if self.size_mode not in ("shares", "dollars", "futures"):
            raise ValueError("size_mode must be 'shares', 'dollars' or 'futures'")
        if self.size_mode == "futures":
            if self.fut_data not in ("etf", "futures"):
                raise ValueError("fut_data must be 'etf' or 'futures'")
            if self.fut_contracts < 1:
                raise ValueError("trade at least 1 contract")
            if not (self.fut_point_value > 0 and self.fut_tick > 0):
                raise ValueError("point value and tick size must be above 0")
            if self.fut_data == "etf" and not self.fut_ratio > 0:
                raise ValueError("the points per $1 of the ETF must be above 0")
            if self.fut_commission < 0 or self.fut_slip_ticks < 0 or self.fut_margin < 0:
                raise ValueError("commission, slippage and margin can't be negative")
        if self.size_mode == "dollars" and not self.trade_dollars > 0:
            raise ValueError("the dollar amount per trade must be above 0")
        if self.strategy == "tjr" and not (self.tjr_use_pd or self.tjr_use_pm):
            raise ValueError("pick at least one liquidity source (previous day or premarket)")

    @property
    def is_fut(self):
        return self.size_mode == "futures"

    @property
    def fut_mult(self):
        """Futures points per 1.00 of the data's price (1 when the data already is futures)."""
        return self.fut_ratio if self.fut_data == "etf" else 1.0

    def snap(self, px):
        """Round a price to the futures tick grid (a no-op outside futures mode). With ETF data
        the grid is the tick translated back into ETF dollars, e.g. 0.25 / 10 = $0.025 of SPY."""
        if not self.is_fut or px is None:
            return px
        grid = self.fut_tick / self.fut_mult
        return round(round(px / grid) * grid, 6)

    def shares_at(self, price):
        """Whole shares (or contracts in futures mode) for one trade entered at `price`."""
        if self.is_fut:
            return self.fut_contracts
        if self.size_mode == "dollars":
            return int(self.trade_dollars // price) if price > 0 else 0
        return self.qty

    def size_text(self):
        if self.is_fut:
            n = self.fut_contracts
            return f"{n} {self.fut_contract} contract{'s' if n != 1 else ''} per trade"
        return (f"${self.trade_dollars:,.0f} per trade" if self.size_mode == "dollars"
                else f"{self.qty} share{'s' if self.qty != 1 else ''} per trade")

    def describe(self):
        tail = (f"{self.reward_risk}R target, last entry {self.entry_cutoff}, "
                f"max {self.max_trades_per_day}/day{', long only' if self.long_only else ''}")
        if self.strategy == "tjr":
            liq = "+".join(n for n, on in (("prev day", self.tjr_use_pd), ("premarket", self.tjr_use_pm)) if on)
            return (f"TJR-style: sweep of {liq} high/low, break of structure within {self.tjr_bos_within} "
                    f"x {self.tjr_tf}m candles, limit at gap {self.tjr_entry}, " + tail)
        return (f"ORB: {self.range_minutes}m range, {self.confirm_minutes}m close confirm, "
                f"stop={self.stop_mode}, " + tail)


@dataclass
class Bar:
    t: datetime   # bar START time, New York tz-aware
    o: float
    h: float
    l: float
    c: float
    v: float = 0.0


def hm(s: str) -> dtime:
    h, m = s.strip().split(":")
    return dtime(int(h), int(m))


def parse_ts(s: str, zone=None) -> datetime:
    """An ISO time as New York time. Times without an offset are in `zone` (New York by default)."""
    s = s.strip().replace("Z", "+00:00")
    dt = datetime.fromisoformat(s)
    if dt.tzinfo is None:
        if zone is None or zone is ET:
            return dt.replace(tzinfo=ET)
        return dt.replace(tzinfo=zone).astimezone(ET)
    return dt.astimezone(ET)


# --------------------------------------------------------------------------
# Strategy: signal logic for one trading day (shared by backtest and paper)
# --------------------------------------------------------------------------

class OrbDay:
    """Feed COMPLETED 1-minute bars in time order; on_bar returns a signal or None."""

    def __init__(self, cfg: Config, day: date):
        self.cfg = cfg
        self.day = day
        self.open_dt = datetime.combine(day, hm(cfg.session_open), ET)
        self.range_end = self.open_dt + timedelta(minutes=cfg.range_minutes)
        self.cutoff = datetime.combine(day, hm(cfg.entry_cutoff), ET)
        self.hi = None
        self.lo = None
        self.range_bars = 0
        self.finalized = False
        self.skip_reason = None
        self.bucket_start = None
        self.bucket_close = None
        self.bucket_done = True
        self.trades_taken = 0

    def _finalize(self):
        self.finalized = True
        if self.range_bars < max(1, int(self.cfg.range_minutes * 0.6)) or self.hi is None:
            self.skip_reason = "not enough bars in opening range"
            return
        width_pct = (self.hi - self.lo) / self.lo * 100
        if self.cfg.max_range_pct and width_pct > self.cfg.max_range_pct:
            self.skip_reason = f"range too wide ({width_pct:.2f}%)"
        elif self.cfg.min_range_pct and width_pct < self.cfg.min_range_pct:
            self.skip_reason = f"range too narrow ({width_pct:.2f}%)"

    def _evaluate(self, start, close):
        close_time = start + timedelta(minutes=self.cfg.confirm_minutes)
        if close_time > self.cutoff:
            return None
        if close > self.hi:
            side = "long"
        elif close < self.lo and not self.cfg.long_only:
            side = "short"
        else:
            return None
        return {"side": side, "type": "market", "time": close_time, "trigger": close, "price": close,
                "range_hi": self.hi, "range_lo": self.lo}

    def on_bar(self, b: Bar):
        if b.t < self.open_dt:
            return None
        if b.t < self.range_end:
            self.hi = b.h if self.hi is None else max(self.hi, b.h)
            self.lo = b.l if self.lo is None else min(self.lo, b.l)
            self.range_bars += 1
            if b.t + ONE_MIN >= self.range_end:
                self._finalize()
            return None
        if not self.finalized:
            self._finalize()
        if self.skip_reason or self.trades_taken >= self.cfg.max_trades_per_day:
            return None

        cm = self.cfg.confirm_minutes
        idx = int((b.t - self.range_end).total_seconds() // 60) // cm
        start = self.range_end + timedelta(minutes=idx * cm)
        sig = None
        if start != self.bucket_start:
            # The previous confirmation candle never got its last minute (thin data
            # leaves gaps): judge it on the last close it did get.
            if self.bucket_start is not None and not self.bucket_done:
                sig = self._evaluate(self.bucket_start, self.bucket_close)
            self.bucket_start, self.bucket_done = start, False
        self.bucket_close = b.c
        if b.t + ONE_MIN == start + timedelta(minutes=cm):
            self.bucket_done = True
            if sig is None:
                sig = self._evaluate(start, b.c)
        return sig

    def levels(self, side: str, entry: float):
        """Return (stop, target, risk) for an entry price, or None if invalid."""
        mid = (self.hi + self.lo) / 2
        if side == "long":
            stop = self.lo if self.cfg.stop_mode == "range" else mid
            risk = entry - stop
            target = entry + self.cfg.reward_risk * risk
        else:
            stop = self.hi if self.cfg.stop_mode == "range" else mid
            risk = stop - entry
            target = entry - self.cfg.reward_risk * risk
        if risk <= 0:
            return None
        return stop, target, risk



class TjrDay:
    """TJR-style model for one day, fed COMPLETED 1-minute bars (premarket included).

    1. Liquidity: previous day's regular-hours high/low and the premarket high/low.
       A level counts only if the session opens on the near side of it.
    2. Sweep: a candle trades through a level (high taken = look for shorts,
       low taken = look for longs). Each level can be swept once a day.
    3. Break of structure: within `tjr_bos_within` candles, a candle CLOSES beyond the
       lowest low (for shorts) / highest high (for longs) of the `tjr_swing` candles
       before the sweep. If price runs further first, the sweep extreme moves with it.
    4. Fair value gap: the latest 3-candle gap in the move from the sweep to the break.
       No gap, no trade.
    5. Entry: a limit order at the gap's near edge or middle, waiting `tjr_expiry`
       candles. Stop beyond the sweep extreme; target reward_risk x risk.
    """

    def __init__(self, cfg: Config, day: date, prev_hi=None, prev_lo=None):
        self.cfg = cfg
        self.day = day
        self.open_dt = datetime.combine(day, hm(cfg.session_open), ET)
        self.cutoff = datetime.combine(day, hm(cfg.entry_cutoff), ET)
        self.pm_start = datetime.combine(day, dtime(4, 0), ET)
        self.tf = timedelta(minutes=cfg.tjr_tf)
        self.prev_hi, self.prev_lo = prev_hi, prev_lo
        self.pm_hi = self.pm_lo = None
        self.levels = {}          # name -> [value, "high"|"low", still_available]
        self.candles = []         # completed session candles: dict t,o,h,l,c
        self.cur = None
        self.setup = None         # active sweep waiting for a break of structure
        self.trades_taken = 0
        self.finalized = False    # True once the session has started
        self.skip_reason = None
        self.events = []          # human-readable notes for the paper log

    def liquidity(self):
        return {k: round(v[0], 4) for k, v in self.levels.items()}

    def _start_session(self, first_open):
        self.finalized = True
        cands = []
        if self.cfg.tjr_use_pd and self.prev_hi is not None:
            cands += [("PDH", self.prev_hi, "high"), ("PDL", self.prev_lo, "low")]
        if self.cfg.tjr_use_pm and self.pm_hi is not None:
            cands += [("PMH", self.pm_hi, "high"), ("PML", self.pm_lo, "low")]
        for name, val, kind in cands:
            ok = first_open < val if kind == "high" else first_open > val
            self.levels[name] = [val, kind, ok]
        if not any(v[2] for v in self.levels.values()):
            self.skip_reason = ("no liquidity levels" if not self.levels
                                else "opened beyond every level")
        else:
            self.events.append("Liquidity: " + ", ".join(
                f"{k} {v[0]:.2f}" + ("" if v[2] else " (already taken)") for k, v in self.levels.items()))

    def on_bar(self, b: Bar):
        if b.t < self.open_dt:
            if b.t >= self.pm_start:
                self.pm_hi = b.h if self.pm_hi is None else max(self.pm_hi, b.h)
                self.pm_lo = b.l if self.pm_lo is None else min(self.pm_lo, b.l)
            return None
        if not self.finalized:
            self._start_session(b.o)
        idx = int((b.t - self.open_dt).total_seconds() // 60) // self.cfg.tjr_tf
        start = self.open_dt + idx * self.tf
        sig = None
        if self.cur and self.cur["t"] != start:        # last minute of that candle was missing
            sig = self._close(self.cur)
            self.cur = None
        if self.cur is None:
            self.cur = {"t": start, "o": b.o, "h": b.h, "l": b.l, "c": b.c}
        else:
            c = self.cur
            c["h"], c["l"], c["c"] = max(c["h"], b.h), min(c["l"], b.l), b.c
        if b.t + ONE_MIN == start + self.tf:
            s2 = self._close(self.cur)
            self.cur = None
            sig = sig or s2
        return sig

    def _close(self, c):
        self.candles.append(c)
        i = len(self.candles) - 1
        end = c["t"] + self.tf
        if self.skip_reason or end > self.cutoff or self.trades_taken >= self.cfg.max_trades_per_day:
            return None
        cfg, cs = self.cfg, self.candles

        def structure(j, side):
            prior = cs[max(0, j - cfg.tjr_swing):j] or [cs[j]]
            return min(x["l"] for x in prior) if side == "short" else max(x["h"] for x in prior)

        # 1) sweeps of untaken levels (the newest sweep wins)
        for name, lv in self.levels.items():
            val, kind, avail = lv
            if not avail:
                continue
            if kind == "high" and c["h"] > val:
                side, ext = "short", c["h"]
            elif kind == "low" and c["l"] < val:
                side, ext = "long", c["l"]
            else:
                continue
            lv[2] = False
            if side == "long" and cfg.long_only:
                continue
            self.setup = {"side": side, "level_name": name, "level": val, "extreme": ext,
                          "sweep_i": i, "sweep_time": c["t"], "struct": structure(i, side)}
            self.events.append(f"Swept {name} {val:.2f} at {c['t']:%H:%M} "
                               f"(extreme {ext:.2f}); watching for a break "
                               f"{'below' if side == 'short' else 'above'} {self.setup['struct']:.2f}")
        s = self.setup
        if not s:
            return None

        # 2) price runs further: move the extreme and the structure level with it
        if s["sweep_i"] != i and ((s["side"] == "short" and c["h"] > s["extreme"]) or
                                  (s["side"] == "long" and c["l"] < s["extreme"])):
            s["extreme"] = c["h"] if s["side"] == "short" else c["l"]
            s["sweep_i"], s["sweep_time"] = i, c["t"]
            s["struct"] = structure(i, s["side"])
            return None
        if i - s["sweep_i"] > cfg.tjr_bos_within:
            self.events.append(f"No break of structure after the {s['level_name']} sweep: setup dropped")
            self.setup = None
            return None
        if i == s["sweep_i"]:
            return None

        # 3) break of structure: a close beyond the structure level
        short = s["side"] == "short"
        if not ((short and c["c"] < s["struct"]) or (not short and c["c"] > s["struct"])):
            return None
        self.setup = None

        # 4) the latest fair value gap in the displacement leg
        zone = None
        for k in range(i, s["sweep_i"] + 1, -1):
            a, z = cs[k - 2], cs[k]
            if short and a["l"] > z["h"]:
                zone = (z["h"], a["l"], cs[k - 1]["t"])
                break
            if not short and a["h"] < z["l"]:
                zone = (a["h"], z["l"], cs[k - 1]["t"])
                break
        if not zone:
            self.events.append(f"Break of structure at {end:%H:%M} but no fair value gap: no trade")
            return None
        lo, hi, gap_t = zone
        if cfg.tjr_entry == "mid":
            entry = (lo + hi) / 2
        else:
            entry = lo if short else hi
        stop = s["extreme"] + cfg.tjr_stop_buffer if short else s["extreme"] - cfg.tjr_stop_buffer
        if (short and not (c["c"] < entry < stop)) or (not short and not (stop < entry < c["c"])):
            self.events.append(f"Break of structure at {end:%H:%M} but the gap is not above/below price: no trade")
            return None
        risk = abs(stop - entry)
        target = entry - cfg.reward_risk * risk if short else entry + cfg.reward_risk * risk
        expires = min(end + cfg.tjr_expiry * self.tf, self.cutoff)
        if expires <= end:
            self.events.append(f"Break of structure at {end:%H:%M} is at the last entry time: no trade")
            return None
        return {"side": s["side"], "type": "limit", "time": end, "price": entry, "trigger": c["c"],
                "stop": stop, "target": target, "expires": expires,
                "setup": f"{s['level_name']} sweep", "level_name": s["level_name"], "level": s["level"],
                "sweep_extreme": s["extreme"], "sweep_time": s["sweep_time"].strftime("%H:%M"),
                "fvg_lo": lo, "fvg_hi": hi, "fvg_time": gap_t.strftime("%H:%M"),
                "bos_time": end.strftime("%H:%M"), "liq": self.liquidity()}


def make_day(cfg: Config, day: date, prev=None, overnight=None):
    """The strategy object for one trading day. prev = (high, low) of the previous session;
    overnight = (high, low) of the evening before (futures data only)."""
    if cfg.strategy == "tjr":
        t = TjrDay(cfg, day, *(prev or (None, None)))
        if overnight_session(cfg):
            # Futures trade overnight: "premarket" is the whole Globex night (18:00 to the open)
            t.pm_start = datetime.combine(day, dtime(0, 0), ET)
            if overnight:
                t.pm_hi, t.pm_lo = overnight
        return t
    return OrbDay(cfg, day)


def overnight_session(cfg):
    return cfg.is_fut and cfg.fut_data == "futures"


def plan(strat, sig):
    """(entry, stop, target) for a signal: limit setups carry their own, ORB derives them."""
    if "stop" in sig:
        return sig["price"], sig["stop"], sig["target"]
    lv = strat.levels(sig["side"], sig["price"])
    return (sig["price"], lv[0], lv[1]) if lv else None


def session_hilo(bars, session_open="09:30", close="16:00"):
    """High and low of the regular session in a list of one day's bars."""
    o, c = hm(session_open), hm(close)
    rth = [b for b in bars if o <= b.t.time() < c]
    if not rth:
        return None
    return max(b.h for b in rth), min(b.l for b in rth)


# --------------------------------------------------------------------------
# Backtest
# --------------------------------------------------------------------------

_COLS = {   # accepted column names, compared after lower-casing and trimming
    "ts": ("timestamp", "time", "datetime", "date time", "date_time", "t", "gmt time", "local time",
           "timestamp (utc)", "time (utc)", "date"),
    "open": ("open", "o", "open price"),
    "high": ("high", "h", "high price"),
    "low": ("low", "l", "low price"),
    "close": ("close", "c", "close price", "close/last", "last", "price"),
    "volume": ("volume", "v", "vol", "vol."),
}
_TS_FORMATS = ("%m/%d/%Y %H:%M", "%m/%d/%Y %H:%M:%S", "%m/%d/%Y %I:%M %p", "%m/%d/%Y %I:%M:%S %p",
               "%Y/%m/%d %H:%M", "%Y/%m/%d %H:%M:%S", "%Y.%m.%d %H:%M", "%Y.%m.%d %H:%M:%S",
               "%d.%m.%Y %H:%M:%S.%f", "%d.%m.%Y %H:%M:%S", "%d.%m.%Y %H:%M", "%Y%m%d %H:%M:%S", "%Y%m%d %H%M%S")


def _parse_any_ts(s: str, zone=None) -> datetime:
    """ISO times, Unix seconds/milliseconds (UTC), or common spreadsheet formats (in `zone`,
    New York by default), returned as New York time."""
    s = s.strip().strip('"')
    if s.replace(".", "", 1).isdigit() and len(s) >= 9:
        v = float(s)
        return datetime.fromtimestamp(v / 1000 if v > 1e11 else v, timezone.utc).astimezone(ET)
    try:
        return parse_ts(s, zone)
    except ValueError:
        pass
    for fmt in _TS_FORMATS:
        try:
            dt = datetime.strptime(s, fmt)
            return dt.replace(tzinfo=ET) if zone is None or zone is ET else dt.replace(tzinfo=zone).astimezone(ET)
        except ValueError:
            continue
    raise ValueError(f"unrecognised time '{s}'")


def _num(s):
    return float(str(s).strip().replace("$", "").replace(",", ""))


def load_csv(path: str, tz: str = "ny"):
    """1-minute bars from a CSV. Accepts most exports: comma/semicolon/tab separated, any letter
    case, a byte-order mark, separate date and time columns, Unix timestamps, $ signs.
    tz: the zone of times written without an offset ("ny", "chicago" or "utc").
    Raises ValueError saying what's wrong if it can't find bars."""
    zone = CSV_ZONES.get(tz)
    if zone is None:
        raise ValueError("tz must be one of: " + ", ".join(CSV_ZONES))
    with open(path, "rb") as f:
        raw = f.read()
    if raw[:2] in (b"\xff\xfe", b"\xfe\xff"):
        text = raw.decode("utf-16")
    else:
        text = raw.decode("utf-8-sig", errors="replace")
    text = text.lstrip("\ufeff")
    first = text[:4096]
    try:
        delim = csv.Sniffer().sniff(first.split("\n", 1)[0], delimiters=",;\t|").delimiter
    except csv.Error:
        delim = ","
    reader = csv.reader(text.splitlines(), delimiter=delim)
    header = next(reader, None)
    if not header:
        raise ValueError("the file is empty")
    names = [h.strip().strip('"').strip("\ufeff").lower() for h in header]
    col = {}
    for key, aliases in _COLS.items():
        for a in aliases:
            if a in names:
                col[key] = names.index(a)
                break
    # separate "date" and "time" columns -> combine them
    split_dt = "date" in names and "time" in names
    if split_dt:
        col["ts"] = None
    missing = [k for k in ("ts", "open", "high", "low", "close") if k not in col]
    if missing:
        nice = {"ts": "timestamp"}
        raise ValueError("couldn't find the " + ", ".join(nice.get(m, m) for m in missing) + " column"
                         + ("s" if len(missing) > 1 else "") + ". The file's columns are: "
                         + (", ".join(h.strip() for h in header[:12]) or "(none)"))
    bars, bad, example = [], 0, None
    for row in reader:
        if not row or not any(c.strip() for c in row):
            continue
        try:
            ts = (row[names.index("date")].strip() + " " + row[names.index("time")].strip()) if split_dt else row[col["ts"]]
            vol = col.get("volume")
            bars.append(Bar(_parse_any_ts(ts, zone), _num(row[col["open"]]), _num(row[col["high"]]),
                            _num(row[col["low"]]), _num(row[col["close"]]),
                            _num(row[vol]) if vol is not None and vol < len(row) and row[vol].strip() else 0.0))
        except (ValueError, IndexError) as e:
            bad += 1
            example = example or str(e)
    if not bars:
        raise ValueError("no rows could be read" + (f" (first problem: {example})" if example else ""))
    if bad > max(5, len(bars) // 100):
        raise ValueError(f"{bad} rows couldn't be read (first problem: {example})")
    bars.sort(key=lambda b: b.t)
    # The strategies need 1-minute bars: refuse daily / 5-minute data with a clear reason.
    gaps = {}
    for a, b in zip(bars, bars[1:]):
        if a.t.date() == b.t.date():
            m = round((b.t - a.t).total_seconds() / 60)
            gaps[m] = gaps.get(m, 0) + 1
    if not gaps and len(bars) > 1:
        raise ValueError("this looks like daily data. The strategies need 1-minute bars "
                         "(use Download, or export 1-minute data)")
    if gaps:
        common = max(gaps, key=gaps.get)
        if common != 1:
            raise ValueError(f"these bars are {common} minutes apart. The strategies need 1-minute bars")
    return bars


def group_days(bars):
    days = OrderedDict()
    for b in bars:
        days.setdefault(b.t.date(), []).append(b)
    return days


def backtest(cfg: Config, bars, start: date = None, end: date = None):
    """Returns (trades, skipped_counts, n_days, n_no_signal_days)."""
    days = group_days(bars)
    trades, skipped, n_days, no_signal = [], {}, 0, 0
    prev = eve = None
    night = overnight_session(cfg)
    snap = cfg.snap
    for day, dbars in days.items():
        this_hilo = session_hilo(dbars, cfg.session_open)
        overnight, eve = eve, _evening_hilo(dbars) if night else None
        if night and this_hilo is None:      # e.g. Sunday evening: only night-session bars
            continue
        if (start and day < start) or (end and day > end):
            prev = this_hilo or prev
            continue
        n_days += 1
        strat = make_day(cfg, day, prev, overnight)
        prev = this_hilo or prev
        flatten = datetime.combine(day, hm(cfg.flatten_time), ET)
        pos, pending = None, None
        traded = False

        for b in dbars:
            limit_fill = False
            # 1) fill a pending order
            if pending and pos is None:
                side = pending["side"]
                if pending["type"] == "market":
                    px = snap(b.o)
                    lv = strat.levels(side, px)
                    if lv and b.t < flatten:
                        stop, target = snap(lv[0]), snap(lv[1])
                        risk = (px - stop) if side == "long" else (stop - px)
                        if risk > 0:
                            pos = dict(pending, entry=px, entry_time=b.t, stop=stop, target=target, risk=risk,
                                       qty=cfg.shares_at(px))
                    pending = None
                elif b.t >= pending["expires"] or b.t >= flatten:
                    pending = None                                    # limit order expired
                else:
                    L, stop, target = snap(pending["price"]), snap(pending["stop"]), snap(pending["target"])
                    touched = b.h >= L if side == "short" else b.l <= L
                    if touched:
                        px = max(L, b.o) if side == "short" else min(L, b.o)
                        risk = (stop - px) if side == "short" else (px - stop)
                        if risk > 0:
                            pos = dict(pending, entry=px, entry_time=b.t, risk=risk, stop=stop, target=target,
                                       qty=cfg.shares_at(px))
                            limit_fill = True
                        pending = None
                    elif (side == "short" and b.l <= target) or (side == "long" and b.h >= target):
                        pending = None                                # ran to target without us
                if pos:
                    strat.trades_taken += 1
                    traded = True

            # 2) manage an open position on this bar
            if pos:
                exit_px = reason = None
                if b.t >= flatten:
                    exit_px, reason = b.o, "eod"
                elif pos["side"] == "long":
                    if b.l <= pos["stop"]:                 # stop first if both hit (conservative)
                        exit_px, reason = min(pos["stop"], b.o), "stop"
                    elif b.h >= pos["target"] and not limit_fill:
                        exit_px, reason = max(pos["target"], b.o), "target"
                else:
                    if b.h >= pos["stop"]:
                        exit_px, reason = max(pos["stop"], b.o), "stop"
                    elif b.l <= pos["target"] and not limit_fill:
                        exit_px, reason = min(pos["target"], b.o), "target"
                if reason:
                    trades.append(close_trade(cfg, pos, exit_px, b.t, reason))
                    pos = None

            # 3) look for a new signal
            sig = strat.on_bar(b)
            if sig and pos is None and pending is None and b.t + ONE_MIN < flatten:
                pending = sig

        if pos:  # data ended before flatten time (e.g. an early-close day)
            last = dbars[-1]
            trades.append(close_trade(cfg, pos, last.c, last.t + ONE_MIN, "eod"))
        if strat.skip_reason:
            key = strat.skip_reason.split(" (")[0]
            skipped[key] = skipped.get(key, 0) + 1
        elif strat.finalized and not traded:
            no_signal += 1

    return trades, skipped, n_days, no_signal


def _evening_hilo(bars):
    """High/low of the bars from 16:00 on (the start of a futures night session)."""
    ev = [b for b in bars if b.t.time() >= dtime(16, 0)]
    return (max(b.h for b in ev), min(b.l for b in ev)) if ev else None


def close_trade(cfg, pos, exit_px, exit_time, reason):
    d = 1 if pos["side"] == "long" else -1
    exit_px = cfg.snap(exit_px)
    fut = None
    if cfg.is_fut:
        m, n = cfg.fut_mult, pos.get("qty", cfg.fut_contracts)
        pts = (exit_px - pos["entry"]) * d * m - 2 * cfg.fut_slip_ticks * cfg.fut_tick
        per = pts * cfg.fut_point_value - cfg.fut_commission           # $ per contract
        risk_usd = pos["risk"] * m * cfg.fut_point_value
        fut = {"points": round(pts, 2), "r": round(per / risk_usd, 3), "pnl": round(per * n, 2),
               "fut_entry": round(pos["entry"] * m, 2), "fut_exit": round(exit_px * m, 2),
               "risk_pts": round(pos["risk"] * m, 2), "commission": round(cfg.fut_commission * n, 2),
               "notional": round(pos["entry"] * m * cfg.fut_point_value * n, 2)}
    move = (exit_px - pos["entry"]) * d - 2 * cfg.slippage
    r4 = lambda v: round(v, 4) if isinstance(v, (int, float)) else v  # noqa: E731
    t = {
        "date": pos["entry_time"].date().isoformat(),
        "side": pos["side"],
        "setup": pos.get("setup", "breakout"),
        "entry_time": pos["entry_time"].strftime("%H:%M"),
        "entry": r4(pos["entry"]),
        "stop": r4(pos["stop"]),
        "target": r4(pos["target"]),
        "exit_time": exit_time.strftime("%H:%M"),
        "exit": r4(exit_px),
        "reason": reason,
        "r_multiple": round(move / pos["risk"], 3),
        "qty": pos.get("qty", cfg.qty),
        "pnl": round(move * pos.get("qty", cfg.qty), 2),
    }
    if fut:
        t["r_multiple"], t["pnl"] = fut.pop("r"), fut.pop("pnl")
        t.update(fut)
    if cfg.strategy == "tjr":
        liq = pos.get("liq") or {}
        t.update({k: r4(pos.get(k)) for k in ("level_name", "level", "sweep_extreme", "sweep_time",
                                               "bos_time", "fvg_lo", "fvg_hi", "fvg_time")})
        t.update({k.lower(): liq.get(k, "") for k in ("PDH", "PDL", "PMH", "PML")})
    else:
        t.update({"range_hi": r4(pos["range_hi"]), "range_lo": r4(pos["range_lo"])})
    return t


def stats(trades):
    """Summary numbers for a list of trades (R multiples and $)."""
    out = {"trades": len(trades)}
    if not trades:
        return out
    rs = [t["r_multiple"] for t in trades]
    wins = [r for r in rs if r > 0]
    losses = [r for r in rs if r <= 0]
    gross_win, gross_loss = sum(wins), -sum(losses)
    eq, peak, max_dd = 0.0, 0.0, 0.0
    for r in rs:
        eq += r
        peak = max(peak, eq)
        max_dd = max(max_dd, peak - eq)
    by_reason = {}
    for t in trades:
        by_reason[t["reason"]] = by_reason.get(t["reason"], 0) + 1
    out.update({
        "longs": sum(1 for t in trades if t["side"] == "long"),
        "shorts": sum(1 for t in trades if t["side"] == "short"),
        "win_rate": len(wins) / len(rs) * 100,
        "avg_r": sum(rs) / len(rs),
        "total_r": sum(rs),
        "profit_factor": (gross_win / gross_loss) if gross_loss else None,  # None = no losses
        "max_dd_r": max_dd,
        "avg_win_r": (sum(wins) / len(wins)) if wins else 0.0,
        "avg_loss_r": (sum(losses) / len(losses)) if losses else 0.0,
        "pnl": sum(t["pnl"] for t in trades),
        "exits": by_reason,
    })
    # the same in dollars (depends on the trade size)
    pl = [t["pnl"] for t in trades]
    eq, peak, dd = 0.0, 0.0, 0.0
    for v in pl:
        eq += v
        peak = max(peak, eq)
        dd = max(dd, peak - eq)
    win_d, loss_d = sum(v for v in pl if v > 0), -sum(v for v in pl if v < 0)
    out.update({
        "max_dd_pnl": dd,
        "avg_pnl": sum(pl) / len(pl),
        "best_pnl": max(pl), "worst_pnl": min(pl),
        "gross_win_pnl": win_d, "gross_loss_pnl": loss_d,
        "too_small": sum(1 for t in trades if not t.get("qty", 1)),
        "avg_qty": sum(t.get("qty", 0) for t in trades) / len(trades),
    })
    if "points" in trades[0]:
        out.update({
            "total_points": sum(t["points"] for t in trades),
            "commission_total": sum(t["commission"] for t in trades),
            "avg_notional": sum(t["notional"] for t in trades) / len(trades),
            "avg_risk_pts": sum(t["risk_pts"] for t in trades) / len(trades),
        })
    for name in ("long", "short"):
        g = [t["r_multiple"] for t in trades if t["side"] == name]
        if g:
            out[name] = {"trades": len(g), "win_rate": sum(1 for r in g if r > 0) / len(g) * 100,
                         "total_r": sum(g)}
    return out


def summarize(trades, skipped, n_days, cfg, no_signal=0):
    print(f"\nBacktest  {cfg.symbol}  | {n_days} days of data")
    print("Rules: " + cfg.describe()
          + (f", slippage {cfg.slippage}/share/side" if cfg.slippage else ""))
    if skipped:
        print("Days skipped: " + ", ".join(f"{k}: {v}" for k, v in skipped.items()))
    print(f"Days with no trade: {no_signal}")
    s = stats(trades)
    if not trades:
        print("No trades.")
        return
    print(f"Trades: {s['trades']} ({s['longs']} long, {s['shorts']} short) | exits: "
          + ", ".join(f"{k} {v}" for k, v in sorted(s["exits"].items())))
    print(f"Win rate: {s['win_rate']:.1f}%")
    print(f"Average trade: {s['avg_r']:+.3f}R   Total: {s['total_r']:+.2f}R")
    pf = s["profit_factor"] if s["profit_factor"] is not None else math.inf
    print(f"Profit factor: {pf:.2f}   Max drawdown: {s['max_dd_r']:.2f}R")
    for name in ("long", "short"):
        if name in s:
            g = s[name]
            print(f"  {name.title()}: {g['trades']} trades, {g['win_rate']:.1f}% wins, {g['total_r']:+.2f}R")
    if cfg.is_fut:
        print(f"P&L at {cfg.size_text()}: {s['pnl']:+,.2f}  (max drawdown ${s['max_dd_pnl']:,.2f}, "
              f"after ${s['commission_total']:,.2f} commissions)  |  {s['total_points']:+,.2f} points")
        print(f"  Futures: ${cfg.fut_point_value:g}/point, tick {cfg.fut_tick:g}, "
              + (f"converted from {cfg.symbol} at {cfg.fut_ratio:g} points per $1" if cfg.fut_data == "etf"
                 else "futures price data")
              + f", slippage {cfg.fut_slip_ticks:g} tick(s) each way, average contract value "
              f"${s['avg_notional']:,.0f}, margin about ${cfg.fut_margin * cfg.fut_contracts:,.0f}")
    else:
        print(f"P&L at {cfg.size_text()}: {s['pnl']:+,.2f}  (max drawdown ${s['max_dd_pnl']:,.2f}, before commissions)")
    if s.get("too_small"):
        print(f"  {s['too_small']} trade(s) had $0 P&L: the amount was less than one share")




# --------------------------------------------------------------------------
# Alpaca REST helpers (standard library only)
# --------------------------------------------------------------------------

_KEYS = {"key": None, "secret": None}


def set_keys(key, secret):
    """Use these keys instead of the ALPACA_API_KEY / ALPACA_SECRET_KEY environment variables."""
    _KEYS["key"], _KEYS["secret"] = (key or "").strip() or None, (secret or "").strip() or None


def have_keys():
    return bool((_KEYS["key"] or os.environ.get("ALPACA_API_KEY"))
                and (_KEYS["secret"] or os.environ.get("ALPACA_SECRET_KEY")))


def _keys():
    key = _KEYS["key"] or os.environ.get("ALPACA_API_KEY")
    secret = _KEYS["secret"] or os.environ.get("ALPACA_SECRET_KEY")
    if not key or not secret:
        raise RuntimeError("Set your Alpaca PAPER keys first (ALPACA_API_KEY and ALPACA_SECRET_KEY).")
    return key, secret


def api(method, base, path, params=None, body=None):
    key, secret = _keys()
    url = base + path
    if params:
        url += "?" + urllib.parse.urlencode({k: v for k, v in params.items() if v is not None})
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers={
        "APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret,
        "Content-Type": "application/json", "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            raw = r.read()
            return json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        msg = e.read().decode(errors="ignore")
        if e.code in (401, 403):
            msg += " (check that these are PAPER keys, copied correctly, and that your plan allows this data feed)"
        raise RuntimeError(f"{method} {path} -> HTTP {e.code}: {msg}")


def fetch_bars(symbol, start: datetime, end: datetime, feed="iex", progress=None):
    out, token = [], None
    while True:
        resp = api("GET", DATA_URL, f"/v2/stocks/{symbol}/bars", {
            "timeframe": "1Min",
            "start": start.astimezone(timezone.utc).isoformat().replace("+00:00", "Z"),
            "end": end.astimezone(timezone.utc).isoformat().replace("+00:00", "Z"),
            "limit": 10000, "feed": feed, "adjustment": "raw", "page_token": token})
        for x in (resp or {}).get("bars") or []:
            out.append(Bar(parse_ts(x["t"]), x["o"], x["h"], x["l"], x["c"], x.get("v", 0)))
        if progress:
            progress(len(out), out[-1].t if out else None)
        token = (resp or {}).get("next_page_token")
        if not token:
            return out


def download_csv(symbol, start: date, end: date, out_path, feed="iex", progress=None):
    s = datetime.combine(start, dtime(4, 0), ET)
    e = datetime.combine(end, dtime(20, 0), ET)
    # Free Alpaca plans can't ask for the last 15 minutes of SIP data, so stop a bit before now.
    e = min(e, datetime.now(ET) - timedelta(minutes=16))
    if e <= s:
        raise ValueError("That date range has no finished trading data yet. Pick dates in the past.")
    bars = fetch_bars(symbol.upper(), s, e, feed, progress)
    write_csv(bars, out_path)
    return len(bars)


def write_csv(bars, out_path):
    """Save bars in the app's own format (ISO times with their New York offset)."""
    with open(out_path, "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["timestamp", "open", "high", "low", "close", "volume"])
        for b in bars:
            w.writerow([b.t.isoformat(), b.o, b.h, b.l, b.c, b.v])


def cmd_download(a):
    print(f"Downloading {a.symbol} 1-minute bars ({a.feed} feed) {a.start} to {a.end} ...")
    n = download_csv(a.symbol, date.fromisoformat(a.start), date.fromisoformat(a.end), a.out, a.feed)
    print(f"Saved {n} bars to {a.out}")


# --------------------------------------------------------------------------
# Paper trading
# --------------------------------------------------------------------------

def flatten_symbol(symbol, dry, log=print):
    if dry:
        log(f"[dry-run] would cancel {symbol} orders and close any position")
        return
    for o in api("GET", PAPER_TRADING_URL, "/v2/orders", {"status": "open", "symbols": symbol}) or []:
        api("DELETE", PAPER_TRADING_URL, f"/v2/orders/{o['id']}")
    if api("GET", PAPER_TRADING_URL, f"/v2/positions/{symbol}"):
        api("DELETE", PAPER_TRADING_URL, f"/v2/positions/{symbol}")
        log(f"Closed {symbol} position")
    else:
        log(f"No open {symbol} position to close")


class PaperTrader:
    """Runs a strategy live against an Alpaca paper account. Call run() in a thread; stop() ends it."""

    LATE_SIGNAL = timedelta(minutes=3)   # older signals (seen on a restart) are not traded

    def __init__(self, cfg: Config, dry_run=False, feed="iex", log_path="orb_paper_log.txt",
                 on_log=None):
        if cfg.is_fut:
            raise ValueError("Futures mode is for backtests only: Alpaca paper trades shares. "
                             "Set Trade size to a dollar amount or shares to paper trade.")
        self.cfg, self.dry_run, self.feed = cfg, dry_run, feed
        self.log_path, self.on_log = log_path, on_log
        self._stop = threading.Event()
        self.lock = threading.Lock()
        self.strat = None
        self.pending = None            # a resting limit order (TJR)
        self.order_seq = 0             # order ids used today
        self.state = {
            "running": False, "status": "starting", "day": None, "strategy": cfg.strategy,
            "range_hi": None, "range_lo": None, "skip_reason": None, "levels": {},
            "pending_order": None, "signals": [], "bars": [], "account": None, "position": None,
            "flatten_at": None, "last_check": None, "error": None,
        }

    # ---- helpers ----
    def log(self, msg):
        line = f"{datetime.now(ET):%Y-%m-%d %H:%M:%S} ET  {msg}"
        if self.on_log:
            self.on_log(line)
        else:
            print(line, flush=True)
        if self.log_path:
            try:
                with open(self.log_path, "a") as f:
                    f.write(line + "\n")
            except OSError:
                pass

    def _set(self, **kw):
        with self.lock:
            self.state.update(kw)

    def snapshot(self):
        with self.lock:
            s = dict(self.state)
            s["signals"] = list(s["signals"])
            s["bars"] = list(s["bars"])
            return s

    def stop(self):
        self._stop.set()

    def _sleep(self, seconds):
        return self._stop.wait(seconds)

    def _refresh_account(self):
        acct = api("GET", PAPER_TRADING_URL, "/v2/account")
        pos = api("GET", PAPER_TRADING_URL, f"/v2/positions/{self.cfg.symbol}")
        self._set(account={k: acct.get(k) for k in ("account_number", "equity", "cash",
                                                     "buying_power", "last_equity", "status")} if acct else None,
                  position={k: pos.get(k) for k in ("qty", "side", "avg_entry_price", "current_price",
                                                    "unrealized_pl", "unrealized_plpc", "market_value")} if pos else None)
        return pos

    def _orders_placed_today(self, day_open):
        """(trades, orders) the bot already placed today, so a restart doesn't trade twice.
        Cancelled/expired orders don't count as trades but still use up an order id."""
        if self.dry_run:
            return 0, 0
        prefix = f"orb-{self.cfg.symbol}-{day_open.date().isoformat()}-"
        orders = api("GET", PAPER_TRADING_URL, "/v2/orders", {
            "status": "all", "symbols": self.cfg.symbol, "limit": 100,
            "after": day_open.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")}) or []
        mine = [o for o in orders if (o.get("client_order_id") or "").startswith(prefix)]
        return (sum(1 for o in mine if o.get("status") not in ("canceled", "expired", "rejected")),
                len(mine))

    def _previous_session(self, day):
        """(high, low) of the most recent regular session before `day`."""
        start = datetime.combine(day - timedelta(days=7), dtime(9, 0), ET)
        end = datetime.combine(day, dtime(0, 0), ET)
        days = group_days(fetch_bars(self.cfg.symbol, start, end, self.feed))
        for d in sorted(days, reverse=True):
            hl = session_hilo(days[d], self.cfg.session_open)
            if hl:
                return hl
        return None

    # ---- main loop ----
    def run(self):
        cfg = self.cfg
        self._set(running=True, status="connecting", error=None)
        try:
            acct = api("GET", PAPER_TRADING_URL, "/v2/account")
            if not acct:
                raise RuntimeError("Could not read the paper account. Check that your keys are PAPER keys.")
        except Exception as e:
            self.log(f"Could not connect: {e}")
            self._set(running=False, status="stopped", error=str(e))
            return
        self.log(f"Connected to Alpaca PAPER account {acct.get('account_number')} "
                 f"| equity {acct.get('equity')} | {'DRY RUN, no orders' if self.dry_run else 'orders ON'}")
        self.log(f"Watching {cfg.symbol}, {cfg.size_text()}. {cfg.describe()}")

        current_day, done_today, last_t = None, False, None
        while not self._stop.is_set():
            try:
                clock = api("GET", PAPER_TRADING_URL, "/v2/clock")
                now = datetime.now(ET)
                self._set(last_check=now.strftime("%H:%M:%S"))
                if not clock["is_open"]:
                    nxt = parse_ts(clock["next_open"])
                    wait = max(30, min(1800, (nxt - now).total_seconds() - 60))
                    self._set(status=f"market closed, opens {nxt:%a %b %d %H:%M} ET")
                    if self.state.get("status_logged") != nxt:
                        self.log(f"Market closed. Next open {nxt:%a %Y-%m-%d %H:%M} ET")
                        self._set(status_logged=nxt)
                    self._refresh_account()
                    self._sleep(wait)
                    continue

                if now.date() != current_day:
                    current_day = now.date()
                    prev = self._previous_session(current_day) if cfg.strategy == "tjr" else None
                    self.strat, done_today, last_t, self.pending = make_day(cfg, current_day, prev), False, None, None
                    self.strat.trades_taken, self.order_seq = self._orders_placed_today(self.strat.open_dt)
                    self._set(day=current_day.isoformat(), range_hi=None, range_lo=None, levels={},
                              skip_reason=None, signals=[], bars=[], pending_order=None)
                    self.log(f"New session {current_day}"
                             + (f" ({self.strat.trades_taken} bot order(s) already placed today)"
                                if self.strat.trades_taken else ""))
                strat = self.strat

                # Flatten at the set time, or 5 minutes before an early close.
                flatten = datetime.combine(current_day, hm(cfg.flatten_time), ET)
                close_at = parse_ts(clock["next_close"])
                if close_at.date() == current_day:
                    flatten = min(flatten, close_at - timedelta(minutes=5))
                self._set(flatten_at=flatten.strftime("%H:%M"))

                if now >= flatten:
                    if not done_today:
                        flatten_symbol(cfg.symbol, self.dry_run, self.log)
                        self.pending = None
                        self._set(pending_order=None)
                        done_today = True
                        self.log("Done for the day.")
                        self._refresh_account()
                    self._set(status="done for the day")
                    self._sleep(60)
                    continue

                if now < strat.open_dt and cfg.strategy != "tjr":
                    self._set(status="waiting for the open")
                else:
                    since = datetime.combine(current_day, dtime(4, 0), ET) if cfg.strategy == "tjr" else strat.open_dt
                    bars = fetch_bars(cfg.symbol, since, now, self.feed)
                    show_from = strat.open_dt - timedelta(minutes=30)
                    new = []
                    for b in bars:
                        if (last_t is not None and b.t <= last_t) or b.t + ONE_MIN > now:
                            continue                      # already seen, or still forming
                        last_t = b.t
                        if b.t >= show_from:
                            new.append([b.t.strftime("%H:%M"), b.o, b.h, b.l, b.c])
                        self._watch_pending(b)
                        was_final = strat.finalized
                        sig = strat.on_bar(b)
                        if isinstance(strat, OrbDay) and strat.finalized and not was_final:
                            if strat.skip_reason:
                                self.log(f"Opening range {strat.lo:.2f}-{strat.hi:.2f}: skipping today ({strat.skip_reason})")
                            else:
                                self.log(f"Opening range set: high {strat.hi:.2f}, low {strat.lo:.2f}")
                        for ev in getattr(strat, "events", []):
                            self.log(ev)
                        if hasattr(strat, "events"):
                            strat.events.clear()
                        if sig:
                            self._handle_signal(sig, now)
                    self._check_pending(now)
                    with self.lock:
                        self.state["bars"].extend(new)
                        if isinstance(strat, OrbDay):
                            self.state.update(range_hi=strat.hi, range_lo=strat.lo)
                        else:
                            self.state["levels"] = {k: [v[0], v[2]] for k, v in strat.levels.items()}
                        self.state["skip_reason"] = strat.skip_reason
                    pos = self._refresh_account()
                    self._set(status=self._status_text(pos, now), error=None)
            except Exception as e:  # keep running through network hiccups
                self.log(f"Error: {e}")
                self._set(error=str(e))

            # wake a few seconds after the next minute boundary
            now = datetime.now(ET)
            self._sleep(max(5, 65 - now.second))

        self._set(running=False, status="stopped")
        self.log("Paper trader stopped.")

    def _status_text(self, pos, now):
        strat, cfg = self.strat, self.cfg
        if pos:
            return "in a position"
        if self.pending:
            p = self.pending
            return f"limit {p['side']} order waiting at {p['price']:.2f} until {p['expires']:%H:%M}"
        if not strat.finalized:
            return "building the opening range" if cfg.strategy == "orb" else "waiting for the open (tracking premarket)"
        if strat.skip_reason:
            return f"skipping today: {strat.skip_reason}"
        if strat.trades_taken >= cfg.max_trades_per_day:
            return "max trades taken, waiting for flatten time"
        if now >= strat.cutoff:
            return "past the last entry time, waiting for flatten time"
        if cfg.strategy == "tjr":
            s = strat.setup
            if s:
                return (f"{s['level_name']} swept: waiting for a break "
                        f"{'below' if s['side'] == 'short' else 'above'} {s['struct']:.2f}")
            return "watching for a liquidity sweep"
        return "watching for a breakout"

    def _record(self, rec, action):
        rec["action"] = action
        with self.lock:
            for r in self.state["signals"]:
                if r is rec:
                    return
            self.state["signals"].append(rec)

    def _handle_signal(self, sig, now):
        cfg, strat = self.cfg, self.strat
        rec = {"time": sig["time"].strftime("%H:%M"), "side": sig["side"], "type": sig["type"],
               "trigger": round(sig["price"], 4), "action": "", "setup": sig.get("setup", "breakout")}
        p = plan(strat, sig)
        if p:
            rec["stop"], rec["target"] = round(p[1], 2), round(p[2], 2)
        if now - sig["time"] > self.LATE_SIGNAL:
            strat.trades_taken += 1      # the backtest would have taken it; don't trade later today
            self.log(f"Signal {sig['side']} at {rec['time']} was before the bot started: not traded")
            return self._record(rec, "missed (bot started late)")
        if not p:
            return self._record(rec, "skipped (no room for a stop)")
        if self.pending:
            self.log(f"Signal {sig['side']} ignored: a limit order is already waiting")
            return self._record(rec, "ignored (limit order already waiting)")
        if api("GET", PAPER_TRADING_URL, f"/v2/positions/{cfg.symbol}"):
            self.log(f"Signal {sig['side']} ignored: already in a position")
            return self._record(rec, "ignored (already in a position)")
        entry, stop, target = p
        qty = cfg.shares_at(entry)
        if qty < 1:
            self.log(f"Signal {sig['side']} skipped: ${cfg.trade_dollars:,.0f} buys less than one share at {entry:.2f}")
            return self._record(rec, "skipped (amount is less than one share)")
        rec["qty"] = qty
        if sig["type"] == "market":
            strat.trades_taken += 1      # limit orders count once they fill, as in the backtest
        self.order_seq += 1
        kind = "LIMIT " if sig["type"] == "limit" else ""
        self.log(f"SIGNAL {kind}{sig['side'].upper()} ({rec['setup']}) at {rec['time']} "
                 f"{'limit ' if kind else 'close '}{entry:.2f} | stop {stop:.2f} | target {target:.2f}"
                 + (f" | gap {sig['fvg_lo']:.2f}-{sig['fvg_hi']:.2f}" if "fvg_lo" in sig else ""))
        order = {"symbol": cfg.symbol, "qty": str(qty), "side": "buy" if sig["side"] == "long" else "sell",
                 "time_in_force": "day", "order_class": "bracket",
                 "client_order_id": f"orb-{cfg.symbol}-{strat.day.isoformat()}-{self.order_seq}",
                 "take_profit": {"limit_price": f"{target:.2f}"}, "stop_loss": {"stop_price": f"{stop:.2f}"}}
        if sig["type"] == "limit":
            order.update(type="limit", limit_price=f"{entry:.2f}")
        else:
            order["type"] = "market"
        oid = None
        if self.dry_run:
            self._record(rec, "dry run (no order)" if sig["type"] == "market" else "dry run: limit waiting")
        else:
            resp = api("POST", PAPER_TRADING_URL, "/v2/orders", body=order)
            oid = resp.get("id")
            self.log(f"Bracket order submitted: id {oid} status {resp.get('status')}")
            self._record(rec, f"order sent ({resp.get('status')})" if sig["type"] == "market" else "limit order waiting")
        if sig["type"] == "limit":
            self.pending = {"id": oid, "side": sig["side"], "price": entry, "stop": stop, "target": target,
                            "expires": sig["expires"], "rec": rec, "after": sig["time"], "done": None}
            self._set(pending_order={"side": sig["side"], "price": entry, "stop": stop, "target": target,
                                     "expires": sig["expires"].strftime("%H:%M"), "from": rec["time"],
                                     "fvg_lo": sig.get("fvg_lo"), "fvg_hi": sig.get("fvg_hi"),
                                     "level_name": sig.get("level_name"), "level": sig.get("level")})

    def _watch_pending(self, b):
        """Track a resting limit order against each new bar (fills for dry runs, invalidation for both)."""
        p = self.pending
        if not p or p["done"] or b.t < p["after"]:
            return
        short = p["side"] == "short"
        if (short and b.h >= p["price"]) or (not short and b.l <= p["price"]):
            p["done"] = "filled"
        elif (short and b.l <= p["target"]) or (not short and b.h >= p["target"]):
            p["done"] = "target reached first"
        elif b.t + ONE_MIN >= p["expires"]:
            p["done"] = "expired"

    def _check_pending(self, now):
        p = self.pending
        if not p:
            return
        if not self.dry_run and p["id"]:
            o = api("GET", PAPER_TRADING_URL, f"/v2/orders/{p['id']}") or {}
            st = o.get("status")
            if st == "filled" or (st == "partially_filled" and p["done"] != "filled"):
                self.log(f"Limit entry filled at {o.get('filled_avg_price')}")
                self.strat.trades_taken += 1
                self._record(p["rec"], "filled")
                self.pending = None
            elif st in ("canceled", "expired", "rejected"):
                self.log(f"Limit order {st}")
                self._record(p["rec"], f"order {st}")
                self.pending = None
            elif p["done"] in ("target reached first", "expired") or now >= p["expires"]:
                api("DELETE", PAPER_TRADING_URL, f"/v2/orders/{p['id']}")
                why = p["done"] if p["done"] in ("target reached first", "expired") else "expired"
                self.log(f"Cancelled the unfilled limit order ({why})")
                self._record(p["rec"], f"cancelled ({why})")
                self.pending = None
        elif p["done"] or now >= p["expires"]:
            why = p["done"] or "expired"
            if why == "filled":
                self.strat.trades_taken += 1
            self.log(f"[dry-run] limit order {'would have filled' if why == 'filled' else 'cancelled: ' + why}")
            self._record(p["rec"], "dry run: would have filled" if why == "filled" else f"dry run: {why}")
            self.pending = None
        if not self.pending:
            self._set(pending_order=None)


def cmd_paper(a, cfg):
    trader = PaperTrader(cfg, dry_run=a.dry_run, feed=a.feed)
    try:
        trader.run()
    except KeyboardInterrupt:
        trader.stop()


# --------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------

def build_parser():
    strat = argparse.ArgumentParser(add_help=False)
    g = strat.add_argument_group("strategy")
    g.add_argument("--strategy", choices=list(STRATEGIES), default="orb",
                   help="orb = opening range breakout, tjr = sweep + break of structure + fair value gap")
    g.add_argument("--symbol", default="SPY")
    g.add_argument("--session-open", default="09:30")
    g.add_argument("--entry-cutoff", default="11:30", help="no new entries after this ET time")
    g.add_argument("--flatten-time", default="15:55")
    g.add_argument("--rr", type=float, default=2.0, help="reward:risk target multiple")
    g.add_argument("--max-trades", type=int, default=1, help="max entries per day")
    g.add_argument("--long-only", action="store_true")
    g.add_argument("--qty", type=int, default=1, help="shares per trade")
    g.add_argument("--dollars", type=float, default=0.0,
                   help="put this many $ into each trade instead of a fixed --qty")
    g.add_argument("--slippage", type=float, default=0.0, help="backtest: $/share lost per side")
    f = strat.add_argument_group("futures (backtest only)")
    f.add_argument("--futures", choices=list(FUTURES), help="size trades in contracts of this future")
    f.add_argument("--contracts", type=int, default=1)
    f.add_argument("--fut-data", choices=["etf", "futures"], default="etf",
                   help="etf = convert SPY/QQQ moves to futures points; futures = the CSV is futures prices")
    f.add_argument("--ratio", type=float, help="futures points per $1 of the ETF (default: the contract's)")
    f.add_argument("--commission", type=float, help="$ per contract round trip (default: the contract's)")
    f.add_argument("--slip-ticks", type=float, default=0.0, help="ticks lost on entry and again on exit")
    o = strat.add_argument_group("opening range breakout")
    o.add_argument("--range-minutes", type=int, default=15)
    o.add_argument("--confirm-minutes", type=int, default=5, help="1 = enter on any 1m close")
    o.add_argument("--stop-mode", choices=["range", "mid"], default="range")
    o.add_argument("--max-range-pct", type=float, default=0.0)
    o.add_argument("--min-range-pct", type=float, default=0.0)
    t = strat.add_argument_group("TJR-style")
    t.add_argument("--tjr-tf", type=int, default=5, help="candle minutes for sweeps/structure/gaps")
    t.add_argument("--tjr-no-prev-day", action="store_true", help="don't use previous day high/low")
    t.add_argument("--tjr-no-premarket", action="store_true", help="don't use premarket high/low")
    t.add_argument("--tjr-swing", type=int, default=5)
    t.add_argument("--tjr-bos-within", type=int, default=6)
    t.add_argument("--tjr-entry", choices=["edge", "mid"], default="mid")
    t.add_argument("--tjr-expiry", type=int, default=6)
    t.add_argument("--tjr-stop-buffer", type=float, default=0.0)

    p = argparse.ArgumentParser(description="ORB / TJR strategy bot: download, backtest, paper trade.")
    sub = p.add_subparsers(dest="cmd", required=True)

    d = sub.add_parser("download", help="fetch 1-minute bars from Alpaca to CSV")
    d.add_argument("--symbol", default="SPY")
    d.add_argument("--start", required=True, help="YYYY-MM-DD")
    d.add_argument("--end", required=True, help="YYYY-MM-DD")
    d.add_argument("--out", default="bars_1min.csv")
    d.add_argument("--feed", default="iex", help="iex or sip")

    b = sub.add_parser("backtest", parents=[strat], help="backtest on a CSV of 1-minute bars")
    b.add_argument("--data", required=True)
    b.add_argument("--trades-out", default="orb_trades.csv")

    pp = sub.add_parser("paper", parents=[strat], help="run live on an Alpaca paper account")
    pp.add_argument("--dry-run", action="store_true", help="log signals without placing orders")
    pp.add_argument("--feed", default="iex")
    return p


def config_from(a) -> Config:
    cfg = Config(strategy=a.strategy, symbol=a.symbol.upper(), session_open=a.session_open,
                 range_minutes=a.range_minutes, confirm_minutes=a.confirm_minutes,
                 entry_cutoff=a.entry_cutoff, flatten_time=a.flatten_time,
                 stop_mode=a.stop_mode, reward_risk=a.rr, max_trades_per_day=a.max_trades,
                 max_range_pct=a.max_range_pct, min_range_pct=a.min_range_pct,
                 long_only=a.long_only, qty=a.qty, slippage=a.slippage,
                 size_mode="dollars" if a.dollars > 0 else "shares", trade_dollars=a.dollars or 10000.0,
                 tjr_tf=a.tjr_tf, tjr_use_pd=not a.tjr_no_prev_day, tjr_use_pm=not a.tjr_no_premarket,
                 tjr_swing=a.tjr_swing, tjr_bos_within=a.tjr_bos_within, tjr_entry=a.tjr_entry,
                 tjr_expiry=a.tjr_expiry, tjr_stop_buffer=a.tjr_stop_buffer)
    if getattr(a, "futures", None):
        spec = FUTURES[a.futures]
        cfg.size_mode, cfg.fut_contract, cfg.fut_contracts = "futures", a.futures, a.contracts
        cfg.fut_data, cfg.fut_point_value, cfg.fut_tick = a.fut_data, spec["point"], spec["tick"]
        cfg.fut_ratio = a.ratio if a.ratio else spec["ratio"]
        cfg.fut_commission = spec["commission"] if a.commission is None else a.commission
        cfg.fut_slip_ticks, cfg.fut_margin = a.slip_ticks, spec["margin"]
    cfg.validate()
    return cfg


def main():
    a = build_parser().parse_args()
    try:
        if a.cmd == "download":
            cmd_download(a)
        elif a.cmd == "backtest":
            cfg = config_from(a)
            trades, skipped, n_days, no_signal = backtest(cfg, load_csv(a.data))
            summarize(trades, skipped, n_days, cfg, no_signal)
            if trades:
                with open(a.trades_out, "w", newline="") as f:
                    w = csv.DictWriter(f, fieldnames=list(trades[0].keys()))
                    w.writeheader()
                    w.writerows(trades)
                print(f"Trade list saved to {a.trades_out}")
        elif a.cmd == "paper":
            cmd_paper(a, config_from(a))
    except (RuntimeError, ValueError) as e:
        sys.exit(str(e))


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""
orb_app.py - the ORB Strategy Lab app.

Run:   python orb_app.py
It starts a small web server on THIS computer only (127.0.0.1) and opens the app
in your browser. Keep this window open while you use it; close it (or Ctrl+C) to quit.

Options:
  --port 8765        port to use (the next free one is picked if it is busy)
  --no-browser       don't open the browser automatically

Standard library only: nothing to install. Your Alpaca keys stay on this computer:
they are only sent to Alpaca's paper-trading and market-data servers.
"""

import argparse
import itertools
import json
import os
import re
import secrets
import socket
import sys
import threading
import time
import webbrowser
from dataclasses import asdict
from datetime import date, datetime, time as dtime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import orb_bot as ob  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
# The Android app points these at its private storage before importing this module.
DATA_DIR = os.environ.get("ORB_DATA_DIR") or os.path.join(HERE, "data")
KEYS_FILE = os.environ.get("ORB_KEYS_FILE") or os.path.join(HERE, "orb_keys.json")
LOG_FILE = os.path.join(DATA_DIR, "orb_paper_log.txt")
HTML_FILE = os.path.join(HERE, "app.html")
MAX_SWEEP = 600

os.makedirs(DATA_DIR, exist_ok=True)


# --------------------------------------------------------------------------
# App state
# --------------------------------------------------------------------------

class AppState:
    def __init__(self):
        self.lock = threading.Lock()
        self.cache = {}            # path -> (mtime, bars, days)
        self.download = None       # dict describing the current/last download job
        self.trader = None
        self.trader_thread = None
        self.log_lines = []        # paper log, newest last
        self.log_base = 0          # index of log_lines[0] in the whole session

    def add_log(self, line):
        with self.lock:
            self.log_lines.append(line)
            if len(self.log_lines) > 3000:
                drop = len(self.log_lines) - 2000
                self.log_lines = self.log_lines[drop:]
                self.log_base += drop
        print(line, flush=True)

    def bars_for(self, name):
        path = data_path(name)
        mtime = os.path.getmtime(path)
        with self.lock:
            hit = self.cache.get(path)
        if hit and hit[0] == mtime:
            return hit[1], hit[2]
        bars = ob.load_csv(path)
        if not bars:
            raise ValueError("That file has no bars in it.")
        days = ob.group_days(bars)
        with self.lock:
            self.cache[path] = (mtime, bars, days)
        return bars, days


STATE = AppState()


def data_path(name):
    name = os.path.basename(name or "")
    if not name.lower().endswith(".csv") or name.startswith("."):
        raise ValueError("Pick a .csv data file.")
    path = os.path.join(DATA_DIR, name)
    if not os.path.isfile(path):
        raise ValueError(f"No data file named {name}.")
    return path


def safe_name(name):
    base = re.sub(r"[^A-Za-z0-9._-]+", "_", os.path.basename(name or "")).strip("._") or "data"
    if not base.lower().endswith(".csv"):
        base += ".csv"
    return base


def list_files():
    out = []
    for n in sorted(os.listdir(DATA_DIR)):
        if not n.lower().endswith(".csv"):
            continue
        p = os.path.join(DATA_DIR, n)
        info = {"name": n, "size": os.path.getsize(p),
                "modified": datetime.fromtimestamp(os.path.getmtime(p)).strftime("%Y-%m-%d %H:%M")}
        hit = STATE.cache.get(p)
        if hit and hit[0] == os.path.getmtime(p) and hit[2]:
            ds = list(hit[2].keys())
            info.update(first=ds[0].isoformat(), last=ds[-1].isoformat(), days=len(ds), bars=len(hit[1]))
        out.append(info)
    return out


# --------------------------------------------------------------------------
# Keys
# --------------------------------------------------------------------------

class FileKeyStore:
    """Saved keys in a file only this user can read (the desktop app)."""
    label = "saved keys file"

    def load(self):
        with open(KEYS_FILE) as f:
            d = json.load(f)
        return d.get("key"), d.get("secret")

    def save(self, key, secret):
        fd = os.open(KEYS_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump({"key": key, "secret": secret}, f)

    def delete(self):
        try:
            os.remove(KEYS_FILE)
        except OSError:
            pass


KEY_STORE = FileKeyStore()   # the Android app swaps in one backed by the Android Keystore


def load_saved_keys():
    if os.environ.get("ALPACA_API_KEY") and os.environ.get("ALPACA_SECRET_KEY"):
        return "environment variables"
    try:
        ob.set_keys(*KEY_STORE.load())
        return KEY_STORE.label if ob.have_keys() else None
    except (OSError, ValueError, TypeError):
        return None


KEY_SOURCE = load_saved_keys()


def key_hint():
    k = ob._KEYS["key"] or os.environ.get("ALPACA_API_KEY") or ""
    return ("..." + k[-4:]) if len(k) >= 4 else ""


# --------------------------------------------------------------------------
# Actions
# --------------------------------------------------------------------------

def parse_day(s):
    return date.fromisoformat(s) if s else None


def run_backtest(body):
    cfg = ob.Config.from_dict(body.get("config") or {})
    bars, _ = STATE.bars_for(body.get("file"))
    start, end = parse_day(body.get("start")), parse_day(body.get("end"))
    trades, skipped, n_days, no_signal = ob.backtest(cfg, bars, start, end)
    return {"config": asdict(cfg), "trades": trades, "stats": ob.stats(trades),
            "skipped": skipped, "days": n_days, "no_signal": no_signal,
            "first": bars[0].t.date().isoformat(), "last": bars[-1].t.date().isoformat()}


def run_sweep(body):
    base = body.get("config") or {}
    grid = body.get("grid") or {}
    keys = [k for k in ("reward_risk", "stop_mode", "confirm_minutes", "range_minutes", "entry_cutoff",
                        "tjr_tf", "tjr_entry", "tjr_swing", "tjr_bos_within", "tjr_expiry")
            if grid.get(k)]
    combos = list(itertools.product(*[grid[k] for k in keys])) if keys else [()]
    if len(combos) > MAX_SWEEP:
        raise ValueError(f"That is {len(combos)} combinations; keep it under {MAX_SWEEP}.")
    bars, _ = STATE.bars_for(body.get("file"))
    start, end = parse_day(body.get("start")), parse_day(body.get("end"))
    rows = []
    for combo in combos:
        d = dict(base)
        d.update(dict(zip(keys, combo)))
        cfg = ob.Config.from_dict(d)
        trades, _, n_days, _ = ob.backtest(cfg, bars, start, end)
        s = ob.stats(trades)
        rows.append({"params": dict(zip(keys, combo)), "stats": s})
    return {"keys": keys, "rows": rows}


def day_bars(name, day):
    _, days = STATE.bars_for(name)
    d = date.fromisoformat(day)
    out = []
    for b in days.get(d, []):
        if dtime(9, 0) <= b.t.time() < dtime(16, 30):
            out.append([b.t.strftime("%H:%M"), b.o, b.h, b.l, b.c])
    return {"date": day, "bars": out}


def start_download(body):
    with STATE.lock:
        if STATE.download and STATE.download.get("running"):
            raise ValueError("A download is already running.")
    symbol = (body.get("symbol") or "SPY").strip().upper()
    if not re.fullmatch(r"[A-Z.]{1,10}", symbol):
        raise ValueError("That doesn't look like a stock symbol.")
    start, end = date.fromisoformat(body["start"]), date.fromisoformat(body["end"])
    if end < start:
        raise ValueError("End date is before start date.")
    feed = body.get("feed") if body.get("feed") in ("iex", "sip") else "iex"
    name = safe_name(body.get("name") or f"{symbol}_{start}_{end}_{feed}.csv")
    job = {"running": True, "symbol": symbol, "file": name, "bars": 0, "upto": None,
           "error": None, "done": False}
    STATE.download = job

    def work():
        tmp = os.path.join(DATA_DIR, "." + name + ".part")
        try:
            def progress(n, last):
                job["bars"] = n
                job["upto"] = last.date().isoformat() if last else None
            n = ob.download_csv(symbol, start, end, tmp, feed, progress)
            if n == 0:
                raise RuntimeError("Alpaca returned no bars for that symbol and date range.")
            os.replace(tmp, os.path.join(DATA_DIR, name))
            job["bars"], job["done"] = n, True
            STATE.bars_for(name)   # warm the cache so the file list shows its dates
        except Exception as e:
            msg = str(e)
            if "subscription" in msg.lower() or "sip" in msg.lower():
                msg += " Try the IEX feed, which every Alpaca account can use."
            job["error"] = msg
            try:
                os.remove(tmp)
            except OSError:
                pass
        finally:
            job["running"] = False

    threading.Thread(target=work, daemon=True).start()
    return {"ok": True, "file": name}


def save_upload(name, raw, tz="ny"):
    """Save an uploaded CSV. tz = the zone its plain times are in; anything but New York is
    rewritten with New York times so every later read gets them right."""
    if tz not in ob.CSV_ZONES:
        raise ValueError("Unknown time zone.")
    name = safe_name(name)
    path = os.path.join(DATA_DIR, name)
    tmp = path + ".part"
    with open(tmp, "wb") as f:
        f.write(raw)
    try:
        bars = ob.load_csv(tmp, tz)
        if tz != "ny":
            ob.write_csv(bars, tmp)
    except Exception as e:
        os.remove(tmp)
        msg = str(e)
        raise ValueError(f"Couldn't use that file: {msg[:1].lower() + msg[1:]}. It needs 1-minute bars with "
                         "columns for time, open, high, low and close (volume optional).")
    os.replace(tmp, path)
    with STATE.lock:
        STATE.cache.pop(path, None)
    STATE.bars_for(name)
    return {"ok": True, "file": name, "bars": len(bars)}


def retime_file(body):
    """Re-read a saved file whose plain times are in another zone (Android uploads, which
    can't pass the zone along with the file). Times that already carry an offset are kept."""
    tz = body.get("tz") or "ny"
    if tz not in ob.CSV_ZONES:
        raise ValueError("Unknown time zone.")
    path = data_path(body.get("file"))
    bars = ob.load_csv(path, tz)
    tmp = path + ".part"
    ob.write_csv(bars, tmp)
    os.replace(tmp, path)
    with STATE.lock:
        STATE.cache.pop(path, None)
    STATE.bars_for(os.path.basename(path))
    return {"ok": True, "file": os.path.basename(path), "bars": len(bars)}


def paper_running():
    return bool(STATE.trader_thread and STATE.trader_thread.is_alive())


def paper_start(body):
    if paper_running():
        raise ValueError("The paper trader is already running. Stop it first.")
    if not ob.have_keys():
        raise ValueError("Add your Alpaca paper keys in Setup first.")
    cfg = ob.Config.from_dict(body.get("config") or {})
    dry = bool(body.get("dry_run"))
    feed = body.get("feed") if body.get("feed") in ("iex", "sip") else "iex"
    STATE.trader = ob.PaperTrader(cfg, dry_run=dry, feed=feed, log_path=LOG_FILE, on_log=STATE.add_log)
    STATE.trader_thread = threading.Thread(target=STATE.trader.run, daemon=True)
    STATE.trader_thread.start()
    return {"ok": True}


def paper_state(since):
    snap = STATE.trader.snapshot() if STATE.trader else None
    if snap:
        snap["running"] = paper_running()
        snap["config"] = asdict(STATE.trader.cfg)
        snap["dry_run"] = STATE.trader.dry_run
        snap.pop("status_logged", None)
    with STATE.lock:
        start = max(0, since - STATE.log_base)
        lines = STATE.log_lines[start:]
        nxt = STATE.log_base + len(STATE.log_lines)
    return {"trader": snap, "log": lines, "next": nxt}


def set_keys(body):
    global KEY_SOURCE
    key, secret = (body.get("key") or "").strip(), (body.get("secret") or "").strip()
    if not key or not secret:
        raise ValueError("Enter both the API key ID and the secret key.")
    old = dict(ob._KEYS)
    ob.set_keys(key, secret)
    try:
        acct = ob.api("GET", ob.PAPER_TRADING_URL, "/v2/account")
        if not acct:
            raise RuntimeError("Alpaca didn't return an account for these keys.")
    except Exception as e:
        ob._KEYS.update(old)
        raise ValueError(f"Those keys didn't work on the paper account: {e}")
    if body.get("remember"):
        KEY_STORE.save(key, secret)
        KEY_SOURCE = KEY_STORE.label
    else:
        KEY_SOURCE = "this session only"
    return {"ok": True, "account": {k: acct.get(k) for k in ("account_number", "equity", "status")}}


def forget_keys():
    global KEY_SOURCE
    KEY_STORE.delete()
    ob.set_keys(None, None)
    KEY_SOURCE = "environment variables" if ob.have_keys() else None
    return {"ok": True}


def status():
    return {"keys": ob.have_keys(), "key_hint": key_hint(), "key_source": KEY_SOURCE,
            "files": list_files(), "download": STATE.download, "paper_running": paper_running(),
            "defaults": asdict(ob.Config()), "futures": ob.FUTURES}


# --------------------------------------------------------------------------
# HTTP
# --------------------------------------------------------------------------

TOKEN = secrets.token_urlsafe(24)
ALLOWED_HOSTS = set()


class Handler(BaseHTTPRequestHandler):
    server_version = "ORBLab/1.0"

    def log_message(self, fmt, *args):
        pass

    def _send(self, code, body, ctype="application/json"):
        data = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.end_headers()
        self.wfile.write(data)

    def _host_ok(self):
        # Blocks DNS-rebinding: only answer requests addressed to localhost.
        return (self.headers.get("Host") or "").lower() in ALLOWED_HOSTS

    def do_GET(self):
        if not self._host_ok():
            return self._send(403, {"error": "forbidden host"})
        u = urlparse(self.path)
        if u.path in ("/", "/index.html"):
            return self._send(200, page_html(TOKEN), "text/html; charset=utf-8")
        if self.headers.get("X-ORB-Token") != TOKEN:
            return self._send(403, {"error": "bad token: reload the page"})
        return self._send(*route("GET", self.path, b""))

    def do_POST(self):
        if not self._host_ok():
            return self._send(403, {"error": "forbidden host"})
        if self.headers.get("X-ORB-Token") != TOKEN:
            return self._send(403, {"error": "bad token: reload the page"})
        n = int(self.headers.get("Content-Length") or 0)
        if n > 300 * 1024 * 1024:
            return self._send(413, {"error": "file too large"})
        raw = self.rfile.read(n) if n else b""
        return self._send(*route("POST", self.path, raw))


def page_html(token):
    with open(HTML_FILE, "rb") as f:
        return f.read().replace(b"__ORB_TOKEN__", token.encode())


def route(method, path, raw):
    """Answer one API request: returns (http status, JSON-able body). Shared by the
    desktop web server and the Android app's in-process bridge."""
    u = urlparse(path)
    q = {k: v[0] for k, v in parse_qs(u.query).items()}
    try:
        if method == "GET":
            gets = {
                "/api/status": status,
                "/api/daybars": lambda: day_bars(q.get("file"), q.get("date")),
                "/api/paper/state": lambda: paper_state(int(q.get("since") or 0)),
            }
            if u.path not in gets:
                return 404, {"error": "not found"}
            return 200, gets[u.path]()
        if u.path == "/api/upload":
            return 200, save_upload(q.get("name"), raw, q.get("tz") or "ny")
        body = json.loads(raw or b"{}")
        routes = {
            "/api/backtest": lambda: run_backtest(body),
            "/api/sweep": lambda: run_sweep(body),
            "/api/download": lambda: start_download(body),
            "/api/retime": lambda: retime_file(body),
            "/api/keys": lambda: set_keys(body),
            "/api/keys/forget": forget_keys,
            "/api/delete": lambda: (os.remove(data_path(body.get("file"))), {"ok": True})[1],
            "/api/paper/start": lambda: paper_start(body),
            "/api/paper/stop": lambda: (STATE.trader and STATE.trader.stop(), {"ok": True})[1],
            "/api/paper/flatten": lambda: paper_flatten(),
        }
        if u.path not in routes:
            return 404, {"error": "not found"}
        return 200, routes[u.path]()
    except (ValueError, KeyError, RuntimeError, OSError) as e:
        return 400, {"error": str(e)}
    except Exception as e:
        return 500, {"error": f"{type(e).__name__}: {e}"}


def paper_flatten():
    symbol = (STATE.trader.cfg.symbol if STATE.trader else None)
    if not symbol:
        raise ValueError("Start the paper trader first (it knows which symbol to close).")
    ob.flatten_symbol(symbol, STATE.trader.dry_run, STATE.trader.log)
    return {"ok": True}


def free_port(start):
    for p in range(start, start + 50):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind(("127.0.0.1", p))
                return p
            except OSError:
                continue
    raise SystemExit("No free port found.")


def main():
    ap = argparse.ArgumentParser(description="ORB Strategy Lab: backtest and paper trade in your browser.")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--no-browser", action="store_true")
    a = ap.parse_args()

    port = free_port(a.port)
    ALLOWED_HOSTS.update({f"127.0.0.1:{port}", f"localhost:{port}"})
    srv = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    srv.daemon_threads = True
    url = f"http://127.0.0.1:{port}/"
    print(f"ORB Strategy Lab is running at {url}")
    print("Keep this window open while you use the app. Press Ctrl+C to quit.")
    if KEY_SOURCE:
        print(f"Alpaca keys loaded from {KEY_SOURCE}.")
    if not a.no_browser:
        threading.Timer(0.6, lambda: webbrowser.open(url)).start()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        print("\nStopping...")
        if STATE.trader:
            STATE.trader.stop()
        time.sleep(0.2)


if __name__ == "__main__":
    main()

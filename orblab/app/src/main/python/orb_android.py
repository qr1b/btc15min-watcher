"""
orb_android.py - glue between the Android app (Java) and the ORB Strategy Lab engine.

The phone app has no web server: its screen calls handle() through a private
in-app bridge, so no other app on the phone can reach the engine. orb_app.py and
orb_bot.py are the same files the desktop app uses (copied in at build time), so
backtests and signals are identical.
"""

import json
import os
import threading

app = None        # orb_app, imported in init()
ob = None         # orb_bot
_files = None
_lock = threading.Lock()


class VaultKeyStore:
    """Alpaca keys encrypted with a key that lives in the Android Keystore."""
    label = "saved on this phone (encrypted)"

    def __init__(self, vault, path):
        self.vault, self.path = vault, path

    def load(self):
        with open(self.path) as f:
            d = json.loads(self.vault.decrypt(f.read()))
        return d.get("key"), d.get("secret")

    def save(self, key, secret):
        blob = self.vault.encrypt(json.dumps({"key": key, "secret": secret}))
        tmp = self.path + ".part"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(blob)
        os.replace(tmp, self.path)

    def delete(self):
        try:
            os.remove(self.path)
        except OSError:
            pass


def init(files_dir, vault):
    """Called once per app process, before anything else."""
    global app, ob, _files
    with _lock:
        if app is not None:
            return
        _files = files_dir
        os.environ["ORB_DATA_DIR"] = os.path.join(files_dir, "data")
        os.environ["ORB_KEYS_FILE"] = os.path.join(files_dir, "unused_plain_keys.json")
        import orb_app
        import orb_bot
        app, ob = orb_app, orb_bot
        app.KEY_STORE = VaultKeyStore(vault, os.path.join(files_dir, "alpaca_keys.enc"))
        try:
            app.KEY_SOURCE = app.load_saved_keys()
        except Exception:
            app.KEY_SOURCE = None


def _resume_file():
    return os.path.join(_files, "paper_resume.json")


def handle(method, path, body):
    """One API call from the screen. Returns a JSON string {"code": .., "body": ..}."""
    raw = (body or "").encode()
    code, out = app.route(method, path, raw)
    if code == 200 and method == "POST":
        p = path.split("?")[0]
        if p == "/api/paper/start":
            # remembered so the trader can pick up again if Android restarts the app
            with open(_resume_file(), "w") as f:
                f.write(raw.decode() or "{}")
        elif p == "/api/paper/stop":
            _forget_resume()
    return json.dumps({"code": code, "body": out})


def upload(name, path):
    """A CSV the user picked, already copied to a private temp file by Java."""
    try:
        with open(path, "rb") as f:
            raw = f.read()
        code, out = app.route("POST", "/api/upload?name=" + _quote(name), raw)
        return json.dumps({"code": code, "body": out})
    finally:
        try:
            os.remove(path)
        except OSError:
            pass


def _quote(s):
    from urllib.parse import quote
    return quote(s or "data.csv")


def _forget_resume():
    try:
        os.remove(_resume_file())
    except OSError:
        pass


def resume():
    """After Android killed and restarted the app mid-session: start the paper trader
    again with the same settings. Safe: it won't re-place orders it already placed."""
    if app.paper_running() or not os.path.exists(_resume_file()):
        return False
    try:
        with open(_resume_file()) as f:
            body = json.load(f)
        app.paper_start(body)
        app.STATE.add_log("Resumed the paper trader after Android restarted the app.")
        return True
    except Exception as e:
        app.STATE.add_log(f"Couldn't resume the paper trader: {e}")
        return False


def stop_paper():
    """The Stop button on the notification."""
    if app.STATE.trader:
        app.STATE.trader.stop()
    _forget_resume()


def service_state():
    """What the ongoing notification shows."""
    t = app.STATE.trader
    running = app.paper_running()
    if not running or not t:
        return json.dumps({"running": False})
    snap = t.snapshot()
    mode = "signals only" if t.dry_run else "placing paper orders"
    strat = "TJR sweep" if t.cfg.strategy == "tjr" else "Opening range"
    status = snap.get("status") or "running"
    if snap.get("position"):
        p = snap["position"]
        try:
            status = f"In a {p.get('side')} position · open P&L ${float(p.get('unrealized_pl') or 0):+.2f}"
        except (TypeError, ValueError):
            pass
    return json.dumps({"running": True, "title": f"{t.cfg.symbol} paper trader · {strat} · {mode}",
                       "text": status[:1].upper() + status[1:]})

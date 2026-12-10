# HayDay Bot control panel inside the Android app - Developer: RT
# Same UI and the same /api as on the PC (ui.html). Start/Stop drive the app's bot service.
import os, sys, json, time, socket, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = 8765
BOT_LOCK_PORT = 47653          # the bot holds this port while it runs
BASE = RES = ""
LOG = FLAG = SETTINGS = STATUS = ""
KEYS_INT = ("KEEP_IN_SILO", "SELL_QTY", "VISITOR_MIN_COINS", "DRAG_SPEED", "PROBE_EVERY")
KEYS_BOOL = ("VISITOR_DEALS", "RESTART_ON_START", "DEBUG_SHOTS", "PLACE_ADVERT", "MAKE_BREAD")
DEFAULTS = {"KEEP_IN_SILO": 18, "SELL_QTY": 10, "VISITOR_MIN_COINS": 50, "DRAG_SPEED": 1150, "PROBE_EVERY": 10,
            "VISITOR_DEALS": True, "RESTART_ON_START": True, "DEBUG_SHOTS": True, "PLACE_ADVERT": True, "MAKE_BREAD": True}

state = {"want": False, "thread": None, "srv": None}
lock = threading.Lock()


def _bridge():
    from java import jclass
    return jclass("com.rt.haydaybot.Bridge")


def plog(msg):
    try:
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(time.strftime("%H:%M:%S") + " [app] " + msg + "\n")
    except Exception:
        pass


def bot_running():
    try:
        c = socket.create_connection(("127.0.0.1", BOT_LOCK_PORT), timeout=0.4)
        c.close()
        return True
    except OSError:
        return False


def supervisor():
    """Keeps the bot service alive while Start is on (like the guard on the PC)."""
    fails = 0
    while state["want"]:
        if os.path.exists(FLAG):                 # stopped from the notification
            state["want"] = False
            break
        t0 = time.time()
        try:
            _bridge().startBot()
        except Exception as e:
            plog("could not start the bot service: %r" % (e,))
            state["want"] = False
            break
        for _ in range(40):                      # give it time to come up
            if bot_running() or not state["want"]:
                break
            time.sleep(1)
        while state["want"] and bot_running() and not os.path.exists(FLAG):
            time.sleep(1)
        if not state["want"] or os.path.exists(FLAG):
            continue
        fails = fails + 1 if time.time() - t0 < 90 else 0
        wait = min(60, 5 * (fails + 1))
        plog("bot stopped by itself - restarting in %d s" % wait)
        for _ in range(wait):
            if not state["want"]:
                break
            time.sleep(1)


def start_bot():
    with lock:
        if state["want"] or bot_running():
            return "already running"
        try:
            os.remove(FLAG)
        except OSError:
            pass
        state["want"] = True
        plog("START pressed - starting the bot")
        state["thread"] = threading.Thread(target=supervisor, daemon=True)
        state["thread"].start()
        return "started"


def stop_bot():
    with lock:
        state["want"] = False
        try:
            open(FLAG, "w").write("stop")
        except Exception:
            pass
        plog("STOP pressed - stopping the bot")
    for _ in range(16):
        if not bot_running():
            break
        time.sleep(0.5)
    try:
        _bridge().killBot()
    except Exception:
        pass
    try:
        os.remove(FLAG)
    except OSError:
        pass
    return "stopped"


def read_settings():
    out = dict(DEFAULTS)
    try:
        for line in open(SETTINGS, encoding="utf-8"):
            line = line.split("#", 1)[0].strip()
            if "=" not in line:
                continue
            k, v = [x.strip() for x in line.split("=", 1)]
            if k in KEYS_INT:
                out[k] = int(float(v))
            elif k in KEYS_BOOL:
                out[k] = v.lower() in ("on", "true", "1", "yes")
    except Exception:
        pass
    return out


def write_settings(d):
    lines = ["# HayDay Bot settings (written by the control panel)"]
    for k in KEYS_INT:
        if k in d:
            lines.append("%s = %d" % (k, int(d[k])))
    for k in KEYS_BOOL:
        if k in d:
            lines.append("%s = %s" % (k, "on" if d[k] else "off"))
    tmp = SETTINGS + ".tmp"
    open(tmp, "w", encoding="utf-8").write("\n".join(lines) + "\n")
    os.replace(tmp, SETTINGS)


def tail(path, n=150, maxbytes=60000):
    try:
        with open(path, "rb") as f:
            f.seek(0, 2)
            size = f.tell()
            f.seek(max(0, size - maxbytes))
            data = f.read().decode("utf-8", "replace")
        return data.splitlines()[-n:]
    except Exception:
        return []


def stats():
    out = {}
    try:
        for line in open(STATUS, encoding="utf-8"):
            parts = line.split(None, 1)
            if len(parts) == 2 and parts[0] in ("harvests", "sowings", "crates_listed", "adverts", "problems"):
                out[parts[0]] = parts[1].strip()
    except Exception:
        pass
    return out


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, body, ctype="application/json"):
        if not isinstance(body, bytes):
            body = json.dumps(body).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype + "; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _local(self):
        host = (self.headers.get("Host") or "").split(":")[0]
        origin = self.headers.get("Origin")
        ok_origin = origin is None or origin in ("http://127.0.0.1:%d" % PORT, "http://localhost:%d" % PORT)
        return host in ("127.0.0.1", "localhost") and ok_origin

    def do_GET(self):
        if not self._local():
            return self._send(403, {"error": "local only"})
        path = self.path.split("?")[0]
        if path in ("/", "/index.html"):
            try:
                return self._send(200, open(os.path.join(RES, "ui.html"), "rb").read(), "text/html")
            except Exception:
                return self._send(500, b"ui.html missing", "text/plain")
        if path == "/api/status":
            return self._send(200, {"running": bot_running(), "wanted": state["want"], "stats": stats()})
        if path == "/api/log":
            return self._send(200, {"lines": tail(LOG)})
        if path == "/api/settings":
            return self._send(200, read_settings())
        self._send(404, {"error": "not found"})

    def do_POST(self):
        if not self._local():
            return self._send(403, {"error": "local only"})
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if 0 < n < 100000 else b""
        path = self.path.split("?")[0]
        if path == "/api/start":
            return self._send(200, {"result": start_bot()})
        if path == "/api/stop":
            return self._send(200, {"result": stop_bot()})
        if path == "/api/settings":
            try:
                write_settings(json.loads(raw.decode("utf-8")))
                return self._send(200, {"result": "saved"})
            except Exception as e:
                return self._send(400, {"error": repr(e)})
        if path == "/api/quit":
            stop_bot()
            return self._send(200, {"result": "stopped"})
        self._send(404, {"error": "not found"})


def status_line():
    """One short line for the floating menu: Running/Stopped + what the bot said last."""
    run = bot_running()
    last = ""
    for line in reversed(tail(LOG, 12)):
        if "] " in line:
            last = line.split("] ", 1)[1].strip()
            break
    head = "Running" if run else ("Starting..." if state["want"] else "Stopped")
    return head + ("  -  " + last[:70] if last and (run or state["want"]) else "")


def is_running():
    return bool(bot_running() or state["want"])


def start(home):
    """Called once from the app's main screen. Returns the URL the WebView should show."""
    global BASE, RES, LOG, FLAG, SETTINGS, STATUS
    BASE = RES = home
    LOG = os.path.join(BASE, "bot_log.txt")
    FLAG = os.path.join(BASE, "stop.flag")
    SETTINGS = os.path.join(BASE, "settings.txt")
    STATUS = os.path.join(BASE, "debug", "status.txt")
    url = "http://127.0.0.1:%d/" % PORT
    if state["srv"] is None:
        try:
            state["srv"] = ThreadingHTTPServer(("127.0.0.1", PORT), H)
            threading.Thread(target=state["srv"].serve_forever, daemon=True).start()
            plog("app opened - control panel ready")
        except OSError:
            pass
    return url

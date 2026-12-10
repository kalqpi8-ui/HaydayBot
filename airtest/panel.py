# HayDay Bot control panel - Developer: RT
# Serves the colourful UI at http://127.0.0.1:8765 : Start / Stop the bot, live log, settings.
# Only listens on this PC (127.0.0.1).
import os, sys, json, time, socket, threading, subprocess, webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = 8765
BOT_LOCK_PORT = 47653          # the bot holds this port while it runs
FROZEN = getattr(sys, "frozen", False)
BASE = os.path.dirname(sys.executable) if FROZEN else os.path.dirname(os.path.abspath(__file__))
RES = getattr(sys, "_MEIPASS", BASE) if FROZEN else BASE
NOWIN = 0x08000000 if os.name == "nt" else 0
LOG = os.path.join(BASE, "bot_log.txt")
FLAG = os.path.join(BASE, "stop.flag")
SETTINGS = os.path.join(BASE, "settings.txt")
STATUS = os.path.join(BASE, "debug", "status.txt")
KEYS_INT = ("KEEP_IN_SILO", "SELL_QTY", "VISITOR_MIN_COINS", "DRAG_SPEED", "PROBE_EVERY")
KEYS_BOOL = ("VISITOR_DEALS", "RESTART_ON_START", "DEBUG_SHOTS", "PLACE_ADVERT", "MAKE_BREAD")
DEFAULTS = {"KEEP_IN_SILO": 18, "SELL_QTY": 10, "VISITOR_MIN_COINS": 50, "DRAG_SPEED": 1150, "PROBE_EVERY": 10,
            "VISITOR_DEALS": True, "RESTART_ON_START": True, "DEBUG_SHOTS": True, "PLACE_ADVERT": True, "MAKE_BREAD": True}

state = {"proc": None, "want": False, "thread": None}
lock = threading.Lock()


def plog(msg):
    try:
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(time.strftime("%H:%M:%S") + " [panel] " + msg + "\n")
    except Exception:
        pass


def find_adb():
    cfg = os.path.join(BASE, "adb_path.txt")
    cands = []
    if os.path.exists(cfg):
        cands.append(open(cfg, encoding="utf-8").read().strip().strip('"'))
    cands += [r"C:\LDPlayer\LDPlayer9\adb.exe", r"C:\LDPlayer\LDPlayer64\adb.exe", r"D:\LDPlayer\LDPlayer9\adb.exe",
              r"C:\Program Files\LDPlayer\LDPlayer9\adb.exe", r"C:\Program Files (x86)\LDPlayer\LDPlayer9\adb.exe"]
    for c in cands:
        if c and os.path.exists(c):
            return c
    return "adb"


def bot_running():
    """True while any bot on this PC holds the single-instance port."""
    try:
        c = socket.create_connection(("127.0.0.1", BOT_LOCK_PORT), timeout=0.4)
        c.close()
        return True
    except OSError:
        return False


def bot_cmd():
    if FROZEN:
        return [sys.executable, "--bot"]
    py = sys.executable.replace("pythonw.exe", "python.exe")
    return [py if os.path.exists(py) else sys.executable, "-u", os.path.join(BASE, "hayday_bot.air", "hayday_bot.py")]


def supervisor():
    fails = 0
    while state["want"]:
        t0 = time.time()
        try:
            con = open(os.path.join(BASE, "bot_console.txt"), "w", encoding="utf-8", errors="replace")
            p = subprocess.Popen(bot_cmd(), cwd=BASE, stdout=con, stderr=con, creationflags=NOWIN)
        except Exception as e:
            plog("could not start the bot: %r" % e)
            state["want"] = False
            break
        state["proc"] = p
        while p.poll() is None and state["want"]:
            time.sleep(1)
        if not state["want"]:
            try:
                p.kill()
            except Exception:
                pass
            break
        fails = fails + 1 if time.time() - t0 < 60 else 0
        wait = 3 if p.returncode == 5 else min(60, 5 * (fails + 1))
        plog("bot stopped (exit code %s) - restarting in %d s" % (p.returncode, wait))
        for _ in range(wait):
            if not state["want"]:
                break
            time.sleep(1)
    state["proc"] = None


def start_bot():
    with lock:
        if state["want"] or bot_running():
            return "already running"
        try:
            os.remove(FLAG)
        except OSError:
            pass
        try:
            subprocess.run([find_adb(), "connect", "127.0.0.1:5555"], timeout=15, creationflags=NOWIN,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except Exception:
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
            open(FLAG, "w").write("stop")          # a bot started another way (run_bot.bat) stops on this too
        except Exception:
            pass
        plog("STOP pressed - stopping the bot")
    for _ in range(12):
        if not bot_running():
            break
        time.sleep(0.5)
    p = state.get("proc")
    if p:
        try:
            p.kill()
        except Exception:
            pass
    if state["want"] is False and not bot_running():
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
            self._send(200, {"result": "bye"})
            threading.Thread(target=lambda: (time.sleep(0.5), os._exit(0)), daemon=True).start()
            return
        self._send(404, {"error": "not found"})


def open_app_window(url):
    """Show the UI in its own window. 1) native window (pywebview)  2) Edge/Chrome app window  3) browser."""
    try:
        import webview
        webview.create_window("HayDay Bot  -  Developer: RT", url, width=640, height=940, min_size=(480, 600))
        plog("app window opened")
        webview.start()                      # returns when the window is closed
        return "closed"
    except Exception as e:
        plog("native window not available (%r) - using app-mode browser window" % (e,))
    for exe in (r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
                r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
                r"C:\Program Files\Google\Chrome\Application\chrome.exe",
                r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe"):
        if os.path.exists(exe):
            try:
                subprocess.Popen([exe, "--app=" + url, "--window-size=640,940"])
                return "detached"
            except Exception:
                pass
    webbrowser.open(url)
    return "detached"


def main():
    url = "http://127.0.0.1:%d/" % PORT
    try:
        srv = ThreadingHTTPServer(("127.0.0.1", PORT), H)
    except OSError:
        webbrowser.open(url)            # the app is already running: just show it
        return
    plog("control panel ready at " + url)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    if "--autostart" in sys.argv:
        start_bot()
    if "--no-browser" in sys.argv:
        while True:
            time.sleep(3600)
    if open_app_window(url) == "closed":
        plog("app window closed - stopping the bot and exiting")
        stop_bot()
        os._exit(0)
    while True:                          # browser-window mode: keep serving until Quit / stop_bot.bat
        time.sleep(3600)


if __name__ == "__main__":
    main()

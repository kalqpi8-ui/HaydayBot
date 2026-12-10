# Stand-in for the few Airtest calls the bot uses, for running INSIDE the emulator (Android app).
# On the PC the real Airtest talks to the emulator over adb; here the same things are done with root:
#   screenshot  -> `su -c screencap`
#   shell       -> `su -c <command>`
# The bot's own code (hayday_bot.py) is the same file as on the PC.
import os, struct, subprocess, time, threading, queue
import numpy as np
import cv2


def sleep(t):
    time.sleep(t)


def auto_setup(*a, **k):
    pass


class RootShell(object):
    """ONE root shell kept open for the whole run. Every `su` start makes the emulator's Superuser
    app pop up its "granted" message, so screenshots and commands must not start a new one each time."""

    def __init__(self):
        self.p = None
        self.lock = threading.RLock()
        self.q = None
        self.n = 0

    def _open(self):
        self.close()
        self.p = subprocess.Popen(["su"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        self.q = queue.Queue()

        def rd(p=self.p, q=self.q):
            try:
                for line in p.stdout:
                    q.put(line)
            except Exception:
                pass
            q.put(None)
        threading.Thread(target=rd, daemon=True).start()

    def close(self):
        try:
            if self.p:
                self.p.kill()
        except Exception:
            pass
        self.p = None

    def run(self, cmd, timeout=25):
        """Run one command line, return its text output."""
        with self.lock:
            for attempt in range(2):
                try:
                    if self.p is None or self.p.poll() is not None:
                        self._open()
                    self.n += 1
                    mark = "__HD_END_%d__" % self.n
                    self.p.stdin.write(("%s\necho %s\n" % (cmd, mark)).encode("utf-8"))
                    self.p.stdin.flush()
                    out = []
                    end = time.time() + timeout
                    while True:
                        line = self.q.get(timeout=max(0.1, end - time.time()))
                        if line is None:
                            raise RuntimeError("root shell closed")
                        t = line.decode("utf-8", "replace")
                        if mark in t:
                            return "".join(out)
                        out.append(t)
                except Exception:
                    self.close()
                    if attempt:
                        raise
        return ""


_ROOT = RootShell()


def _su(cmd, timeout=25, text=True):
    if text:
        return _ROOT.run(cmd, timeout)
    p = subprocess.run(["su", "-c", cmd], stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    return p.stdout


class _Adb(object):
    def raw_shell(self, cmd, ensure_unicode=True):
        return _su(cmd, text=bool(ensure_unicode))


class SuDevice(object):
    serialno = "local"

    def __init__(self):
        self.adb = _Adb()
        self._res = None

    def shell(self, cmd):
        return _su(cmd)

    def snapshot(self, *a, **k):
        # raw RGBA written to a file by the open root shell: no new `su`, no PNG packing/unpacking
        f = os.path.join(os.environ.get("HDBOT_HOME", "/data/local/tmp"), "cap.raw")
        _su("screencap > '%s' ; chmod 644 '%s'" % (f, f))
        try:
            raw = open(f, "rb").read()
        except OSError:
            raw = b""
        if len(raw) > 16:
            w, h = struct.unpack("<II", raw[:8])
            if 0 < w <= 4096 and 0 < h <= 4096 and len(raw) >= w * h * 4:
                off = len(raw) - w * h * 4
                img = np.frombuffer(raw, np.uint8, count=w * h * 4, offset=off).reshape(h, w, 4)
                self._res = (w, h)
                return cv2.cvtColor(img, cv2.COLOR_RGBA2BGR)
        raise RuntimeError("no screenshot (is root allowed for this app?)")

    def get_current_resolution(self):
        if not self._res:
            self.snapshot()
        return self._res


class G(object):
    DEVICE = None


def connect_device(uri=None):
    who = _su("id")
    if "uid=0" not in who:
        raise RuntimeError("root is not available - turn on LDPlayer Settings > Other > Root permission "
                           "and allow the Superuser prompt")
    home = os.environ.get("HDBOT_HOME", "")
    jar = os.path.join(home, "maxpresent.jar")
    if os.path.exists(jar):                            # touch server (same one Airtest uses)
        _su("cp '%s' /data/local/tmp/maxpresent.jar && chmod 644 /data/local/tmp/maxpresent.jar" % jar)
    G.DEVICE = SuDevice()
    return G.DEVICE

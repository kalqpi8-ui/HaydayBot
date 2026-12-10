# Stand-in for the few Airtest calls the bot uses, for running INSIDE the emulator (Android app).
# On the PC the real Airtest talks to the emulator over adb; here the same things are done with root:
#   screenshot  -> `su -c screencap`
#   shell       -> `su -c <command>`
# The bot's own code (hayday_bot.py) is the same file as on the PC.
import os, struct, subprocess, time
import numpy as np
import cv2


def sleep(t):
    time.sleep(t)


def auto_setup(*a, **k):
    pass


def _su(cmd, timeout=25, text=True):
    p = subprocess.run(["su", "-c", cmd], stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    return p.stdout.decode("utf-8", "replace") if text else p.stdout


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
        raw = _su("screencap", text=False)             # raw RGBA: no PNG packing/unpacking
        if len(raw) > 16:
            w, h = struct.unpack("<II", raw[:8])
            if 0 < w <= 4096 and 0 < h <= 4096 and len(raw) >= w * h * 4:
                off = len(raw) - w * h * 4
                img = np.frombuffer(raw, np.uint8, count=w * h * 4, offset=off).reshape(h, w, 4)
                self._res = (w, h)
                return cv2.cvtColor(img, cv2.COLOR_RGBA2BGR)
        png = _su("screencap -p", text=False)
        img = cv2.imdecode(np.frombuffer(png, np.uint8), cv2.IMREAD_COLOR)
        if img is None:
            raise RuntimeError("no screenshot (is root allowed for this app?)")
        self._res = (img.shape[1], img.shape[0])
        return img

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

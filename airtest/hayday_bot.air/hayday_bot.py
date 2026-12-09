# -*- encoding=utf8 -*-
"""
Hay Day wheat bot  -  Airtest edition  (v2.0)
Runs on the PC in AirtestIDE (or plain Python with `pip install airtest`)
and drives LDPlayer over adb.  It sees the game through screenshots,
finds objects with image templates (tpl/ folder) and colour masks, and
only ever taps things it has positively recognised.

Loop:  zoom out -> harvest all ripe wheat -> replant every empty field
       -> sell wheat at 1 coin (+ free advert) when there is spare stock
          or the silo is full.  Never taps diamond / speed-up / "+" buttons.
"""
__author__ = "FarmBot"
VERSION = "4.5"

import os, sys, time, json, random, faulthandler
if sys.stdout is None or sys.stderr is None:       # started with pythonw (no window): write output to a file
    _con = open(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "bot_console.txt"),
                "w", buffering=1, encoding="utf-8", errors="replace")
    sys.stdout = sys.stderr = _con
import numpy as np
import cv2
from airtest.core.api import auto_setup, connect_device, G, sleep

# ----------------------------------------------------------------- settings
DEVICE        = "Android:///127.0.0.1:5555?touch_method=MAXTOUCH"   # LDPlayer 9
KEEP_IN_SILO  = 10       # never sell below this many wheat
SELL_QTY      = 10       # wheat per crate
START_WHEAT   = 30       # rough wheat count when the bot starts (it tracks from here)
LOOP_PAUSE    = 1.0      # seconds between cycles when nothing to do
VISITOR_DEALS = True      # give visitors what they ask for when you have it and they pay enough
VISITOR_MIN_COINS = 50    # ...at least this many coins
RESTART_ON_START = True   # restart Hay Day every time the bot starts
STUCK_MINUTES = 6         # restart Hay Day if nothing was harvested/planted/sold for this long
HAYDAY_PKG    = "com.supercell.hayday"
DEBUG_SHOTS   = True     # save shop-step screenshots to ../log_shots

HERE = os.path.dirname(os.path.abspath(__file__))
TPL_DIR = os.path.join(HERE, "tpl")
STATE_FILE = os.path.join(HERE, "state.json")

auto_setup(__file__)
ADB_EXE = r"C:\LDPlayer\LDPlayer9\adb.exe"
open(os.path.join(os.path.dirname(HERE), "bot.pid"), "w").write(str(os.getpid()))
try:
    connect_device(DEVICE)
except Exception:
    connect_device("Android:///emulator-5554?touch_method=MAXTOUCH")
dev = G.DEVICE


LOG_FILE = os.path.join(os.path.dirname(HERE), "bot_log.txt")
SHOT_DIR = os.path.join(os.path.dirname(HERE), "log_shots")


def log(*a):
    line = " ".join([time.strftime("%H:%M:%S"), "[HayDay v%s]" % VERSION] + [str(x) for x in a])
    try:
        print(line, flush=True)
    except Exception:
        pass
    try:
        with open(LOG_FILE, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except Exception:
        pass


def dbg(scr, tag):
    if not DEBUG_SHOTS:
        return
    try:
        os.makedirs(SHOT_DIR, exist_ok=True)
        cv2.imwrite(os.path.join(SHOT_DIR, time.strftime("%H%M%S_") + tag + ".jpg"), scr.img,
                    [cv2.IMWRITE_JPEG_QUALITY, 80])
        files = sorted(os.listdir(SHOT_DIR))
        for f in files[:-60]:
            os.remove(os.path.join(SHOT_DIR, f))
    except Exception:
        pass


# ----------------------------------------------------------------- vision
_tpl_cache = {}


def tpl(name, scale):
    key = (name, round(scale, 3))
    if key not in _tpl_cache:
        im = cv2.imread(os.path.join(TPL_DIR, name + ".png"))
        if scale != 1.0:
            im = cv2.resize(im, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
        _tpl_cache[key] = im
    return _tpl_cache[key]


_cap = {"adb": False}


def _adb_screencap():
    raw = dev.adb.raw_shell("screencap -p", ensure_unicode=False)
    return cv2.imdecode(np.frombuffer(raw, np.uint8), cv2.IMREAD_COLOR)


def grab():
    """Screenshot with a time limit; if the fast method hangs, use plain adb screencap
    for a minute and then try the fast one again."""
    if _cap["adb"] and time.time() - _cap.get("since", 0) > 60:
        _cap["adb"] = False
    if not _cap["adb"]:
        import concurrent.futures as cf
        ex = cf.ThreadPoolExecutor(1)
        fut = ex.submit(dev.snapshot)
        try:
            img = fut.result(timeout=8)
            ex.shutdown(wait=False)
            if img is not None and img.shape[1] > img.shape[0]:
                return img
        except Exception:
            ex.shutdown(wait=False)
        log("fast screenshot failed - using adb screencap for a minute")
        _cap["adb"] = True
        _cap["since"] = time.time()
    for _ in range(3):
        img = _adb_screencap()
        if img is not None:
            if img.shape[0] > img.shape[1]:          # portrait buffer -> rotate to landscape
                img = cv2.rotate(img, cv2.ROTATE_90_COUNTERCLOCKWISE)
            return img
        sleep(1)
    raise RuntimeError("no screenshot from the emulator")


class Screen:
    """One screenshot plus helpers. Coordinates are device pixels."""

    def __init__(self, img=None):
        self.img = img if img is not None else grab()
        self.h, self.w = self.img.shape[:2]
        self.s = self.w / 960.0          # templates were cut at 960x540
        self.mf = 0.5 if self.w >= 900 else 1.0          # match on half size only for big screens
        self.small = cv2.resize(self.img, None, fx=self.mf, fy=self.mf, interpolation=cv2.INTER_AREA) if self.mf != 1.0 else self.img
        self._memo = {}

    def P(self, fx, fy):                 # fraction -> pixel
        return int(fx * self.w), int(fy * self.h)

    def find_all(self, name, thr=0.80, region=None, scales=(1.0, 0.85, 1.15, 0.72)):
        """Return [(cx, cy, score, (x1,y1,x2,y2))] best first, non-overlapping.
        Matching runs on a half-size image for speed."""
        if self.w < 900:
            thr = thr - 0.12          # small screens: blurrier images, lower scores
        key = (name, thr, tuple(region) if region else None)
        if key in self._memo:
            return self._memo[key]
        img = self.small
        ox = oy = 0
        if region:
            x1, y1, x2, y2 = [max(0, int(int(v) * self.mf)) for v in region]
            img = img[y1:y2, x1:x2]
            ox, oy = x1, y1
        hits = []
        for sc in scales:
            t = tpl(name, self.s * sc * self.mf)
            th, tw = t.shape[:2]
            if th < 6 or tw < 6 or th >= img.shape[0] or tw >= img.shape[1]:
                continue
            res = cv2.matchTemplate(img, t, cv2.TM_CCOEFF_NORMED)
            ys, xs = np.where(res >= thr)
            for y, x in zip(ys, xs):
                k = 1.0 / self.mf
                hits.append((float(res[y, x]), int((x + ox) * k), int((y + oy) * k), int(tw * k), int(th * k)))
            if hits and max(h[0] for h in hits) > 0.93:
                break                         # good enough, skip other scales
        hits.sort(reverse=True)
        out = []
        for sc, x, y, tw, th in hits:
            cx, cy = x + tw // 2, y + th // 2
            if all(abs(cx - o[0]) > tw * 0.6 or abs(cy - o[1]) > th * 0.6 for o in out):
                out.append((cx, cy, sc, (x, y, x + tw, y + th)))
        self._memo[key] = out
        return out

    def find(self, name, thr=0.80, region=None, **kw):
        r = self.find_all(name, thr, region, **kw)
        return r[0] if r else None

    # --- colour masks (HSV-free, measured RGB rules from the FarmBot work)
    def _rgb(self):
        b, g, r = [self.img[:, :, i].astype(np.int16) for i in range(3)]
        return r, g, b

    def play_area(self):
        """Where fields can be: not the HUD, not the shop, not any button."""
        if "play" in self._memo:
            return self._memo["play"]
        m = np.zeros((self.h, self.w), np.uint8)
        x1, y1, x2, y2 = self.P(0.08, 0.12) + self.P(0.90, 0.86)
        m[y1:y2, x1:x2] = 1
        boxes = [h[3] for h in self.find_all("shop_stall", 0.70)]
        boxes += [b[:4] for b in self.danger_boxes()]
        for n in ("sickle", "sickle2"):
            boxes += [h[3] for h in self.find_all(n, 0.75)]
        for bx in boxes:
            a, b, c, d = [int(v) for v in bx]
            m[max(0, b - 10):d + 10, max(0, a - 10):c + 10] = 0
        self._memo["play"] = m
        return m

    def _raw_ripe(self):
        r, g, b = self._rgb()
        m = ((r > 225) & (g > 190) & (g < 240) & (b < 80) & (r - g > 10)).astype(np.uint8)
        return m * self.play_area()

    def _raw_soil(self):
        r, g, b = self._rgb()
        m = ((r >= 135) & (r <= 175) & (g >= 60) & (g <= 92) & (b >= 18) & (b <= 52)).astype(np.uint8)
        # field soil has furrows (striped texture); dirt paths are smooth
        gray = cv2.cvtColor(self.img, cv2.COLOR_BGR2GRAY).astype(np.float32)
        k = max(5, int(9 * self.s)) | 1
        mu = cv2.blur(gray, (k, k))
        sd = np.sqrt(np.maximum(cv2.blur(gray * gray, (k, k)) - mu * mu, 0))
        m[sd < 10] = 0
        return m * self.play_area()

    def _raw_grow(self):
        r, g, b = self._rgb()
        m = ((np.abs(r - g) < 15) & (g > 90) & (g < 200) & (b < 80))          # young sprouts
        m |= (r > 118) & (g > r) & (g - r < 45) & (b < 60)                      # tall green wheat
        return m.astype(np.uint8) * self.play_area()

    def farm(self):
        """The wheat-field area: biggest patch of soil + crops. Stray dirt or
        yellow things elsewhere on the farm are ignored."""
        if "farm" in self._memo:
            return self._memo["farm"]
        k = max(5, int(17 * self.s))
        core = cv2.morphologyEx(self._raw_soil() | self._raw_ripe() | self._raw_grow(), cv2.MORPH_CLOSE, np.ones((k, k), np.uint8))
        n, lab, st, _ = cv2.connectedComponentsWithStats(core, 8)
        m = np.zeros_like(core)
        if n > 1:
            i = 1 + int(np.argmax(st[1:, cv2.CC_STAT_AREA]))
            big = st[i, cv2.CC_STAT_AREA]
            for j in range(1, n):                 # keep the biggest patch and any other real field patch
                if st[j, cv2.CC_STAT_AREA] >= max(big * 0.2, 800 * self.s * self.s):
                    m[lab == j] = 1
            m = cv2.dilate(m, np.ones((k, k), np.uint8))
        self._memo["farm"] = m
        return m

    def ripe_mask(self):
        return self._raw_ripe() * self.farm()

    def soil_mask(self):
        return self._raw_soil() * self.farm()

    def blobs(self, mask, min_area):
        k = np.ones((5, 5), np.uint8)
        mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, k)
        n, lab, stats, cent = cv2.connectedComponentsWithStats(mask, 8)
        out = []
        for i in range(1, n):
            if stats[i, cv2.CC_STAT_AREA] >= min_area * self.s * self.s:
                out.append((stats[i], cent[i], lab == i))
        return out

    def danger_boxes(self):
        """Boxes we must never tap: diamond buttons, speed-ups, '+' (buy) buttons."""
        boxes = []
        for n, thr in (("diamond_btn", 0.78), ("speedup", 0.80), ("plus", 0.82), ("clear_sale", 0.78),
                       ("ad_pill", 0.74), ("ad_pill2", 0.74)):
            for h in self.find_all(n, thr):
                x1, y1, x2, y2 = h[3]
                pad = int(8 * self.s)
                boxes.append((x1 - pad, y1 - pad, x2 + pad, y2 + pad, n))
        return boxes


def shot():
    return Screen()


_fg = {"t": 0, "ok": False}


def hayday_in_front():
    """True only when Hay Day is the app on screen (checked at most every 2 s)."""
    if time.time() - _fg["t"] > 2:
        try:
            out = dev.shell("dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'") or ""
            if HAYDAY_PKG in out:
                _fg["ok"] = True
            else:
                out2 = dev.shell("dumpsys activity activities | grep -E 'mResumedActivity|ResumedActivity'") or ""
                _fg["ok"] = HAYDAY_PKG in out2
                if not _fg["ok"] and time.time() - _fg.get("logged", 0) > 30:
                    _fg["logged"] = time.time()
                    log("front app check:", (out.strip() + " | " + out2.strip())[:200])
        except Exception:
            _fg["ok"] = False
        _fg["t"] = time.time()
    return _fg["ok"]


def safe_touch(x, y, scr=None, why=""):
    if not hayday_in_front():
        log("Hay Day is not in front - tap refused (%s)" % why)
        return False
    scr = scr or shot()
    for x1, y1, x2, y2, n in scr.danger_boxes():
        if x1 <= x <= x2 and y1 <= y <= y2:
            log("BLOCKED tap at", (x, y), "- on", n, why)
            return False
    dev.touch((int(x), int(y)))
    return True


DRAG_SPEED = 850       # pixels per second while dragging the sickle / seed (finger stays down)


def drag_path(points, dur_per_pt=None):
    """Press, hold a moment so the game picks up the tool, then move the finger
    through every point at DRAG_SPEED and release. One continuous drag."""
    if not hayday_in_front():
        log("Hay Day is not in front - drag refused")
        return
    pts = [(float(x), float(y)) for x, y in points]
    if len(pts) < 2:
        return
    try:
        from airtest.core.android.touch_methods.base_touch import DownEvent, MoveEvent, UpEvent, SleepEvent
        tp = dev.touch_proxy
        tr = getattr(tp, "ori_transformer", None) or (lambda xy: xy)
        step_px = 14.0
        dt = step_px / DRAG_SPEED
        ev = [DownEvent(tr(pts[0])), SleepEvent(0.18)]
        for (x0, y0), (x1, y1) in zip(pts, pts[1:]):
            d = max(1.0, ((x1 - x0) ** 2 + (y1 - y0) ** 2) ** 0.5)
            n = max(1, int(d / step_px))
            for i in range(1, n + 1):
                ev.append(MoveEvent(tr((x0 + (x1 - x0) * i / n, y0 + (y1 - y0) * i / n))))
                ev.append(SleepEvent(dt))
        ev += [SleepEvent(0.05), UpEvent()]
        tp.perform(ev, interval=0)
    except Exception as e:
        log("fast drag failed (%s) - using swipe_along" % e)
        # swipe_along uses its duration PER SEGMENT, so keep it tiny
        dev.swipe_along([(int(x), int(y)) for x, y in pts], duration=0.02, steps=1)


def compress(path, tol=2.0):
    """Keep only the corners of a path (straight runs need no middle points)."""
    if len(path) < 3:
        return path
    out = [path[0]]
    for a, b, c in zip(path, path[1:], path[2:]):
        cross = (b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0])
        if abs(cross) > tol * 14:
            out.append(b)
    out.append(path[-1])
    return out


def zigzag(mask_list, scr, step=14):
    """Grid points over the given masks, bottom row first, alternating L/R."""
    m = np.zeros((scr.h, scr.w), bool)
    for mm in mask_list:
        m |= mm
    st = max(8, int(step * scr.s))
    rows = []
    for y in range(scr.h - 1, 0, -st):
        xs = [x for x in range(0, scr.w, st) if m[y, x]]
        if xs:
            rows.append((y, xs))
    pts = []
    for i, (y, xs) in enumerate(rows):
        pts += [(x, y) for x in (xs if i % 2 == 0 else xs[::-1])]
    return pts[:260]


# ----------------------------------------------------------------- reading numbers
_digits = None


def _digit_tpls():
    global _digits
    if _digits is None:
        _digits = {}
        for d in range(10):
            m = cv2.imread(os.path.join(TPL_DIR, "digits", "d%d.png" % d), 0)
            if m is not None:
                _digits[d] = (cv2.resize(m, (12, 20)) > 127).astype(np.float32), m.shape[1] / float(m.shape[0])
    return _digits


def read_number(img):
    """Read white, black-outlined game digits in an image crop. None if unsure."""
    b, g, r = [img[:, :, i].astype(np.int16) for i in range(3)]
    wh = ((r > 215) & (g > 215) & (b > 205)).astype(np.uint8)
    n, lab, st, _ = cv2.connectedComponentsWithStats(wh, 4)
    hs, ws = img.shape[:2]
    parts = []
    for i in range(1, n):
        x, y, w, h, a = st[i]
        if x == 0 or y == 0 or x + w >= ws or y + h >= hs:
            continue                                     # cut by the crop edge - not a digit
        if hs * 0.25 < h < hs * 0.85 and w < h * 1.1 and a > 15:
            parts.append((x, (lab[y:y + h, x:x + w] == i).astype(np.uint8)))
    if not parts:
        return None
    parts.sort(key=lambda t: t[0])
    tp = _digit_tpls()
    out = ""
    for x, m in parts:
        v = cv2.resize(m * 255, (12, 20)) > 127
        v = v.astype(np.float32)
        asp = m.shape[1] / float(m.shape[0])
        best, bs = None, -1
        for d, (t, ta) in tp.items():
            sc = 1 - np.abs(v - t).mean() - 0.5 * abs(asp - ta)
            if sc > bs:
                best, bs = d, sc
        if bs < 0.6:
            return None
        out += str(best)
    return int(out) if out and len(out) <= 3 else None


def sale_wheat_count(s):
    """Wheat count on the first item tile of the New Sale screen."""
    regions = []
    t = s.find("sale_wheat", 0.70)
    if t:                                                                # any layout: next to the wheat icon
        cx, cy = t[0], t[1]
        regions.append(tuple(int(v) for v in (cx - 40 * s.s, cy - 15 * s.s, cx + 62 * s.s, cy + 48 * s.s)))
    ti = s.find("sale_title", 0.70)
    if ti:                                                               # relative to the "Silo Storage" title
        cx, cy = ti[0] - 72 * s.s, ti[1] + 82 * s.s
        regions.append(tuple(int(v) for v in (cx - 40 * s.s, cy - 15 * s.s, cx + 62 * s.s, cy + 48 * s.s)))
    if abs(s.w / float(s.h) - 16 / 9.0) < 0.05:
        regions.append(tuple(int(v * s.s) for v in (215, 135, 310, 190)))  # 16:9 layout
    for x1, y1, x2, y2 in regions:
        n = read_number(s.img[max(0, y1):y2, max(0, x1):x2])
        if n is not None and n <= 999:
            return n
    return None


# ----------------------------------------------------------------- state
def load_state():
    try:
        st = json.load(open(STATE_FILE))
        st["wheat"] = min(150, st.get("wheat", 0))
        return st
    except Exception:
        return {"wheat": START_WHEAT, "silo_full": False}


state = load_state()


def save_state():
    json.dump(state, open(STATE_FILE, "w"))


# ----------------------------------------------------------------- popups
def visitor_deal(scr, v):
    """Accept a visitor's order when the 'Yes, here you go' button is active (you have the items)
    and the coin reward is at least VISITOR_MIN_COINS. Returns True if accepted."""
    k = scr.s
    cx, cy = v[0], v[1]
    x1, y1, x2, y2 = [int(t) for t in (cx + 170 * k, cy - 132 * k, cx + 240 * k, cy - 77 * k)]
    coins = read_number(scr.img[max(0, y1):y2, max(0, x1):x2])
    yx, yy = int(cx + 115 * k), int(cy + 66 * k)
    patch = scr.img[max(0, yy - int(12 * k)):yy + int(12 * k), max(0, yx - int(150 * k)):yx + int(150 * k)]
    patch = patch.reshape(-1, 3).astype(int)
    active = patch.size and (patch[:, 2].mean() - patch[:, 0].mean()) > 70      # orange = you have the items
    if active and coins is not None and coins >= VISITOR_MIN_COINS:
        log("visitor deal: %d coins - accepting ('Yes, here you go')" % coins)
        if safe_touch(yx, yy, scr, "visitor yes"):
            sleep(1.5)
            progress()
            return True
    else:
        log("visitor deal skipped (have items: %s, reward: %s coins)" % (bool(active), coins))
    return False


def close_popups(scr=None):
    """Close any window with a red X (Silo Full, event boards, barn...)."""
    for _ in range(4):
        scr = scr or shot()
        if scr.find("silo_full", 0.70):
            log("Silo Full popup -> will sell first")
            state["silo_full"] = True
            state["wheat"] = max(state.get("wheat", 0), 140)   # silo is full (~150) -> plenty to sell
            save_state()
        v = scr.find("visitor_wait", 0.80)
        if v:                                   # a visitor dialog is open
            if VISITOR_DEALS and visitor_deal(scr, v):
                scr = None
                continue
            log("visitor dialog - pressing 'Wait a moment'")
            dev.touch((int(v[0]), int(v[1])))   # known safe button (no selling, no diamonds)
            sleep(0.8)
            scr = None
            continue
        c = scr.find("continue_btn", 0.80)
        if c:                                   # Level Up and similar reward screens: "Continue" is safe
            log("'Continue' screen (level up / reward) - pressing Continue")
            dev.touch((int(c[0]), int(c[1])))
            sleep(1.5)
            scr = None
            continue
        x = scr.find("close_x", 0.78) or scr.find("shop_close", 0.78)
        if not x:
            return False if _ == 0 else True
        safe_touch(x[0], x[1], scr, "close")
        sleep(0.6)
        scr = None
    return True


# ----------------------------------------------------------------- reconnect after LDPlayer restart / resolution change
def reconnect():
    """LDPlayer was restarted (e.g. resolution changed): wait for it, connect again, check the screen."""
    global dev
    log("lost connection to LDPlayer - waiting for it to come back...")
    import subprocess
    while True:
        try:
            if os.path.exists(ADB_EXE):
                subprocess.run([ADB_EXE, "connect", "127.0.0.1:5555"], timeout=15,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                connect_device(DEVICE)
            except Exception:
                connect_device("Android:///emulator-5554?touch_method=MAXTOUCH")
            dev = G.DEVICE
            w, h = dev.get_current_resolution()
            w, h = max(w, h), min(w, h)
            log("connected again - screen %dx%d" % (w, h))
            if abs(w / float(h) - 16 / 9.0) > 0.03:
                log("WARNING: %dx%d is not 16:9 - please use 960x540, 1280x720, 1600x900 or 1920x1080" % (w, h))
            _fg["t"] = 0
            _cap["adb"] = False
            LAYOUT.clear()
            LAYOUT.update({"anchor": None, "t": 0})
            _tpl_cache.clear()
            return True
        except Exception as e:
            sleep(10)


def is_connection_error(e):
    t = repr(e).lower()
    return any(k in t for k in ("adb", "device", "connection", "socket", "broken pipe", "refused", "offline", "no screenshot"))


# ----------------------------------------------------------------- restart Hay Day
health = {"progress": time.time(), "fails": 0, "away_since": None}


def progress():
    health["progress"] = time.time()
    health["fails"] = 0


def failed():
    health["fails"] += 1


def farm_loaded(scr):
    """The farm screen is up when the blue level star (top left) and the gold coin counter (top right) show."""
    h, w = scr.h, scr.w
    a = scr.img[:int(h * 0.16), :int(w * 0.12)].reshape(-1, 3).astype(np.int16)
    blue = ((a[:, 0] > 190) & (a[:, 2] < 120) & (a[:, 1] > 90) & (a[:, 1] < 210)).mean()
    c = scr.img[:int(h * 0.12), int(w * 0.70):int(w * 0.92)].reshape(-1, 3).astype(np.int16)
    coin = ((c[:, 2] > 215) & (c[:, 1] > 180) & (c[:, 0] < 90)).mean()
    return blue > 0.04 and coin > 0.01


def notify(msg):
    """Show a message on the emulator (notification banner) and in the log."""
    log(msg)
    try:
        m = msg.replace('"', "'")
        dev.shell('cmd notification post -S bigtext -t "HayDay Bot" hdbot "%s"' % m)
    except Exception:
        pass


def launch_hayday():
    """Open Hay Day the way the app icon does."""
    try:
        act = (dev.shell("cmd package resolve-activity --brief %s | tail -n 1" % HAYDAY_PKG) or "").strip()
        if "/" in act:
            dev.shell("am start -n %s" % act)
        else:
            dev.shell("monkey -p %s -c android.intent.category.LAUNCHER 1" % HAYDAY_PKG)
        log("opening Hay Day", act if "/" in act else "(monkey)")
    except Exception as e:
        log("could not open Hay Day:", repr(e))


def restart_hayday(reason):
    """Close Hay Day completely and open it again (like swiping it away and tapping its icon)."""
    log("RESTARTING Hay Day - %s" % reason)
    try:
        dev.shell("am force-stop %s" % HAYDAY_PKG)
        sleep(2)
    except Exception as e:
        log("restart failed:", repr(e))
        return False
    launch_hayday()
    _fg["t"] = 0
    t0 = time.time()
    last_launch = time.time()
    front_since = None
    loaded = False
    while time.time() - t0 < 150:             # loading screen: touch nothing, just watch
        sleep(2)
        _fg["t"] = 0
        if not hayday_in_front():
            if time.time() - last_launch > 20:  # launcher still in front - open it again
                launch_hayday()
                last_launch = time.time()
            continue
        scr = shot()
        if farm_loaded(scr):
            loaded = True
            break
        if scr.find("close_x", 0.78):          # a news / reward window on top of the loaded farm
            loaded = True
            break
    if not loaded:
        log("farm did not finish loading in time - continuing carefully")
    notify("Farm loaded - bot starts in 5 seconds")
    for i in range(5, 0, -1):
        log("starting in %d..." % i)
        sleep(1)
    close_popups()                             # daily reward / news / achievement windows
    close_popups()
    LAYOUT.clear()
    LAYOUT.update({"anchor": None, "t": 0})
    zoom_out(force=True)
    health["progress"] = time.time()
    health["fails"] = 0
    health["away_since"] = None
    log("Hay Day is back - continuing")
    return True


def check_health():
    """Restart Hay Day when it has crashed, left the screen, or the bot is stuck."""
    if not hayday_in_front():
        _fg["t"] = 0
        if health["away_since"] is None:
            health["away_since"] = time.time()
        elif time.time() - health["away_since"] > 20:
            launch_hayday()                     # just bring it back first
            sleep(10)
            _fg["t"] = 0
            if not hayday_in_front():
                restart_hayday("Hay Day is not on screen")
            else:
                health["away_since"] = None
                zoom_out(force=True)
        return False
    health["away_since"] = None
    if time.time() - health["progress"] > STUCK_MINUTES * 60:
        restart_hayday("nothing worked for %d minutes" % STUCK_MINUTES)
    elif health["fails"] >= 6:
        restart_hayday("6 failed actions in a row")
    return True


# ----------------------------------------------------------------- zoom
def view_score(scr):
    shop = scr.find("shop_stall", 0.68)
    field = int(scr.ripe_mask().sum() + scr.soil_mask().sum())
    return (100000 if shop else 0) + min(field, 50000), shop is not None, field


def view_ok(scr):
    sc, shop, field = view_score(scr)
    return shop and field > 400 * scr.s * scr.s


def pan(dx, dy):
    """Drag the map. dx/dy are fractions of the screen (positive = drag right/down)."""
    if not hayday_in_front():
        return
    w, h = dev.get_current_resolution()
    a = (int(w * 0.5), int(h * 0.45))
    b = (int(w * (0.5 + dx)), int(h * (0.45 + dy)))
    dev.swipe(a, b, duration=0.35)
    sleep(0.6)


def fit_view(scr=None, tries=3):
    """Move the map so the roadside shop and every field sit in the middle of the screen."""
    for _ in range(tries):
        scr = scr or shot()
        shop = scr.find("shop_stall", 0.68)
        path = sweep(scr)                       # the wheat fields next to the puppet
        if shop is None or not path:
            return scr
        xs = [p[0] for p in path]
        ys = [p[1] for p in path]
        x1 = min(shop[3][0], min(xs)); x2 = max(shop[3][2], max(xs))
        y1 = min(shop[3][1], min(ys)); y2 = max(shop[3][3], max(ys))
        cx, cy = (x1 + x2) / 2.0, (y1 + y2) / 2.0
        dx = (scr.w * 0.50 - cx) / scr.w
        dy = (scr.h * 0.52 - cy) / scr.h
        if abs(dx) < 0.06 and abs(dy) < 0.06:
            return scr
        dx, dy = max(-0.3, min(0.3, dx)), max(-0.3, min(0.3, dy))
        log("centering shop + fields (move %+d%%, %+d%%)" % (dx * 100, dy * 100))
        pan(dx, dy)
        scr = None
    return shot()


def zoom_out(force=False):
    scr = shot()
    if view_ok(scr) and not force:
        return fit_view(scr)
    for i in range(3):
        if not hayday_in_front():
            return shot()
        log("zooming out (%d)" % (i + 1))
        try:
            dev.pinch(in_or_out="in", center=None, percent=0.6)
        except Exception as e:
            log("pinch not available (%s) - zoom out by hand once" % e)
            break
        sleep(0.8)
        scr = shot()
        if view_ok(scr) and not force:
            return fit_view(scr)
    if view_ok(scr):
        return fit_view(scr)
    # shop visible but fields cut off: move the shop to the left-middle, fields come into view
    for _ in range(2):
        shop = scr.find("shop_stall", 0.68)
        if not shop or view_ok(scr):
            break
        dx = (scr.w * 0.22 - shop[0]) / scr.w
        dy = (scr.h * 0.40 - shop[1]) / scr.h
        log("shop seen - moving it to the left so the fields show (%+d%%, %+d%%)" % (dx * 100, dy * 100))
        pan(max(-0.35, min(0.35, dx)), max(-0.35, min(0.35, dy)))
        scr = shot()
    if view_ok(scr):
        return fit_view(scr)
    # search for the farm by dragging the map around, keep moves that help
    best = view_score(scr)[0]
    moves = [(0, -0.30), (0.25, 0), (0.25, -0.25), (0, -0.30), (-0.25, 0),
             (0, 0.30), (0.25, 0), (-0.25, -0.25), (0, 0.30)]
    for dx, dy in moves:
        pan(dx, dy)
        scr = shot()
        if view_ok(scr):
            log("farm found after panning")
            return fit_view(scr)
        sc = view_score(scr)[0]
        if sc < best:
            pan(-dx, -dy)            # that made it worse - go back
        else:
            best = sc
    log("WARNING: could not see shop + fields together")
    return shot()


# ----------------------------------------------------------------- harvest
def harvest(scr):
    ripe = scr.blobs(scr.ripe_mask(), 350)
    if not ripe:
        return 0
    rm = scr.ripe_mask().astype(np.float32)
    k = max(9, int(21 * scr.s)) | 1
    dens = cv2.boxFilter(rm, -1, (k, k))
    y, x = np.unravel_index(np.argmax(dens), dens.shape)
    c = (int(x), int(y))
    if not safe_touch(c[0], c[1], scr, "ripe field"):
        return 0
    sleep(0.35)
    s2 = shot()
    sk = s2.find("sickle", 0.70) or s2.find("sickle2", 0.70)
    if not sk:
        failed()
        log("no sickle appeared")
        close_popups(s2)
        return 0
    masks = [b[2] for b in s2.blobs(s2.ripe_mask(), 350)]
    path = zigzag(masks, s2)
    # grab the sickle by its handle (upper-left part of the template)
    x1, y1, x2, y2 = sk[3]
    grab = (x1 + (x2 - x1) * 0.30, y1 + (y2 - y1) * 0.30)
    drag_path([grab] + path)
    n = len(ripe)
    state["wheat"] = min(150, state.get("wheat", 0) + 2 * max(1, len(path) // 6))
    save_state()
    log("harvested ~%d spots" % len(path))
    progress()
    sleep(0.5)
    s3 = shot()
    if s3.find("silo_full", 0.70):
        close_popups(s3)
        return -1
    return n


# ----------------------------------------------------------------- plant
def fill_ratio(blob):
    st = blob[0]
    if st[cv2.CC_STAT_AREA] > 2000:
        return 1.0
    return st[cv2.CC_STAT_AREA] / float(st[cv2.CC_STAT_WIDTH] * st[cv2.CC_STAT_HEIGHT] + 1)


def growing_mask(scr):
    return scr._raw_grow() * scr.farm()


def best_empty_spot(scr, avoid=()):
    """Point that is surrounded by bare soil only (no ripe / growing crop)."""
    soil = scr.soil_mask().astype(np.float32)
    k = max(9, int(15 * scr.s)) | 1
    dens = cv2.boxFilter(soil, -1, (k, k))
    busy = cv2.dilate(scr.ripe_mask() | growing_mask(scr), np.ones((9, 9), np.uint8))
    dens[busy > 0] = 0
    r = int(45 * scr.s)
    for ax, ay in avoid:                      # spots that did not open the seed menu
        dens[max(0, ay - r):ay + r, max(0, ax - r):ax + r] = 0
    y, x = np.unravel_index(np.argmax(dens), dens.shape)
    if dens[y, x] < 0.60:
        log("no clearly empty field (best %.2f)" % dens[y, x])
        dbg(scr, "plant_noempty")
        return None
    return int(x), int(y)


def plant(scr):
    empty = [b for b in scr.blobs(scr.soil_mask(), 500) if fill_ratio(b) > 0.30]
    if not empty:
        return 0
    seed = None
    tried = []
    for attempt in range(3):
        c = best_empty_spot(scr, tried)
        if c is None:
            return 0
        if not safe_touch(c[0], c[1], scr, "empty field"):
            return 0
        sleep(0.4)
        s2 = shot()
        # wheat seed: best match near the field we tapped (menu opens around it)
        near = 260 * s2.s
        for h in s2.find_all("seed_wheat", 0.60):
            if abs(h[0] - c[0]) < near and abs(h[1] - c[1]) < near:
                corn = s2.find("seed_corn", 0.60, region=h[3])
                if corn and corn[2] >= h[2]:
                    continue
                seed = h
                break
        if seed:
            break
        log("seed menu did not open at", c, "- trying another plot")
        dbg(s2, "plant_noseed")
        close_popups(s2)
        tried.append(c)
        scr = shot()
    if not seed:
        return 0
    # make sure we are not grabbing corn or a '+' button
    for x1, y1, x2, y2, n in s2.danger_boxes():
        if x1 <= seed[0] <= x2 and y1 <= seed[1] <= y2:
            log("wheat seed overlaps", n, "- skip")
            return 0
    masks = [b[2] for b in s2.blobs(s2.soil_mask(), 500) if fill_ratio(b) > 0.30]
    path = zigzag(masks, s2)
    drag_path([(seed[0], seed[1])] + path)
    used = max(1, len(path) // 6)
    state["wheat"] = max(0, state.get("wheat", 0) - used)
    save_state()
    log("planted ~%d spots" % len(path))
    progress()
    sleep(0.4)
    return len(empty)


# ----------------------------------------------------------------- field grid (v3)
LAYOUT = {"anchor": None, "lines": None, "t": 0}


def puppet_pos(scr):
    h = scr.find("puppet", 0.62)
    return (h[0], h[1]) if h else None


def field_mask(scr):
    """All field plots whatever their state (empty / growing / ripe)."""
    m = (scr._raw_soil() | scr._raw_ripe() | scr._raw_grow()) * scr.play_area()
    k = max(5, int(9 * scr.s))
    m = cv2.morphologyEx(m, cv2.MORPH_CLOSE, np.ones((k, k), np.uint8))     # fill the plots
    ko = max(7, int(15 * scr.s))
    return cv2.morphologyEx(m, cv2.MORPH_OPEN, np.ones((ko, ko), np.uint8))  # cut thin bridges (fences, road edges)


def learn_layout(scr, fm=None, pup=None):
    """Find the field blocks, their long axis (columns) and short axis (rows),
    and build one snake-shaped sweep that crosses every plot."""
    if fm is None:
        fm = field_mask(scr)
    n, lab, st, cen = cv2.connectedComponentsWithStats(fm, 8)
    if pup is None:
        pup = puppet_pos(scr)
    ref0 = np.array(pup if pup else (scr.w * 0.4, scr.h * 0.6), np.float32)
    big = [i for i in range(1, n) if st[i, cv2.CC_STAT_AREA] >= 1200 * scr.s * scr.s]
    if not big:
        return False
    # the field next to the puppet, plus any block touching it (fields are side by side);
    # chicken pens, paths etc. further away are left out
    dist_to = {}
    for i in big:
        ys, xs = np.where(lab == i)
        dist_to[i] = np.min(np.hypot(xs - ref0[0], ys - ref0[1]))
    close = [i for i in big if dist_to[i] < 260 * scr.s] or big
    main = max(close, key=lambda i: st[i, cv2.CC_STAT_AREA])   # the big field block near the puppet
    keep = [main]
    main_area = st[main, cv2.CC_STAT_AREA]
    sel = (lab == keep[0]).astype(np.uint8)
    changed = True
    while changed:
        changed = False
        dt = cv2.distanceTransform(1 - sel, cv2.DIST_L2, 3)
        for i in big:
            if i not in keep and st[i, cv2.CC_STAT_AREA] >= 0.15 * main_area and dt[lab == i].min() < 35 * scr.s:
                keep.append(i)
                sel |= (lab == i).astype(np.uint8)
                changed = True
    world = scr.h / 540.0                       # the farm itself scales with screen height
    plots = sum(st[i, cv2.CC_STAT_AREA] for i in keep) / (550.0 * world * world)
    LAYOUT["plots"] = int(round(min(plots, 60)))
    blocks = []
    for i in keep:
        ys, xs = np.where(lab == i)
        pts = np.stack([xs, ys], 1).astype(np.float32)
        mean = pts.mean(0)
        cov = np.cov((pts - mean).T)
        w, v = np.linalg.eigh(cov)
        e1 = v[:, 1]                       # long axis of the block
        e2 = np.array([-e1[1], e1[0]])     # across the rows
        a = (pts - mean) @ e1
        b = (pts - mean) @ e2
        sp = 9 * scr.s                     # line spacing: about 3 sweeps per plot row
        step = 14 * scr.s
        lines = []
        bb = b.min() + sp * 0.3
        while bb <= b.max():
            sel = np.abs(b - bb) < sp * 0.6
            if sel.sum() > 10:
                a0, a1 = np.percentile(a[sel], 1) - 6 * scr.s, np.percentile(a[sel], 99) + 6 * scr.s
                seg = []
                aa = a0
                while aa <= a1 + 0.1:
                    q = mean + e1 * aa + e2 * bb
                    seg.append((float(q[0]), float(q[1])))
                    aa += step
                q = mean + e1 * a1 + e2 * bb
                seg.append((float(q[0]), float(q[1])))
                lines.append(seg)
            bb += sp
        if lines:
            blocks.append(lines)
    if not blocks:
        return False
    ref = np.array(pup if pup else (0, scr.h), np.float32)
    # start with the block / corner closest to the puppet
    def corner_dist(lines):
        ends = [lines[0][0], lines[0][-1], lines[-1][0], lines[-1][-1]]
        return min(np.hypot(*(np.array(e) - ref)) for e in ends)
    blocks.sort(key=corner_dist)
    path = []
    for lines in blocks:
        cur = np.array(path[-1] if path else ref)
        ends = {"fs": lines[0][0], "fe": lines[0][-1], "ls": lines[-1][0], "le": lines[-1][-1]}
        best = min(ends, key=lambda k: np.hypot(*(np.array(ends[k]) - cur)))
        if best[0] == "l":
            lines = lines[::-1]
        flip = best[1] == "e"
        for i, seg in enumerate(lines):
            seg = seg[::-1] if (i % 2 == 0) == flip else seg
            path += seg
    LAYOUT["path"] = path
    LAYOUT["t"] = time.time()
    log("field grid learned: %d blocks, %d sweep lines, %d points, ~%d plots%s" % (
        len(blocks), sum(len(l) for l in blocks), len(path), LAYOUT.get("plots", 0), "" if pup else " (puppet not seen)"))
    return True


def sweep(scr):
    """The sweep over every plot, placed relative to the puppet.
    Field shapes seen over time are merged, so plots hidden by growing crops,
    the sickle or a popup still get covered once they have been seen once."""
    pup = puppet_pos(scr)
    if pup is None:                     # puppet hidden (popup, sickle, menu) - don't guess
        return None
    fm = field_mask(scr)
    acc = LAYOUT.get("acc")
    a = LAYOUT.get("anchor")
    if acc is None or a is None or acc.shape != fm.shape:
        acc, a = fm.copy(), pup
        LAYOUT["acc"], LAYOUT["anchor"] = acc, a
        grew = True
    else:
        dx, dy = a[0] - pup[0], a[1] - pup[1]          # move today's mask into the stored frame
        M = np.float32([[1, 0, dx], [0, 1, dy]])
        cur = cv2.warpAffine(fm, M, (fm.shape[1], fm.shape[0]))
        overlap = (cur & acc).sum() / float(cur.sum() + 1)
        if overlap < 0.6:                              # zoom or view changed - start the map again
            acc, a = fm.copy(), pup
            LAYOUT["acc"], LAYOUT["anchor"] = acc, a
            grew = True
        else:
            before = int(acc.sum())
            acc |= cur
            grew = acc.sum() > before * 1.04 + 50
    if grew or not LAYOUT.get("path"):
        learn_layout(scr, acc, a)
        LAYOUT["anchor"] = a
    if not LAYOUT.get("path"):
        return None
    dx, dy = pup[0] - a[0], pup[1] - a[1]
    return [(int(x + dx), int(y + dy)) for x, y in LAYOUT["path"]]


def near(mask, pt, r):
    x, y = pt
    h, w = mask.shape
    return mask[max(0, y - r):min(h, y + r), max(0, x - r):min(w, x + r)].mean() if 0 <= x < w and 0 <= y < h else 0


def first_field_ripe(scr, path):
    """Is the first plot (next to the puppet) ready to cut?"""
    rm = scr.ripe_mask()
    first = path[:12]
    return sum(1 for p in first if near(rm, p, int(7 * scr.s)) > 0.4) >= 0.3 * len(first)


def wait_settle(max_s=3.5, why="stars"):
    """After cutting, XP stars and wheat icons fly across the field. Wait until they are gone
    and the picture stops changing, so taps hit the field and not an animation."""
    t0 = time.time()
    prev = None
    calm = 0
    while time.time() - t0 < max_s:
        s = shot()
        pa = s.play_area()
        b, g, r = [s.img[:, :, i].astype(np.int16) for i in range(3)]
        stars = (((b > 190) & (r < 120) & (g > 90) & (g < 210)) * pa).sum() / float(pa.sum() + 1)
        flying = (((r > 225) & (g > 190) & (b < 80)) * pa).sum() / float(pa.sum() + 1)
        # compare only the field area (snow, animals and people move elsewhere all the time)
        fa = cv2.dilate(s.farm(), np.ones((9, 9), np.uint8)) > 0
        gray = cv2.cvtColor(s.img, cv2.COLOR_BGR2GRAY).astype(np.float32)
        diff = 255.0 if prev is None else float(np.abs(gray - prev)[fa].mean()) if fa.any() else 0.0
        prev = gray
        if stars < 0.004 and flying < 0.02 and diff < 6:
            calm += 1
            if calm >= 2:
                if time.time() - t0 > 1.0:
                    log("screen settled after %.1fs (%s gone)" % (time.time() - t0, why))
                return s
        else:
            calm = 0
        sleep(0.35)
    log("screen still busy after %.0fs - continuing" % max_s)
    return shot()


def leftover_pass(kind):
    """Plots the big sweep missed (ripe left after cutting / empty left after sowing):
    sweep tightly over just those, up to two times."""
    for attempt in range(2):
        s = wait_settle(why="XP stars") if kind == "harvest" else wait_settle(2.5, "seed animation")
        if s.find("silo_full", 0.70):
            return
        close_popups(s)
        s = shot()
        if kind == "harvest":
            m = s.ripe_mask()
        else:
            m = s.soil_mask().copy()
            m[cv2.dilate(s.ripe_mask() | growing_mask(s), np.ones((7, 7), np.uint8)) > 0] = 0
        blobs = [b for b in s.blobs(m, 120) if fill_ratio(b) > 0.2]
        if not blobs:
            if attempt:
                log("%s leftovers done" % kind)
            return
        pts = zigzag([b[2] for b in blobs], s, step=9)
        if len(pts) < 3:
            return
        log("%s: %d plots missed - going over them again" % (kind, len(blobs)))
        tap = pts[0]
        if not safe_touch(tap[0], tap[1], s, "%s leftover" % kind):
            return
        sleep(0.4)
        s2 = shot()
        if kind == "harvest":
            tool = s2.find("sickle", 0.70) or s2.find("sickle2", 0.70)
            if not tool:
                close_popups(s2)
                return
            x1, y1, x2, y2 = tool[3]
            start = (x1 + (x2 - x1) * 0.30, y1 + (y2 - y1) * 0.30)
        else:
            tool = None
            for h in s2.find_all("seed_wheat", 0.60):
                corn = s2.find("seed_corn", 0.60, region=h[3])
                if not (corn and corn[2] >= h[2]):
                    tool = h
                    break
            if not tool:
                close_popups(s2)
                return
            start = (tool[0], tool[1])
        drag_path([start] + compress(pts))


def harvest_all(scr):
    path = sweep(scr)
    if not path:
        return harvest(scr)                      # fallback: old way
    rm = scr.ripe_mask()
    ripe_pts = [p for p in path if near(rm, p, int(6 * scr.s)) > 0.4]
    pup = puppet_pos(scr)
    if pup:                                       # cut starting from the ripe plot nearest the puppet
        ripe_pts.sort(key=lambda p: (p[0] - pup[0]) ** 2 + (p[1] - pup[1]) ** 2)
    tap = ripe_pts[0] if ripe_pts else None
    if tap is None:
        return 0
    if not safe_touch(tap[0], tap[1], scr, "ripe field"):
        return 0
    sleep(0.35)
    s2 = shot()
    sk = s2.find("sickle", 0.70) or s2.find("sickle2", 0.70)
    if not sk:
        failed()
        log("no sickle appeared")
        close_popups(s2)
        return 0
    x1, y1, x2, y2 = sk[3]
    grab = (x1 + (x2 - x1) * 0.30, y1 + (y2 - y1) * 0.30)
    t0 = time.time()
    drag_path([grab] + compress(path))
    log("harvest sweep over whole field grid (%d pts, %.1fs)" % (len(path), time.time() - t0))
    progress()
    leftover_pass("harvest")
    state["wheat"] = min(150, state.get("wheat", 0) + len(path) // 3)
    save_state()
    sleep(0.5)
    s3 = shot()
    if s3.find("silo_full", 0.70):
        close_popups(s3)
        return -1
    return 1


def plant_all(scr):
    scr = wait_settle(why="XP stars")            # let the harvest animation finish before tapping
    path = sweep(scr)
    if not path:
        return plant(scr)
    sm = scr.soil_mask()
    busy = scr.ripe_mask() | growing_mask(scr)
    cand = [p for p in path if near(sm, p, int(6 * scr.s)) > 0.35 and near(busy, p, int(6 * scr.s)) < 0.1]
    if not cand:
        return 0
    pup = puppet_pos(scr)
    if pup:                                       # start at the empty plot nearest the puppet
        cand.sort(key=lambda p: (p[0] - pup[0]) ** 2 + (p[1] - pup[1]) ** 2)
        log("empty plot nearest the puppet at %s" % (cand[0],))
    seed = None
    tried = 0
    for c in cand[:40:8]:                        # nearest empty plot first, then a few further away
        if not safe_touch(c[0], c[1], scr, "empty field"):
            return 0
        sleep(0.4)
        s2 = shot()
        nearr = 260 * s2.s
        for h in s2.find_all("seed_wheat", 0.60):
            if abs(h[0] - c[0]) < nearr and abs(h[1] - c[1]) < nearr:
                corn = s2.find("seed_corn", 0.60, region=h[3])
                if corn and corn[2] >= h[2]:
                    continue
                seed = h
                break
        if seed:
            break
        tried += 1
        dbg(s2, "plant_noseed")
        close_popups(s2)
        scr = shot()
        if tried >= 3:
            break
    if not seed:
        failed()
        log("seed menu did not open")
        return 0
    for x1, y1, x2, y2, n in s2.danger_boxes():
        if x1 <= seed[0] <= x2 and y1 <= seed[1] <= y2:
            log("wheat seed overlaps", n, "- skip")
            return 0
    t0 = time.time()
    drag_path([(seed[0], seed[1])] + compress(path))
    log("planting sweep over whole field grid (%d pts, %.1fs)" % (len(path), time.time() - t0))
    progress()
    leftover_pass("plant")
    sleep(0.4)
    return 1


# ----------------------------------------------------------------- v4.1: one probe plot next to the puppet
PROBE_EVERY = 10      # seconds between checks of the probe plot while waiting


def probe_point(scr, path):
    """The field point nearest the puppet - the ONLY place the bot taps on the fields."""
    pup = puppet_pos(scr)
    if not pup or not path:
        return None
    fm = field_mask(scr)
    pts = [p for p in path if near(fm, p, int(5 * scr.s)) > 0.6] or path
    return min(pts, key=lambda p: (p[0] - pup[0]) ** 2 + (p[1] - pup[1]) ** 2)


def find_seed(s2, c):
    near_px = 260 * s2.s
    for h in s2.find_all("seed_wheat", 0.60):
        if abs(h[0] - c[0]) < near_px and abs(h[1] - c[1]) < near_px:
            corn = s2.find("seed_corn", 0.60, region=h[3])
            if corn and corn[2] >= h[2]:
                continue
            for x1, y1, x2, y2, n in s2.danger_boxes():
                if x1 <= h[0] <= x2 and y1 <= h[1] <= y2:
                    break
            else:
                return h
    return None


def probe(scr, path):
    """Tap the probe plot once and see what the game offers: 'sickle', 'seed', 'growing' or None.
    Both the tool AND the field itself must agree, so a timer bubble is never mistaken for a tool."""
    p0 = probe_point(scr, path)
    if not p0:
        return None, None, None
    r = int(12 * scr.s)
    ripe_here = near(scr.ripe_mask(), p0, r)
    busy = scr.ripe_mask() | growing_mask(scr)
    empty_here = near(scr.soil_mask(), p0, r) > 0.30 and near(busy, p0, r) < 0.15
    if not safe_touch(p0[0], p0[1], scr, "probe plot next to the puppet"):
        return None, None, p0
    sleep(0.45)
    s2 = shot()
    reach = 230 * s2.s
    sk = None
    for name in ("sickle", "sickle2"):
        for h in s2.find_all(name, 0.80):
            if abs(h[0] - p0[0]) < reach and abs(h[1] - p0[1]) < reach:
                sk = h
                break
        if sk:
            break
    if sk and ripe_here > 0.25:
        x1, y1, x2, y2 = sk[3]
        return "sickle", (x1 + (x2 - x1) * 0.30, y1 + (y2 - y1) * 0.30), p0
    seed = None
    for h in s2.find_all("seed_wheat", 0.66):
        if abs(h[0] - p0[0]) < reach and abs(h[1] - p0[1]) < reach:
            seed = h
            break
    menu = seed is not None and (s2.find("seed_corn", 0.70) is not None)    # the real seed menu shows corn too
    if seed and menu and ripe_here < 0.25:       # wheat AND corn icons = the real seed menu (a timer bubble has neither)
        danger = any(x1 <= seed[0] <= x2 and y1 <= seed[1] <= y2 for x1, y1, x2, y2, n in s2.danger_boxes())
        if not danger:
            return "seed", (seed[0], seed[1]), p0
    if sk or seed:
        dbg(s2, "probe_rejected")
        log("probe: tool-like picture but field says %s - not dragging" % (
            "ripe" if ripe_here > 0.25 else "empty" if empty_here else "growing"))
    return "growing", None, p0                      # timer bubble: never touch it (speed-up costs diamonds)


def double_sweep(start, path):
    """Out and back over the whole grid in one drag, so plots missed on the way out get it on the way back."""
    c = compress(path)
    drag_path([start] + c + c[::-1][1:])


# ----------------------------------------------------------------- sell
SALE_FIRST_ITEM = (0.260, 0.273)
SALE_PRICE_MIN = (0.669, 0.530)
SALE_PUT = (0.710, 0.930)
CRATES = [(x, y) for y in (0.379, 0.659) for x in (0.198, 0.345, 0.493, 0.641, 0.788)]


def reserve():
    """Wheat to keep: enough seed to replant every field, never less than KEEP_IN_SILO."""
    if LAYOUT.get("plots"):
        # fields never shrink: keep the largest count seen (estimates wobble when plots are hidden)
        state["plots"] = max(state.get("plots", 0), LAYOUT["plots"])
    return max(KEEP_IN_SILO, state.get("plots", 0) + 2)


def want_sell():
    return state.get("silo_full") or state.get("wheat", 0) >= reserve() + SELL_QTY


def sell(scr):
    stall = scr.find("shop_stall", 0.70)
    if not stall:
        return False
    safe_touch(stall[0], stall[1], scr, "shop")
    sleep(1.0)
    s = shot()
    dbg(s, "1_shop")
    if not s.find("shop_close", 0.75):
        failed()
        log("shop did not open")
        close_popups(s)
        return False
    sold_any = False
    for rnd in range(4):                     # crates sell almost instantly at 1 coin -> repeat
        # 1) collect every SOLD crate (frees the slot, gives the coins)
        got = 0
        for h in s.find_all("crate_sold", 0.72):
            safe_touch(h[0], h[1] + 20 * s.s, s, "collect sold crate")
            got += 1
            sleep(0.25)
        if got:
            log("collected %d sold crates" % got)
            progress()
            sleep(0.5)
            s = shot()
            if not s.find("shop_close", 0.75):
                close_popups(s)
                s = shot()
        # 2) fill every free slot
        listed = 0
        while True:                           # list_one() reads the real silo count and stops at the reserve
            cs = s.find("create_sale", 0.65)
            if not cs:
                break
            if not list_one(cs, s):
                break
            listed += 1
            sold_any = True
            s = shot()
        if listed == 0:
            break
        sleep(1.0)                            # give buyers a moment, then collect again
        s = shot()
    if not s.find("create_sale", 0.65) and not s.find("crate_sold", 0.72):
        state["shop_full_until"] = time.time() + 120
        save_state()
    # 3) make sure one crate carries the free advert
    advertise_existing()
    s = shot()
    # 4) leave the shop
    x = s.find("shop_close", 0.75) or s.find("close_x", 0.75)
    if x:
        safe_touch(x[0], x[1], s, "close shop")
        sleep(0.6)
    close_popups()
    return sold_any


def advert_on_cooldown(s):
    """The free advert is used up: a '1 diamond' pill sits next to the advert icon."""
    return bool(s.find("ad_pill", 0.74) or s.find("ad_pill2", 0.74))


SALE_REL = {"item": (-72, 82), "price_min": (319, 222), "put": (367, 438)}   # offsets from "Silo Storage" title (960 px units)


def sale_pos(s, what, tpl_name, frac):
    """Button on the New Sale screen: by its picture, else relative to the title, else by screen fraction."""
    t = s.find(tpl_name, 0.72)
    if t:
        return t[0], t[1]
    ti = s.find("sale_title", 0.70)
    if ti:
        dx, dy = SALE_REL[what]
        return int(ti[0] + dx * s.s), int(ti[1] + dy * s.s)
    return s.P(*frac)


def close_one(s):
    """Close just the top window (the New Sale screen) with its X - not the shop behind it."""
    x = s.find("close_x", 0.75) or s.find("shop_close", 0.75)
    if x:
        safe_touch(x[0], x[1], s, "close sale window")
        sleep(0.7)


def list_one(cs, s):
    safe_touch(cs[0], cs[1], s, "new sale")
    sleep(0.7)
    s = shot()
    dbg(s, "2_newsale")
    if not s.find("sale_title", 0.70):
        failed()
        log("new-sale screen not recognised")
        close_one(s)
        return False
    n = sale_wheat_count(s)
    dbg(s, "2_newsale")
    if n is None and not state.get("silo_full"):
        log("could not read the wheat count - not selling (keeps the reserve safe)")
        close_one(s)
        return False
    if n is not None:
        state["wheat"] = n
        if n - SELL_QTY < reserve():
            log("silo has %d wheat - keeping %d for replanting %d fields, not selling" % (n, reserve(), state.get("plots", 0)))
            state["silo_full"] = False
            state["wheat"] = n
            save_state()
            close_one(s)
            return False
    x, y = sale_pos(s, "item", "sale_wheat", SALE_FIRST_ITEM)
    safe_touch(x, y, s, "pick wheat")
    sleep(0.35)
    s = shot()
    x, y = sale_pos(s, "price_min", "price_min", SALE_PRICE_MIN)
    safe_touch(x, y, s, "price min")
    sleep(0.25)
    s = shot()
    x, y = sale_pos(s, "put", "put_on_sale", SALE_PUT)
    safe_touch(x, y, s, "put on sale")
    sleep(0.7)
    if shot().find("sale_title", 0.70):
        log("sale screen still open - listing did not go through")
        close_one(shot())
        failed()
        return False
    state["wheat"] = max(0, state.get("wheat", 0) - SELL_QTY)
    state["silo_full"] = False
    save_state()
    progress()
    log("listed %d wheat at 1 coin (wheat left %s)" % (SELL_QTY, state["wheat"] if n is None else n - SELL_QTY))
    return True


def advertise_existing():
    """If no crate is advertised, open a wheat crate and use the free advert.
    Only taps: the crate, the newspaper toggle, the orange 'Create advertisement'
    button, and the red X. Never the diamond (clear sale) button."""
    s = shot()
    if not s.find("shop_close", 0.75):
        return False
    if s.find("ad_paper", 0.85):
        return False                              # already advertised
    crate = None
    hits = s.find_all("crate_wheat", 0.60)
    if hits:
        h = hits[0]
        crate = (h[0], h[1] + 15 * s.s)
    if not crate:
        return False
    safe_touch(crate[0], crate[1], s, "open crate for advert")
    sleep(0.9)
    s = shot()
    dbg(s, "6_edit_sale")
    if not s.find("edit_title", 0.75):
        log("edit-sale popup not recognised")
        close_popups(s)
        return False
    ok = False
    if advert_on_cooldown(s):
        log("advert not available right now (cooldown) - not touching the diamond option")
        x = s.find("close_x", 0.75)
        if x:
            safe_touch(x[0], x[1], s, "close edit sale")
            sleep(0.6)
        return False
    adv = s.find("edit_adv_off", 0.80)
    if adv:
        safe_touch(adv[0], adv[1], s, "tick advertise")
        sleep(0.5)
        s = shot()
    btn = None
    cand = s.find("create_ad_on", 0.55) or s.find("create_ad_off", 0.55)
    if cand:
        x1, y1, x2, y2 = [int(v) for v in cand[3]]
        patch = s.img[max(0, y1):y2, max(0, x1):x2].reshape(-1, 3).astype(int)
        b_, g_, r_ = patch[:, 0].mean(), patch[:, 1].mean(), patch[:, 2].mean()
        if r_ - b_ > 70:                         # orange = active (free advert); grey = not available
            btn = cand
    if btn:
        safe_touch(btn[0], btn[1], s, "create advertisement")
        sleep(1.0)
        ok = True
        log("advert placed on a wheat crate")
    else:
        log("advert not available right now (cooldown)")
    s = shot()
    if s.find("edit_title", 0.75):               # popup still open -> close with X only
        x = s.find("close_x", 0.75)
        if x:
            safe_touch(x[0], x[1], s, "close edit sale")
            sleep(0.6)
    dbg(shot(), "7_after_advert")
    return ok


# ----------------------------------------------------------------- main loop
def path_state(scr, path):
    """Fractions of sweep points that are ripe / empty."""
    rm, sm = scr.ripe_mask(), scr.soil_mask()
    busy = rm | growing_mask(scr)
    r = int(6 * scr.s)
    ripe = sum(1 for p in path if near(rm, p, r) > 0.4)
    empty = sum(1 for p in path if near(sm, p, r) > 0.35 and near(busy, p, r) < 0.1)
    return ripe / float(len(path)), empty / float(len(path))


def main():
    try:
        w, h = dev.get_current_resolution()
        log("started. screen %dx%d, wheat: %s" % (max(w, h), min(w, h), state.get("wheat")))
    except Exception:
        log("started. wheat:", state.get("wheat"))
    if RESTART_ON_START:
        restart_hayday("fresh start")
    else:
        zoom_out(force=True)
    last_zoom = time.time()
    last_probe = 0
    waiting_logged = 0
    hang_file = open(os.path.join(os.path.dirname(HERE), "hang_trace.txt"), "a")
    faulthandler.enable(file=hang_file, all_threads=True)
    while True:
        faulthandler.cancel_dump_traceback_later()
        faulthandler.dump_traceback_later(120, repeat=False, file=hang_file)
        try:
            if not check_health():
                log("waiting - Hay Day is not the app on screen")
                sleep(3)
                continue
            close_popups()
            scr = shot()
            if not view_ok(scr):
                scr = zoom_out()
                last_zoom = time.time()
            elif time.time() - last_zoom > 45:
                scr = fit_view(scr)
                last_zoom = time.time()
            if state.get("silo_full") and time.time() >= state.get("shop_full_until", 0):
                state["last_shop"] = time.time()
                sell(scr)
                continue
            path = sweep(scr)
            if not path:
                sleep(1)
                continue
            if time.time() - last_probe >= PROBE_EVERY:
                last_probe = time.time()
                kind, tool, p0 = probe(scr, path)
                if kind == "sickle":
                    log("probe plot is ripe - cutting the whole field grid")
                    t0 = time.time()
                    double_sweep(tool, path)
                    log("harvest sweep done (%.1fs)" % (time.time() - t0))
                    progress()
                    state["wheat"] = min(150, state.get("wheat", 0) + 2 * max(1, state.get("plots", 0) or 10))
                    save_state()
                    s3 = wait_settle(why="XP stars")
                    if s3.find("silo_full", 0.70):
                        close_popups(s3)
                        state["last_shop"] = time.time()
                        sell(shot())
                        continue
                    last_probe = 0                   # probe again right away: now it should be empty
                    continue
                if kind == "seed":
                    seeds = int(state.get("wheat", 0))
                    plots = max(1, state.get("plots", 0) or LAYOUT.get("plots", 0) or 1)
                    t0 = time.time()
                    if seeds >= plots + 2:
                        log("probe plot is empty - sowing the whole field grid")
                        double_sweep(tool, path)
                    elif seeds > 0:
                        # not enough seed for every plot: drag only as far as the seed lasts,
                        # otherwise the empty finger keeps moving and drags the whole map around
                        part = path[:max(2, int(len(path) * seeds / float(plots) * 0.9))]
                        log("only ~%d wheat for %d plots - sowing just the first part of the grid" % (seeds, plots))
                        drag_path([tool] + compress(part))
                    else:
                        log("no wheat left to sow - waiting for coins/harvest")
                        close_popups()
                        sleep(2)
                        continue
                    state["wheat"] = max(0, seeds - plots)
                    save_state()
                    log("planting sweep done (%.1fs)" % (time.time() - t0))
                    progress()
                    wait_settle(2.5, "seed animation")
                    state["last_shop"] = time.time()
                    sell(shot())                     # collect coins, fill crates, advert, come back
                    continue
                if kind == "growing":
                    if not waiting_logged or time.time() - waiting_logged > 30:
                        log("probe plot still growing - wheat not ready")
                        waiting_logged = time.time()
                    sleep(1.0)                       # let the timer bubble close by itself
            # waiting for the crop: keep the shop busy meanwhile
            if time.time() - state.get("last_shop", 0) > 45 and time.time() >= state.get("shop_full_until", 0):
                state["last_shop"] = time.time()
                sell(shot())
                continue
            sleep(1)
        except KeyboardInterrupt:
            break
        except Exception as e:
            log("error:", repr(e))
            if is_connection_error(e):
                reconnect()
                restart_hayday("LDPlayer was restarted")
            sleep(2)


if __name__ == "__main__":
    main()

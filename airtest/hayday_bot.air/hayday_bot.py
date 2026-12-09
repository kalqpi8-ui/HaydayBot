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
VERSION = "2.0"

import os, time, json, random
import numpy as np
import cv2
from airtest.core.api import auto_setup, connect_device, G, sleep

# ----------------------------------------------------------------- settings
DEVICE        = "Android:///127.0.0.1:5555?touch_method=MAXTOUCH"   # LDPlayer 9
KEEP_IN_SILO  = 10       # never sell below this many wheat
SELL_QTY      = 10       # wheat per crate
START_WHEAT   = 30       # rough wheat count when the bot starts (it tracks from here)
LOOP_PAUSE    = 2.0      # seconds between cycles when nothing to do
DEBUG_SHOTS   = False    # save annotated screenshots to ./log_shots

HERE = os.path.dirname(os.path.abspath(__file__))
TPL_DIR = os.path.join(HERE, "tpl")
STATE_FILE = os.path.join(HERE, "state.json")

auto_setup(__file__)
try:
    connect_device(DEVICE)
except Exception:
    connect_device("Android:///emulator-5554?touch_method=MAXTOUCH")
dev = G.DEVICE


def log(*a):
    print(time.strftime("%H:%M:%S"), "[HayDay v%s]" % VERSION, *a, flush=True)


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


class Screen:
    """One screenshot plus helpers. Coordinates are device pixels."""

    def __init__(self, img=None):
        self.img = img if img is not None else dev.snapshot()
        self.h, self.w = self.img.shape[:2]
        self.s = self.w / 960.0          # templates were cut at 960x540
        self.small = cv2.resize(self.img, None, fx=0.5, fy=0.5, interpolation=cv2.INTER_AREA)
        self._memo = {}

    def P(self, fx, fy):                 # fraction -> pixel
        return int(fx * self.w), int(fy * self.h)

    def find_all(self, name, thr=0.80, region=None, scales=(1.0, 0.85, 1.15, 0.72)):
        """Return [(cx, cy, score, (x1,y1,x2,y2))] best first, non-overlapping.
        Matching runs on a half-size image for speed."""
        key = (name, thr, tuple(region) if region else None)
        if key in self._memo:
            return self._memo[key]
        img = self.small
        ox = oy = 0
        if region:
            x1, y1, x2, y2 = [max(0, int(v) // 2) for v in region]
            img = img[y1:y2, x1:x2]
            ox, oy = x1, y1
        hits = []
        for sc in scales:
            t = tpl(name, self.s * sc * 0.5)
            th, tw = t.shape[:2]
            if th < 6 or tw < 6 or th >= img.shape[0] or tw >= img.shape[1]:
                continue
            res = cv2.matchTemplate(img, t, cv2.TM_CCOEFF_NORMED)
            ys, xs = np.where(res >= thr)
            for y, x in zip(ys, xs):
                hits.append((float(res[y, x]), (x + ox) * 2, (y + oy) * 2, tw * 2, th * 2))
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

    def ripe_mask(self):
        r, g, b = self._rgb()
        m = ((r > 225) & (g > 190) & (g < 240) & (b < 80) & (r - g > 10)).astype(np.uint8)
        return m * self.play_area()

    def soil_mask(self):
        r, g, b = self._rgb()
        m = ((r >= 135) & (r <= 175) & (g >= 60) & (g <= 92) & (b >= 18) & (b <= 52)).astype(np.uint8)
        return m * self.play_area()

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
        for n, thr in (("diamond_btn", 0.78), ("speedup", 0.80), ("plus", 0.82)):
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
            out = dev.shell("dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'")
            _fg["ok"] = "com.supercell.hayday" in out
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


def drag_path(points, dur_per_pt=0.035):
    """Press-and-hold drag through every point (sickle / seed)."""
    if not hayday_in_front():
        log("Hay Day is not in front - drag refused")
        return
    pts = [(int(x), int(y)) for x, y in points]
    if len(pts) < 2:
        return
    try:
        dev.swipe_along(pts, duration=max(0.6, dur_per_pt * len(pts)), steps=2)
    except Exception as e:                      # very old airtest: fall back
        log("swipe_along failed (%s) - using swipes" % e)
        for a, b in zip(pts, pts[1:]):
            dev.swipe(a, b, duration=0.05)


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
    return pts[:180]


# ----------------------------------------------------------------- state
def load_state():
    try:
        return json.load(open(STATE_FILE))
    except Exception:
        return {"wheat": START_WHEAT, "silo_full": False}


state = load_state()


def save_state():
    json.dump(state, open(STATE_FILE, "w"))


# ----------------------------------------------------------------- popups
def close_popups(scr=None):
    """Close any window with a red X (Silo Full, event boards, barn...)."""
    for _ in range(4):
        scr = scr or shot()
        if scr.find("silo_full", 0.70):
            log("Silo Full popup -> will sell first")
            state["silo_full"] = True
            save_state()
        x = scr.find("close_x", 0.78) or scr.find("shop_close", 0.78)
        if not x:
            return False if _ == 0 else True
        safe_touch(x[0], x[1], scr, "close")
        sleep(0.6)
        scr = None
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


def zoom_out():
    scr = shot()
    if view_ok(scr):
        return scr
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
        if view_ok(scr):
            return scr
    # search for the farm by dragging the map around, keep moves that help
    best = view_score(scr)[0]
    moves = [(0, -0.30), (0.25, 0), (0.25, -0.25), (0, -0.30), (-0.25, 0),
             (0, 0.30), (0.25, 0), (-0.25, -0.25), (0, 0.30)]
    for dx, dy in moves:
        pan(dx, dy)
        scr = shot()
        if view_ok(scr):
            log("farm found after panning")
            return scr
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
    sleep(0.45)
    s2 = shot()
    sk = s2.find("sickle", 0.70) or s2.find("sickle2", 0.70)
    if not sk:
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
    state["wheat"] = state.get("wheat", 0) + 2 * max(1, len(path) // 6)
    save_state()
    log("harvested ~%d spots" % len(path))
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


def best_empty_spot(scr):
    """Point that is surrounded by bare soil only (no ripe / growing crop)."""
    soil = scr.soil_mask().astype(np.float32)
    k = max(9, int(25 * scr.s)) | 1
    dens = cv2.boxFilter(soil, -1, (k, k))
    ripe = cv2.dilate(scr.ripe_mask(), np.ones((k // 2, k // 2), np.uint8))
    dens[ripe > 0] = 0
    y, x = np.unravel_index(np.argmax(dens), dens.shape)
    if dens[y, x] < 0.55:
        log("no clearly empty field")
        return None
    return int(x), int(y)


def plant(scr):
    empty = [b for b in scr.blobs(scr.soil_mask(), 500) if fill_ratio(b) > 0.30]
    if not empty:
        return 0
    if state.get("wheat", 0) <= 0:
        log("probably no wheat seeds - skip planting")
        return 0
    c = best_empty_spot(scr)
    if c is None:
        return 0
    if not safe_touch(c[0], c[1], scr, "empty field"):
        return 0
    sleep(0.45)
    s2 = shot()
    # wheat seed: best match near the field we tapped (menu opens around it)
    seed = None
    near = 260 * s2.s
    for h in s2.find_all("seed_wheat", 0.60):
        if abs(h[0] - c[0]) < near and abs(h[1] - c[1]) < near:
            corn = s2.find("seed_corn", 0.60, region=h[3])
            if corn and corn[2] >= h[2]:
                continue
            seed = h
            break
    if not seed:
        log("seed menu: wheat not found")
        close_popups(s2)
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
    sleep(0.4)
    return len(empty)


# ----------------------------------------------------------------- sell
SALE_FIRST_ITEM = (0.260, 0.273)
SALE_PRICE_MIN = (0.669, 0.530)
SALE_PUT = (0.710, 0.930)
CRATES = [(x, y) for y in (0.379, 0.659) for x in (0.198, 0.345, 0.493, 0.641, 0.788)]


def want_sell():
    return state.get("silo_full") or state.get("wheat", 0) >= KEEP_IN_SILO + SELL_QTY


def sell(scr):
    stall = scr.find("shop_stall", 0.70)
    if not stall:
        return False
    safe_touch(stall[0], stall[1], scr, "shop")
    sleep(1.0)
    s = shot()
    if not s.find("shop_close", 0.75):
        log("shop did not open")
        close_popups(s)
        return False
    # 1) collect sold crates: crates that are neither wheat-on-sale nor "Create New Sale"
    for fx, fy in CRATES:
        x, y = s.P(fx, fy)
        box = (x - 75 * s.s, y - 75 * s.s, x + 75 * s.s, y + 75 * s.s)
        if s.find("crate_wheat", 0.70, box) or s.find("create_sale", 0.70, box):
            continue
        if not np.any(s.img[int(y), int(x)]):
            continue
        safe_touch(x, y, s, "collect crate")
        sleep(0.5)
        s = shot()
        if not s.find("shop_close", 0.75):        # a popup opened instead
            close_popups(s)
            s = shot()
    # 2) list as many crates as allowed
    sold_any = False
    while want_sell():
        cs = s.find("create_sale", 0.70)
        if not cs:
            break
        safe_touch(cs[0], cs[1], s, "new sale")
        sleep(0.8)
        s = shot()
        if not s.find("sale_title", 0.70):
            log("new-sale screen not recognised")
            break
        x, y = s.P(*SALE_FIRST_ITEM)
        safe_touch(x, y, s, "pick wheat")
        sleep(0.4)
        x, y = s.P(*SALE_PRICE_MIN)
        safe_touch(x, y, s, "price min")
        sleep(0.3)
        s = shot()
        adv = s.find("advert_off", 0.80)
        if adv and not s.find("advert_on", 0.80):
            safe_touch(adv[0], adv[1], s, "advertise")
            sleep(0.3)
        x, y = s.P(*SALE_PUT)
        safe_touch(x, y, s, "put on sale")
        sleep(0.8)
        state["wheat"] = max(0, state.get("wheat", 0) - SELL_QTY)
        state["silo_full"] = False
        save_state()
        sold_any = True
        log("listed %d wheat at 1 coin (est. left %d)" % (SELL_QTY, state["wheat"]))
        s = shot()
    # 3) leave the shop
    x = s.find("shop_close", 0.75) or s.find("close_x", 0.75)
    if x:
        safe_touch(x[0], x[1], s, "close shop")
        sleep(0.6)
    close_popups()
    return sold_any


# ----------------------------------------------------------------- main loop
def main():
    log("started. estimated wheat:", state.get("wheat"))
    last_zoom = 0
    while True:
        try:
            if not hayday_in_front():
                _fg["t"] = 0
                log("waiting - Hay Day is not the app on screen")
                sleep(3)
                continue
            close_popups()
            if time.time() - last_zoom > 60:
                scr = zoom_out()
                last_zoom = time.time()
            else:
                scr = shot()
            did = False
            if state.get("silo_full") or want_sell():
                did |= sell(scr)
                scr = shot()
            h = harvest(scr)
            if h == -1:                      # silo full: sell, then retry harvest
                sell(shot())
                h = harvest(shot())
            did |= h > 0
            scr = shot()
            did |= plant(scr) > 0
            if not did:
                sleep(LOOP_PAUSE)
        except KeyboardInterrupt:
            break
        except Exception as e:
            log("error:", repr(e))
            sleep(2)


if __name__ == "__main__":
    main()

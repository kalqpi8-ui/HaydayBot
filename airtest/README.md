# Hay Day Bot – Airtest edition (v2.0)

This bot runs on your **PC** and controls LDPlayer over adb. Nothing is installed inside the emulator.
It recognises game objects from screenshots, using the image templates in `hayday_bot.air/tpl/` plus colour detection for the fields.

## What it does each cycle
1. Closes any popup that has a red ✖. If the popup is **Silo Full**, it sells first.
2. Zooms out (pinch) until the **roadside shop and the wheat fields are both on screen**.
3. Taps a ripe field, grabs the sickle and drags it over every ripe plot, from the bottom row to the top in a zigzag.
4. Taps a clearly empty plot and drags the **wheat** seed over every empty plot. Corn and "+" are never used.
5. When there is spare wheat (more than `KEEP_IN_SILO` + 10) or the silo is full, it does the following in the roadside shop:
   - collects sold crates;
   - opens **Create New Sale** and picks wheat;
   - presses **«** (minimum price, 1 coin);
   - ticks the free **Advertise** if it is available;
   - taps **Put on sale**.
6. **Safety:** every tap is checked against the diamond, speed-up and "+" (buy) buttons. If a tap would land on one, the bot blocks it and writes `BLOCKED` in the log.

## Setup (one time, Windows)

**Option A – plain Python (lightest)**
```
pip install airtest
"C:\LDPlayer\LDPlayer9\adb.exe" connect 127.0.0.1:5555
python hayday_bot.air\hayday_bot.py
```
Alternatively, double-click `run_bot.bat`.

**Option B – AirtestIDE**
1. Download AirtestIDE from airtest.netease.com and unzip it.
2. In the Devices panel, choose **Remote connection** → `adb connect 127.0.0.1:5555`, then **Connect**.
3. Open the `hayday_bot.air` folder (File → Open Script), then press **Run** (F5).

## LDPlayer settings
- Resolution: **960×540**.
- In Settings → Other, turn **ADB debugging** to *Open local connection*.
- Before you start, stop the old FarmBot app (tap STOP in its notification) so the two bots don't fight.

## Settings (top of `hayday_bot.py`)
| Name | Default | Meaning |
|---|---|---|
| `KEEP_IN_SILO` | 10 | Never sell below this many wheat |
| `SELL_QTY` | 10 | Wheat per crate |
| `START_WHEAT` | 30 | Roughly how much wheat you have when you start. The bot tracks from here and saves its estimate in `state.json`. Delete that file to reset. |
| `DEVICE` | 127.0.0.1:5555 | adb address of LDPlayer |

Stop the bot with **Ctrl+C**, or with the Stop button in AirtestIDE.

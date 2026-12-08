# FarmBot for Hay Day (LDPlayer 9, Android 9, root)

An Android app that runs inside LDPlayer and plays Hay Day's harvest-and-replant loop by itself. It takes screenshots, asks a Claude vision model what's on screen, and taps and swipes through an accessibility service.

Automating Hay Day breaks Supercell's terms of service. Use an account you can afford to lose.

## Get the APK (nothing to install on your PC)

Every push to `main` is built by GitHub Actions.

1. Open the repo's **Releases** page (right-hand side on GitHub), or go to **Actions → latest run → Artifacts**.
2. Download `FarmBot.apk`.
3. Drag the file onto the LDPlayer window to install it.

The APK is always signed with the same key, so new builds install over old ones.

## One-time LDPlayer setup

1. LDPlayer **Settings → Other settings → Root permission: ON**, then restart LDPlayer.
2. Set a fixed resolution, for example **Settings → Advanced → Tablet 1600×900 (240 DPI)**, and keep it.

## Run it

1. Open **FarmBot** in LDPlayer.
2. Enter your Anthropic API key, the crop to plant (default `wheat`), and a daily API-call limit.
3. Tap **Start bot and open Hay Day**.
   - With root, approve the **SuperUser** prompt once. FarmBot then turns on its own accessibility service and takes screenshots with `screencap`, so there's no other prompt.
   - Without root, turn FarmBot on in Accessibility (button 1) first, then accept the screen-capture prompt.
4. Hay Day opens. A small green box at the bottom-left shows what the bot is doing and has a **Pause** button. Stop it from the notification or the app.

## What it does each cycle

Farming runs **locally, without the AI**, so it is fast and repeatable:

1. **Zoom out** once at start.
2. **Scan** the screen every few seconds and classify the fields by colour (measured on this farm): ripe wheat is bright yellow, growing sprouts are olive, empty soil is dark orange-brown. Roads, the animal pen and icons are filtered out.
3. **Harvest:** tap the middle ripe field, find the sickle next to it, and drag it over every ripe spot in one swipe.
4. **Plant:** tap an empty field, find the wheat seed in the menu, and drag it over every empty spot.
5. While everything is growing it just re-checks every 5 seconds (no API calls).
6. **Sell** (every 3 harvests, if enabled): the AI opens the roadside shop and puts wheat on sale at 1 coin, keeping the silo reserve.

The AI is also called if the fields can't be found or a menu doesn't open (pop-ups, level-ups).

## How it works

| Part | File |
|---|---|
| Settings screen and start flow (root first, fallback to screen-capture prompt) | `MainActivity.kt` |
| Root helpers: `su` check, `screencap`, auto-enable accessibility | `Root.kt` |
| Foreground service, screenshots, runs the loop | `BotService.kt` |
| Taps, multi-point swipes, foreground-app tracking, overlay | `FarmAccessibilityService.kt` |
| Screenshot + coordinate grid → Claude → JSON actions | `VisionClient.kt` |
| Loop: look → act → wait out crop timers, error backoff, daily limit | `BotEngine.kt` |
| Saves each screenshot + decision for debugging | `Dataset.kt` |

Safety limits built in:

- It only acts while Hay Day is the app on screen.
- The model is told never to spend diamonds, buy anything, open the shop, or watch ads.
- At most 10 actions per decision, and a daily cap on API calls.

## Debugging

Screenshots and the model's answers are saved in `Android/data/com.farmbot.app/files/dataset/` (last 300). Pull them with:

```
adb -s emulator-5554 pull /sdcard/Android/data/com.farmbot.app/files/dataset
```

Live log: `adb -s emulator-5554 logcat -s FarmBot`

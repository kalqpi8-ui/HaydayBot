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

1. **Zoom out** (pinch) as soon as it starts, so all fields are visible.
2. **Survey:** before touching anything, look over the whole farm and list every ripe field and every empty field (panning or zooming if some are hidden). The overlay shows the count, e.g. "Survey: 12 ripe, 3 empty, 5 growing".
3. **Farm:** using that list, harvest all ripe crops in one sickle swipe and replant all empty fields.
4. **Zoom out** again, then **sell** in the roadside shop: collect coins from sold crates, then put the crop on sale in empty crates at the set price (default 1 coin), always keeping the set amount in the silo for replanting (default 20).
5. Close the shop, zoom out, and survey again. If nothing is ripe, it waits until the crops are ready.

Selling can be turned off, and the price and silo reserve changed, on the settings screen.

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

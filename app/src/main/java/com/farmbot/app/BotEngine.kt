package com.farmbot.app

import android.graphics.Bitmap
import android.graphics.PointF
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * The bot loop: screenshot -> ask the vision model -> tap/swipe -> repeat,
 * sleeping through crop timers so it only calls the API when needed.
 */
class BotEngine(private val service: BotService) {

    companion object {
        private const val TAG = "FarmBot"
        private const val HISTORY = 6
        private const val MAX_FAILS_BEFORE_BACKOFF = 3
        private const val SELL_EVERY_HARVESTS = 3
        private const val ZOOM_TARGET = 0.28f     // field block width / screen width
        private const val ZOOM_TOLERANCE = 0.08f
        private const val SICKLE_CANDIDATES = 5
        private const val SEED_CANDIDATES = 4
    }

    private val prefs = Prefs.get(service)
    private val history = ArrayDeque<String>()
    private var consecutiveErrors = 0
    private var goal = Goal.FARM
    private var localMisses = 0
    private var centerAttempts = 0
    private var diamondSig: BooleanArray? = null
    private var diamondSuspect = 0
    private val fieldMap = HashSet<Pair<Int, Int>>()
    /** Time of the last tap/swipe/pan; the diamond check only runs once animations have settled. */
    private var lastActionAt = 0L
    private var zoomOffChecks = 0
    /** Set when Hay Day says the silo is full: harvesting is pointless until wheat is sold. */
    private var siloFull = false
    /** Time of the last harvest swipe ("Silo Full" pops up shortly after one). */
    private var lastHarvestAt = 0L
    /** When the shop had no free crate, don't retry selling before this time. */
    private var sellRetryAt = 0L
    private var menuFails = 0
    private var harvestsSinceSell = 0
    private var surveyText: String? = null
    private var surveyRetries = 0
    private var harvestedSinceSell = true   // sell once right after starting
    private var stepsInGoal = 0

    fun run() {
        val vision = VisionClient(
            prefs.getString(Prefs.API_KEY, "") ?: "",
            prefs.getString(Prefs.MODEL, Prefs.DEFAULT_MODEL) ?: Prefs.DEFAULT_MODEL
        )
        val settings = BotSettings(
            crop = prefs.getString(Prefs.CROP, Prefs.DEFAULT_CROP) ?: Prefs.DEFAULT_CROP,
            sellPrice = prefs.getInt(Prefs.SELL_PRICE, Prefs.DEFAULT_SELL_PRICE),
            keepInSilo = prefs.getInt(Prefs.KEEP_IN_SILO, Prefs.DEFAULT_KEEP_IN_SILO),
        )
        val sellEnabled = prefs.getBoolean(Prefs.SELL_ENABLED, true)
        var zoomedAtStart = false

        while (BotService.running) {
            try {
                if (BotService.paused) {
                    if (!BotService.status.startsWith("PAUSED")) status("Paused")
                    diamondSig = null // fresh baseline after the user resumes
                    sleep(1000); continue
                }

                val acc = FarmAccessibilityService.instance
                if (acc == null) { status("Accessibility service is off"); sleep(3000); continue }

                // Never act in another app.
                if (FarmAccessibilityService.foregroundPackage != Prefs.HAYDAY_PACKAGE) {
                    // The accessibility event can be missed (e.g. Hay Day was already open in a tab):
                    // ask Android directly which window has focus.
                    val focus = runCatching { Root.run("dumpsys window | grep -m1 mCurrentFocus") }.getOrDefault("")
                    if (focus.contains(Prefs.HAYDAY_PACKAGE)) {
                        FarmAccessibilityService.foregroundPackage = Prefs.HAYDAY_PACKAGE
                    } else {
                        status("Waiting for Hay Day to be on screen")
                        sleep(3000); continue
                    }
                }

                // First thing after starting: zoom all the way out.
                if (!zoomedAtStart) {
                    status("Zooming out")
                    zoomOut(acc)
                    zoomedAtStart = true
                    continue
                }

                val frame = service.capture()
                if (frame == null) { status("No screenshot yet"); sleep(1000); continue }
                TrainCollector.offer(service, frame, "periodic")

                // Fast path: harvest/plant by colour detection, no API call.
                if (goal == Goal.FARM && localStep(acc, frame, sellEnabled)) continue
                // Fast path: once the shop is open, sell locally (the AI only opens the shop).
                if (goal == Goal.SELL && localSell(acc, frame)) continue
                if (goal == Goal.SELL && openShopLocally(acc, frame)) continue

                if (!takeBudget()) { status("Daily API limit reached, waiting"); sleep(60_000); continue }

                status("${goal.name}: looking at the screen…")
                val decision = vision.decide(
                    frame, goal, settings, history.toList(),
                    if (goal == Goal.FARM) surveyText else null
                )
                stepsInGoal++
                consecutiveErrors = 0
                Dataset.save(service, frame, decision.raw)
                remember(decision)
                Log.i(TAG, "${decision.screen}: ${decision.note} (${decision.actions.size} actions)")

                if (decision.screen == "not_hayday") { sleep(5000); continue }

                if (goal == Goal.SURVEY) {
                    handleSurvey(acc, decision, frame, sellEnabled)
                    continue
                }

                if (decision.actions.isNotEmpty()) {
                    status(decision.note.ifEmpty { "Acting" })
                    execute(acc, decision, frame)
                    if (goal == Goal.FARM) harvestedSinceSell = true
                }

                // A goal that drags on (e.g. can't find the shop) is ended after 25 steps.
                val done = decision.goalDone || stepsInGoal >= 25 ||
                    (decision.actions.isEmpty() && decision.screen == "farm" && goal == Goal.FARM)
                if (done) {
                    when (goal) {
                        Goal.FARM -> {
                            if (sellEnabled && harvestedSinceSell) {
                                status("Farming done, zooming out to sell")
                                zoomOut(acc)
                                switchGoal(Goal.SELL)
                            } else {
                                zoomOut(acc)
                                switchGoal(Goal.FARM)
                            }
                        }
                        Goal.SELL -> {
                            harvestedSinceSell = false
                            harvestsSinceSell = 0
                            zoomOut(acc)
                            switchGoal(Goal.FARM)
                        }
                        Goal.SURVEY -> switchGoal(Goal.FARM)
                    }
                    continue
                }

                if (decision.actions.isEmpty()) {
                    waitWithCountdown(decision.nextCheckSeconds.coerceIn(3, 900), decision.note)
                    continue
                }
                sleep(1800 + Random.nextLong(700)) // let menus and animations settle
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                consecutiveErrors++
                Log.w(TAG, "Loop error", e)
                status("Error: ${e.message?.take(120)}")
                val backoff = if (consecutiveErrors >= MAX_FAILS_BEFORE_BACKOFF) 60_000L else 8_000L
                try { sleep(backoff) } catch (ie: InterruptedException) { break }
            }
        }
        status("Stopped")
    }

    private fun execute(acc: FarmAccessibilityService, d: Decision, frame: Bitmap) {
        val sx = frame.width / d.imageWidth.toFloat()
        val sy = frame.height / d.imageHeight.toFloat()
        for (action in d.actions) {
            if (!BotService.running || BotService.paused) return
            if (FarmAccessibilityService.foregroundPackage != Prefs.HAYDAY_PACKAGE) return
            when (action) {
                is Action.Tap -> {
                    val x = action.x * sx
                    val y = action.y * sy
                    repeat(action.repeat) {
                        if (!BotService.running) return
                        val jx = x + jitter()
                        val jy = y + jitter()
                        if (!acc.tap(jx, jy)) runCatching { Root.tap(jx, jy) }
                        if (action.repeat > 1) sleep(120 + Random.nextLong(80))
                    }
                }
                is Action.ZoomOut -> zoomOut(acc)
                is Action.Swipe -> {
                    val pts = action.points.map { PointF(it.x * sx + jitter(), it.y * sy + jitter()) }
                    acc.swipe(pts)
                }
            }
            sleep(350 + Random.nextLong(300))
        }
    }

    /**
     * One step of the local loop. Returns true if it handled this turn,
     * false if the AI should take over (no fields visible, a menu didn't open, or it's time to sell).
     */
    private fun localStep(acc: FarmAccessibilityService, frame: Bitmap, sellEnabled: Boolean): Boolean {
        val w = frame.width
        val h = frame.height

        // A dialog or the shop is open (no field block visible): close it, or let the AI handle it.
        // Nothing else is ever tapped unless the screen looks like the plain farm.
        val quick = LocalFarm.scan(frame)
        if (quick.ripe.size > 150) {
            DebugShots.log(service, "not the farm view (ripe=${quick.ripe.size}); not tapping fields")
            val close = LocalFarm.findCloseButton(frame)
            if (close != null) {
                acc.tap(close.x, close.y); sleep(1000)
                if (System.currentTimeMillis() - lastHarvestAt < 8000 && sellEnabled) {
                    siloFull = true
                    DebugShots.log(service, "window right after harvest = silo full -> selling first")
                    zoomOut(acc); switchGoal(Goal.SELL)
                }
                return true
            }
            return false
        }
        if (!quick.hasFields) {
            val close = LocalFarm.findCloseButton(frame)
            if (close != null) {
                status("Closing a window")
                DebugShots.log(service, "close button at $close (ripe=${quick.ripe.size})")
                acc.tap(close.x, close.y)
                sleep(1000)
                // A window within a few seconds of harvesting is "Silo Full": go sell first.
                if (System.currentTimeMillis() - lastHarvestAt < 8000 && sellEnabled) {
                    siloFull = true
                    DebugShots.log(service, "window right after harvest = silo full -> selling first")
                    status("Silo full - selling wheat first")
                    zoomOut(acc); switchGoal(Goal.SELL)
                }
                return true
            }
        }

        // Diamond watchdog: on the plain farm view the diamond counter must never change.
        // Falling snow can flicker behind the digits, so a difference must persist for 3 checks;
        // while it's unconfirmed the bot does nothing at all.
        val quiet = System.currentTimeMillis() - lastActionAt > 6000
        if (quick.hasFields && quiet) {
            val sig = LocalFarm.diamondSignature(frame)
            val base = diamondSig
            val diff = if (base != null) LocalFarm.signatureDiff(base, sig) else 0
            if (base != null && diff > 8) {
                diamondSuspect++
                DebugShots.log(service, "diamond counter looks different (diff=$diff, check $diamondSuspect/3)")
                if (diamondSuspect >= 3) {
                    DebugShots.shot(service, "diamonds_changed", frame, quick)
                    BotService.paused = true
                    status("PAUSED: diamonds changed?")
                    diamondSuspect = 0
                    diamondSig = null
                    return true
                }
                status("Checking the diamond counter…")
                sleep(1500)
                return true
            }
            diamondSuspect = 0
            diamondSig = sig
        }

        // Keep the field block in the middle of the screen (zooming and drags can move the map).
        val fbox = LocalFarm.fieldBox(frame)
        val centre = fbox?.let { val v = viewBox(it); PointF(v.centerX(), v.centerY()) }
        val offCentre = centre != null &&
            (centre.x !in w * 0.3f..w * 0.7f || centre.y !in h * 0.3f..h * 0.7f)
        if (!offCentre) centerAttempts = 0
        if (centre != null && offCentre && centerAttempts < 4) {
            centerAttempts++
            val target = PointF(w / 2f, h / 2f)
            // Grab the map at the field block (clamped inside the screen) and pull it to the middle.
            val from = PointF(centre.x.coerceIn(w * 0.15f, w * 0.85f), centre.y.coerceIn(h * 0.15f, h * 0.85f))
            val to = PointF(
                (from.x + (target.x - centre.x)).coerceIn(w * 0.1f, w * 0.9f),
                (from.y + (target.y - centre.y)).coerceIn(h * 0.1f, h * 0.9f),
            )
            status("Centring the fields")
            DebugShots.log(service, "centre fields: centre=$centre pan $from -> $to")
            acc.pan(from, to)
            lastActionAt = System.currentTimeMillis()
            diamondSig = null // the background behind the counter moved
            sleep(1200)
            return true
        }

        // Keep the zoom locked (it can drift when the user or a gesture changes it).
        // (Zoom is locked once at start; re-measuring during play was unreliable when menus cover fields.)

        val scan = LocalFarm.scan(frame)

        if (!scan.hasFields) {
            if (localMisses == 0) {
                DebugShots.log(service, "no fields: ripe=${scan.ripe.size} empty=${scan.empty.size} growing=${scan.growing.size}")
                DebugShots.shot(service, "nofields", frame, scan)
            }
            localMisses++
            if (localMisses >= 3) { localMisses = 0; status("Fields not visible, asking AI"); return false }
            status("Looking for fields…")
            sleep(1500)
            return true
        }
        localMisses = 0

        if (siloFull && scan.ripe.isNotEmpty() && scan.empty.isEmpty()) {
            if (sellEnabled && System.currentTimeMillis() >= sellRetryAt) {
                status("Silo full - selling wheat first")
                zoomOut(acc); switchGoal(Goal.SELL)
                return true
            }
            val secs = ((sellRetryAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            status("Silo + shop full - waiting for buyers (${secs}s)")
            sleep(4000)
            return true
        }
        if (scan.ripe.isNotEmpty() && !siloFull) {
            status("Harvesting (${scan.ripe.size} ripe spots)")
            val target = LocalFarm.densestTarget(scan.ripe, w)
            lastActionAt = System.currentTimeMillis()
            val tapOk = acc.tap(target.x, target.y)
            sleep(700)
            val menu = service.capture() ?: return true
            TrainCollector.offer(service, menu, "after_tap_ripe", force = true)
            val expected = LocalFarm.expectedSickle(target, w, h)
            // If the SEED menu opened, that field wasn't ripe: never drag anything from this menu.
            val seedMenu = LocalFarm.isSeedMenuOpen(menu, target)
            val sickle = if (seedMenu) null else LocalFarm.findNear(menu, expected, 0.06f, LocalFarm.isSickle)
            if (seedMenu) {
                // The "ripe" spot was the yellow pointer of a seed menu (or an empty field):
                // the seed menu is open, so use it to plant right away.
                val seedAt = wheatSeedIn(menu, target)
                val emptySpots = sweepPoints(scan.empty, frame)
                DebugShots.log(service, "harvest tap opened the seed menu -> planting instead (seed=$seedAt empty=${scan.empty.size})")
                if (seedAt != null && emptySpots.isNotEmpty()) {
                    acc.swipe(LocalFarm.dragPath(seedAt, emptySpots, w))
                    lastActionAt = System.currentTimeMillis()
                    sleep(900)
                    val after = service.capture()?.let { LocalFarm.scan(it) }
                    if (after == null || after.empty.size > scan.empty.size * 2 / 3) {
                        seedCache.remove(areaKey(target, w, h)) // wrong spot: ask the AI again next time
                        DebugShots.log(service, "seed drag didn't plant (empty ${scan.empty.size} -> ${after?.empty?.size}), forgetting cached seed spot")
                    }
                    return true
                }
                return menuFailed()
            }
            // The grey-pixel centre sits on the blade tip, which the game ignores;
            // only use it to confirm the menu opened, and grab the sickle at the measured spot.
            val grab = if (sickle != null) sickleCandidate(expected, sickle, w, h) else expected
            val path = if (sickle != null) LocalFarm.dragPath(grab, sweepPoints(scan.ripe, frame), w) else emptyList()
            DebugShots.log(service, "harvest: frame ${w}x$h ripe=${scan.ripe.size} tap=$target tapOk=$tapOk expected=$expected sickle=$sickle pathPts=${path.size}")
            DebugShots.shot(service, "harvest", menu, scan,
                mapOf("tap" to target, "expected sickle" to expected, "sickle" to sickle), path)
            if (sickle == null) return menuFailed()
            menuFails = 0
            val swipeOk = acc.swipe(path)
            lastActionAt = System.currentTimeMillis()
            sleep(900)
            lastHarvestAt = System.currentTimeMillis()
            val afterFrame = service.capture()
            // A window right after harvesting is Hay Day's "Silo Full": close it (never "Upgrade now")
            // and go sell wheat to make room.
            if (afterFrame != null && !LocalShop.isShopOpen(afterFrame)) {
                LocalFarm.findCloseButton(afterFrame)?.let { x ->
                    TrainCollector.offer(service, afterFrame, "silo_full", force = true)
                    acc.tap(x.x, x.y)
                    sleep(800)
                    siloFull = true
                    DebugShots.log(service, "silo full after harvesting -> selling first")
                    status("Silo full - selling wheat first")
                    if (prefs.getBoolean(Prefs.SELL_ENABLED, true)) { zoomOut(acc); switchGoal(Goal.SELL) }
                    return true // next turn starts from a fresh screenshot
                }
            }
            val after = afterFrame?.let { LocalFarm.scan(it) }
            val worked = after != null && after.ripe.size <= scan.ripe.size / 2
            learn("sickle", worked, SICKLE_CANDIDATES)
            DebugShots.log(service, "harvest swipe ok=$swipeOk ripe ${scan.ripe.size} -> ${after?.ripe?.size} worked=$worked grab#${prefs.getInt("learn_sickle", 0)}")
            if (worked) { harvestedSinceSell = true; harvestsSinceSell++ }
            sleep(900)
            return true
        }

        if (scan.empty.isNotEmpty()) {
            status("Planting (${scan.empty.size} empty spots)")
            val target = LocalFarm.densestTarget(scan.empty, w)
            lastActionAt = System.currentTimeMillis()
            val tapOk = acc.tap(target.x, target.y)
            sleep(700)
            val menu = service.capture() ?: return true
            TrainCollector.offer(service, menu, "after_tap_empty", force = true)
            val expected = LocalFarm.expectedSeed(target, w, h)
            // Only drag a seed if the seed menu really opened (not a timer pop-up or the sickle).
            val seed = if (!LocalFarm.isSeedMenuOpen(menu, target)) null else wheatSeedIn(menu, target)
            val grab = seed ?: expected
            val path = if (seed != null) LocalFarm.dragPath(grab, sweepPoints(scan.empty, frame), w) else emptyList()
            DebugShots.log(service, "plant: frame ${w}x$h empty=${scan.empty.size} tap=$target tapOk=$tapOk expected=$expected seed=$seed pathPts=${path.size}")
            DebugShots.shot(service, "plant", menu, scan,
                mapOf("tap" to target, "expected seed" to expected, "seed" to seed), path)
            if (seed == null) return menuFailed()
            menuFails = 0
            val swipeOk = acc.swipe(path)
            lastActionAt = System.currentTimeMillis()
            sleep(800)
            val after = service.capture()?.let { LocalFarm.scan(it) }
            val worked = after != null && after.empty.size <= scan.empty.size * 2 / 3
            if (!worked) seedCache.remove(areaKey(target, w, h)) // ask again next time
            DebugShots.log(service, "plant swipe ok=$swipeOk empty ${scan.empty.size} -> ${after?.empty?.size} worked=$worked grab#${prefs.getInt("learn_seed", 0)}")
            sleep(1500)
            return true
        }

        // Everything is growing.
        if (sellEnabled && harvestsSinceSell >= SELL_EVERY_HARVESTS) {
            status("Time to sell")
            zoomOut(acc)
            switchGoal(Goal.SELL)
            return false
        }
        status("${scan.growing.size} growing spots, checking every 4 s")
        sleep(4000)
        return true
    }

    /**
     * Sells in the roadside shop with fixed button positions: for each crate, tap it;
     * on the New Sale screen pick wheat (quantity 10), press "<<" for the minimum price,
     * tick the free advert, and Put on sale. Sold crates are tapped to collect coins.
     * Returns false if the shop isn't open (the AI then opens it).
     */
    private val saleVision by lazy {
        VisionClient(
            prefs.getString(Prefs.API_KEY, "") ?: "",
            prefs.getString(Prefs.MODEL, Prefs.DEFAULT_MODEL) ?: Prefs.DEFAULT_MODEL
        )
    }

    private fun localSell(acc: FarmAccessibilityService, frame: Bitmap): Boolean {
        fun tapAt(p: PointF, f: Bitmap) { val q = LocalShop.px(p, f); acc.tap(q.x, q.y) }

        if (LocalShop.isNewSaleOpen(frame)) {         // left over from earlier: close it
            tapAt(LocalShop.SALE_CLOSE, frame); sleep(1000); return true
        }
        if (!LocalShop.isShopOpen(frame)) return false
        TrainCollector.offer(service, frame, "shop", force = true)

        // About 10 extra wheat per harvest of this farm, so list one crate per harvest (at least 1).
        val toList = if (siloFull) 10 else harvestsSinceSell.coerceIn(1, 10)
        var listed = 0
        var advertised = false
        status("Selling: up to $toList crate(s)")
        DebugShots.log(service, "shop open, listing up to $toList crate(s)")

        for (crate in LocalShop.CRATES) {
            if (!BotService.running || BotService.paused || listed >= toList) break
            var f = service.capture() ?: break
            tapAt(crate, f); sleep(900)
            f = service.capture() ?: break
            if (LocalShop.isShopOpen(f)) {
                // Sold crate: the tap collected the coins; tap again to start a new sale there.
                tapAt(crate, f); sleep(900)
                f = service.capture() ?: break
            }
            if (LocalShop.isNewSaleOpen(f)) {
                TrainCollector.offer(service, f, "sale_screen", force = true)
                if (!LocalShop.firstItemIsWheat(f)) {
                    DebugShots.log(service, "no wheat in the silo list, stop selling")
                    DebugShots.shot(service, "sell_nowheat", f, null)
                    tapAt(LocalShop.SALE_CLOSE, f); sleep(900)
                    break
                }
                // Read how much wheat is in the silo and keep the reserve.
                val keep = prefs.getInt(Prefs.KEEP_IN_SILO, Prefs.DEFAULT_KEEP_IN_SILO)
                val inSilo = runCatching { saleVision.readNumber(LocalShop.firstItemCountCrop(f)) }.getOrNull()
                val canSell = if (inSilo == null) 0 else (inSilo - keep).coerceAtMost(10)
                DebugShots.log(service, "silo wheat=$inSilo keep=$keep -> can sell $canSell")
                if (canSell < 1) {
                    status("Silo has ${inSilo ?: "?"} wheat, keeping $keep - not selling")
                    tapAt(LocalShop.SALE_CLOSE, f); sleep(900)
                    break
                }
                tapAt(LocalShop.FIRST_ITEM, f); sleep(500)       // wheat, quantity defaults to 10
                repeat(10 - canSell) { tapAt(LocalShop.QTY_MINUS, f); sleep(150) }   // lower quantity to keep the reserve
                tapAt(LocalShop.PRICE_MIN, f); sleep(400)        // price straight to minimum
                val g = service.capture() ?: break
                if (!advertised && !LocalShop.advertCostsDiamonds(g)) {
                    tapAt(LocalShop.ADVERTISE, g); sleep(400)
                    advertised = true
                }
                val h = service.capture() ?: break
                DebugShots.shot(service, "sell_before_put", h, null)
                tapAt(LocalShop.PUT_ON_SALE, h); sleep(1200)
                listed++
                DebugShots.log(service, "listed crate ${listed}/$toList (advert=$advertised)")
            } else {
                // Some other window (e.g. Edit Sale on a crate already listed): close it.
                LocalFarm.findCloseButton(f)?.let { acc.tap(it.x, it.y); sleep(900) }
            }
        }

        // Close the shop and go back to farming.
        service.capture()?.let { f -> if (LocalShop.isShopOpen(f)) { tapAt(LocalShop.SHOP_CLOSE, f); sleep(1000) } }
        status("Sold $listed crate(s)")
        if (listed > 0) {
            siloFull = false
            sellRetryAt = 0L
        } else if (siloFull) {
            sellRetryAt = System.currentTimeMillis() + 120_000 // shop full: check again in 2 min
            DebugShots.log(service, "silo full but no free crate in the shop; retrying in 2 min")
        }
        harvestedSinceSell = false
        harvestsSinceSell = 0
        switchGoal(Goal.FARM)
        return true
    }

    // ---------- wheat seed location ----------

    /** Seed menu layout depends on where the field was tapped: remember the offset per screen area. */
    private val seedCache = HashMap<Int, PointF>()
    private fun areaKey(tap: PointF, w: Int, h: Int) = (tap.x / w * 4).toInt() * 10 + (tap.y / h * 4).toInt()

    /**
     * Where the WHEAT seed is in the open seed menu. Uses the remembered offset for this screen area
     * if the wheat icon is still there; otherwise asks the AI (one call) and remembers the answer.
     * Never returns a "+" button (the AI is told to avoid them).
     */
    private fun wheatSeedIn(menu: Bitmap, tap: PointF): PointF? {
        val w = menu.width; val h = menu.height
        val key = areaKey(tap, w, h)
        seedCache[key]?.let { off ->
            val p = PointF(tap.x + off.x * w, tap.y + off.y * h)
            if (LocalFarm.findNear(menu, p, 0.025f, LocalFarm.isWheatIcon) != null) return p
        }
        val aiPoint = runCatching {
            saleVision.locate(menu, "the WHEAT seed icon (golden wheat stalks with a small number badge next to it) in the open seed menu - NOT a round yellow '+' button, NOT corn, NOT carrot, NOT soybean, NOT sugarcane")
        }.getOrNull() ?: return null
        // The AI's point can be ~30 px off; snap it to the centre of the wheat-gold pixels nearby.
        val found = LocalFarm.findNear(menu, aiPoint, 0.035f, LocalFarm.isWheatGold) ?: aiPoint
        seedCache[key] = PointF((found.x - tap.x) / w, (found.y - tap.y) / h)
        DebugShots.log(service, "AI located wheat seed at $aiPoint, snapped to $found (tap $tap), cached for this area")
        DebugShots.shot(service, "seed_located", menu, null, mapOf("AI seed" to aiPoint, "seed" to found, "tap" to tap))
        return found
    }

    // ---------- self-learning ----------

    /** Grab points to try for the sickle: measured offset, detected blade centre, between, a bit lower, a bit left. */
    private fun sickleCandidate(expected: PointF, found: PointF, w: Int, h: Int): PointF =
        when (prefs.getInt("learn_sickle", 0) % SICKLE_CANDIDATES) {
            0 -> expected
            1 -> found
            2 -> PointF((expected.x + found.x) / 2, (expected.y + found.y) / 2)
            3 -> PointF(expected.x, expected.y + h * 0.025f)
            else -> PointF(expected.x - w * 0.02f, expected.y + h * 0.01f)
        }

    /** Grab points to try for the seed: detected icon centre, measured offset, between, a bit lower. */
    private fun seedCandidate(expected: PointF, found: PointF, w: Int, h: Int): PointF =
        when (prefs.getInt("learn_seed", 0) % SEED_CANDIDATES) {
            0 -> found
            1 -> expected
            2 -> PointF((expected.x + found.x) / 2, (expected.y + found.y) / 2)
            else -> PointF(found.x, found.y + h * 0.02f)
        }

    /**
     * Keeps the grab point that works. Two misses in a row with the same choice -> try the next one.
     * The winning choice is saved, so the bot starts with it next time.
     */
    private fun learn(what: String, worked: Boolean, options: Int) {
        val key = "learn_$what"
        val missKey = "learn_${what}_miss"
        if (worked) { prefs.edit().putInt(missKey, 0).apply(); return }
        val misses = prefs.getInt(missKey, 0) + 1
        if (misses >= 2) {
            val next = (prefs.getInt(key, 0) + 1) % options
            prefs.edit().putInt(key, next).putInt(missKey, 0).apply()
            DebugShots.log(service, "learning: $what grab point didn't work twice, switching to option #$next")
        } else {
            prefs.edit().putInt(missKey, misses).apply()
        }
    }

    /**
     * Every field spot ever seen (relative to the field block's centre) is remembered, so a sweep
     * also covers fields hidden behind a pop-up right now. Sweeping over growing fields is harmless.
     */
    private fun sweepPoints(current: List<PointF>, frame: Bitmap): List<PointF> {
        val c = LocalFarm.fieldCentre(frame) ?: return current
        val w = frame.width; val h = frame.height
        val cell = w * 0.012f
        LocalFarm.scan(frame).let { sc ->
            for (p in sc.ripe + sc.empty + sc.growing) {
                fieldMap += Pair(((p.x - c.x) / cell).toInt(), ((p.y - c.y) / cell).toInt())
            }
        }
        if (fieldMap.size > 400) fieldMap.clear()
        val remembered = fieldMap.map { PointF(c.x + it.first * cell, c.y + it.second * cell) }
            .filter { it.x in w * 0.12f..w * 0.86f && it.y in h * 0.16f..h * 0.84f }
        // Current targets first-class; remembered spots fill the gaps.
        return current + remembered.filter { r -> current.none { kotlin.math.hypot(it.x - r.x, it.y - r.y) < cell * 2 } }
    }

    /** The sickle/seed menu didn't appear where expected. After two misses, let the AI look. */
    private fun menuFailed(): Boolean {
        menuFails++
        if (menuFails >= 2) { menuFails = 0; status("Menu not found, asking AI"); return false }
        status("Menu not found, retrying")
        sleep(1200)
        return true
    }

    /**
     * SURVEY step: the model lists every ripe and empty field before anything is touched.
     * Hidden fields -> pan/zoom and look again (up to 3 times).
     * Work found -> FARM with the full list. Nothing to do -> sell or wait for crops.
     */
    private fun handleSurvey(acc: FarmAccessibilityService, d: Decision, frame: Bitmap, sellEnabled: Boolean) {
        val ripe = d.ripeFields.size
        val empty = d.emptyFields.size

        if ((d.fieldsHidden || d.screen == "popup") && d.actions.isNotEmpty() && surveyRetries < 3) {
            surveyRetries++
            status("Survey: bringing all fields into view")
            execute(acc, d, frame)
            sleep(1500)
            return
        }
        surveyRetries = 0

        status("Survey: $ripe ripe, $empty empty, ${d.growingCount} growing")
        if (ripe > 0 || empty > 0) {
            fun list(pts: List<PointF>) = pts.joinToString(" ") { "(${it.x.toInt()},${it.y.toInt()})" }
            surveyText = buildString {
                append("SURVEY FOUND: $ripe ripe field(s)")
                if (ripe > 0) append(" at ${list(d.ripeFields)}")
                append("; $empty empty field(s)")
                if (empty > 0) append(" at ${list(d.emptyFields)}")
                append(". Harvest ALL ripe ones first, then plant ALL empty ones (including the ones you just harvested).")
            }
            sleep(200)
            switchGoal(Goal.FARM)
            return
        }

        // Nothing to harvest or plant right now.
        if (sellEnabled && harvestedSinceSell) {
            switchGoal(Goal.SELL)
            return
        }
        waitWithCountdown(d.nextCheckSeconds.coerceIn(10, 900), "${d.growingCount} fields growing")
        zoomOut(acc)
        stepsInGoal = 0
    }

    // ---------- view: fields AND roadside shop on screen together ----------

    /** Shop position relative to the field block, in units of the block's width (zoom-independent). */
    private fun shopRel(): PointF? =
        if (prefs.contains("shop_dx")) PointF(prefs.getFloat("shop_dx", 0f), prefs.getFloat("shop_dy", 0f)) else null

    private fun shopOnScreen(box: android.graphics.RectF): PointF? = shopRel()?.let {
        PointF(box.centerX() + it.x * box.width(), box.centerY() + it.y * box.width())
    }

    /** Box around the fields and the shop (with room for the stall itself). */
    private fun viewBox(box: android.graphics.RectF): android.graphics.RectF {
        val u = android.graphics.RectF(box)
        shopOnScreen(box)?.let { sp ->
            val pad = box.width() * 0.28f
            u.union(sp.x - pad, sp.y - pad, sp.x + pad, sp.y + pad)
        }
        return u
    }

    /** Ask the AI once where the shop is, and remember it relative to the fields. */
    private fun learnShop(frame: Bitmap, box: android.graphics.RectF): Boolean {
        val sp = runCatching {
            saleVision.locate(frame, "the ROADSIDE SHOP: a small wooden market stall with a red-and-white striped awning, usually beside the road")
        }.getOrNull() ?: return false
        val bw = box.width().coerceAtLeast(1f)
        prefs.edit().putFloat("shop_dx", (sp.x - box.centerX()) / bw).putFloat("shop_dy", (sp.y - box.centerY()) / bw).apply()
        DebugShots.log(service, "learned shop position $sp relative to fields $box")
        return true
    }

    /**
     * Zoom and pan until the field block AND the roadside shop fit on screen together
     * (the combined area about 50-78% of the screen), centred. Called at start and after selling.
     */
    private fun zoomOut(acc: FarmAccessibilityService) {
        lastActionAt = System.currentTimeMillis()
        diamondSig = null
        fieldMap.clear() // positions are relative to the zoom level

        // Fingers moving together = zoom OUT, always (the old "flip" learning misfired and zoomed in).
        val flip = false
        prefs.edit().remove("zoom_flip").apply()
        var noEffect = 0
        for (step in 0 until 10) {
            val f1 = service.capture() ?: return
            val b1 = LocalFarm.fieldBox(f1)
            sleep(300)
            val f2 = service.capture() ?: return
            val b2 = LocalFarm.fieldBox(f2)
            val w = f2.width; val h = f2.height
            if (b1 == null || b2 == null) {
                if (b1 == null && b2 == null && step == 0) {
                    status("View: looking for the fields"); acc.pinch(inward = !flip, strength = 0.25f); sleep(700); continue
                }
                return
            }
            // Two frames must agree (menus and animations disturb the measurement).
            if (kotlin.math.abs(b1.width() - b2.width()) > w * 0.05f) { sleep(400); continue }
            val box = b2

            if (shopRel() == null && !learnShop(f2, box)) {
                status("View: zooming out to find the shop")
                acc.pinch(inward = !flip, strength = 0.2f); sleep(700); continue
            }

            val v = viewBox(box)
            val fill = maxOf(v.width() / w, v.height() / h)
            val tooBig = fill > 0.78f
            val tooSmall = fill < 0.50f
            if (tooBig || tooSmall) {
                status(if (tooBig) "View: zooming out (shop + fields)" else "View: zooming in (shop + fields)")
                val strength = (kotlin.math.abs(fill - 0.65f) * 0.6f).coerceIn(0.12f, 0.28f)
                acc.pinch(inward = tooBig != flip, strength = strength)
                sleep(700)
                val after = service.capture()?.let { LocalFarm.fieldBox(it) } ?: continue
                val va = viewBox(after)
                val fillAfter = maxOf(va.width() / w, va.height() / h)
                if (kotlin.math.abs(fillAfter - fill) < 0.01f) {
                    if (++noEffect >= 3) { DebugShots.log(service, "pinch has no effect, keeping zoom"); return }
                    continue
                }
                noEffect = 0
                continue
            }
            // Right size: centre the fields + shop on screen.
            val dx = w / 2f - v.centerX(); val dy = h / 2f - v.centerY()
            if (kotlin.math.abs(dx) > w * 0.06f || kotlin.math.abs(dy) > h * 0.08f) {
                status("View: centring shop + fields")
                val from = PointF(box.centerX().coerceIn(w * 0.2f, w * 0.8f), box.centerY().coerceIn(h * 0.2f, h * 0.8f))
                acc.pan(from, PointF((from.x + dx).coerceIn(w * 0.1f, w * 0.9f), (from.y + dy).coerceIn(h * 0.1f, h * 0.9f)))
                sleep(700)
                continue
            }
            status("View locked: shop + fields on screen")
            DebugShots.log(service, "view locked: fill=$fill box=$box shop=${shopOnScreen(box)}")
            return
        }
    }

    /** Opens the roadside shop by tapping its remembered position (no AI needed). */
    private fun openShopLocally(acc: FarmAccessibilityService, frame: Bitmap): Boolean {
        val box = LocalFarm.fieldBox(frame) ?: return false
        val sp = shopOnScreen(box) ?: return false
        if (sp.x !in frame.width * 0.05f..frame.width * 0.95f || sp.y !in frame.height * 0.1f..frame.height * 0.9f) return false
        status("Opening the shop")
        acc.tap(sp.x, sp.y)
        lastActionAt = System.currentTimeMillis()
        sleep(1200)
        val f = service.capture() ?: return true
        if (!LocalShop.isShopOpen(f)) {
            DebugShots.log(service, "shop tap at $sp didn't open the shop; will relearn")
            prefs.edit().remove("shop_dx").remove("shop_dy").apply()
            return false
        }
        return true
    }

    private fun switchGoal(next: Goal) {
        goal = next
        stepsInGoal = 0
        history.addLast("--- switched goal to ${next.name} ---")
        while (history.size > HISTORY) history.removeFirst()
    }

    private fun jitter() = Random.nextInt(-3, 4).toFloat()

    private fun remember(d: Decision) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val acts = d.actions.joinToString(", ") {
            when (it) {
                is Action.Tap -> "tap(${it.x.toInt()},${it.y.toInt()})" + if (it.repeat > 1) "x${it.repeat}" else ""
                is Action.ZoomOut -> "zoom_out"
                is Action.Swipe -> "swipe(${it.points.size} pts)"
            }
        }.ifEmpty { "no action" }
        history.addLast("[$time] ${goal.name} ${d.screen}: ${d.note} -> $acts" + if (d.goalDone) " [goal done]" else "")
        while (history.size > HISTORY) history.removeFirst()
    }

    private fun waitWithCountdown(seconds: Int, note: String) {
        for (left in seconds downTo 1) {
            if (!BotService.running || BotService.paused) return
            status("Waiting ${left / 60}:${"%02d".format(left % 60)} — $note")
            sleep(1000)
        }
    }

    /** Counts API calls per calendar day against the user's limit. */
    private fun takeBudget(): Boolean {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val max = prefs.getInt(Prefs.MAX_CALLS, Prefs.DEFAULT_MAX_CALLS)
        var count = if (prefs.getString(Prefs.CALLS_DAY, "") == today) prefs.getInt(Prefs.CALLS_COUNT, 0) else 0
        if (count >= max) return false
        count++
        prefs.edit().putString(Prefs.CALLS_DAY, today).putInt(Prefs.CALLS_COUNT, count).apply()
        return true
    }

    private fun status(s: String) { BotService.status = s }

    private fun sleep(ms: Long) = Thread.sleep(ms)
}

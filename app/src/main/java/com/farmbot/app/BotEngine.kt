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
    }

    private val prefs = Prefs.get(service)
    private val history = ArrayDeque<String>()
    private var consecutiveErrors = 0

    fun run() {
        val vision = VisionClient(
            prefs.getString(Prefs.API_KEY, "") ?: "",
            prefs.getString(Prefs.MODEL, Prefs.DEFAULT_MODEL) ?: Prefs.DEFAULT_MODEL
        )
        val crop = prefs.getString(Prefs.CROP, Prefs.DEFAULT_CROP) ?: Prefs.DEFAULT_CROP

        while (BotService.running) {
            try {
                if (BotService.paused) { status("Paused"); sleep(1000); continue }

                val acc = FarmAccessibilityService.instance
                if (acc == null) { status("Accessibility service is off"); sleep(3000); continue }

                // Never act in another app.
                if (FarmAccessibilityService.foregroundPackage != Prefs.HAYDAY_PACKAGE) {
                    status("Waiting for Hay Day to be on screen")
                    sleep(3000); continue
                }

                if (!takeBudget()) { status("Daily API limit reached, waiting"); sleep(60_000); continue }

                val frame = service.capture()
                if (frame == null) { status("No screenshot yet"); sleep(1000); continue }

                status("Looking at the screen…")
                val decision = vision.decide(frame, crop, history.toList())
                consecutiveErrors = 0
                Dataset.save(service, frame, decision.raw)
                remember(decision)
                Log.i(TAG, "${decision.screen}: ${decision.note} (${decision.actions.size} actions)")

                if (decision.screen == "not_hayday") { sleep(5000); continue }

                if (decision.actions.isEmpty()) {
                    waitWithCountdown(decision.nextCheckSeconds.coerceIn(5, 900), decision.note)
                    continue
                }

                status(decision.note.ifEmpty { "Acting" })
                execute(acc, decision, frame)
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
                    val x = action.x * sx + jitter()
                    val y = action.y * sy + jitter()
                    if (!acc.tap(x, y)) runCatching { Root.tap(x, y) }
                }
                is Action.Swipe -> {
                    val pts = action.points.map { PointF(it.x * sx + jitter(), it.y * sy + jitter()) }
                    acc.swipe(pts)
                }
            }
            sleep(350 + Random.nextLong(300))
        }
    }

    private fun jitter() = Random.nextInt(-3, 4).toFloat()

    private fun remember(d: Decision) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val acts = d.actions.joinToString(", ") {
            when (it) {
                is Action.Tap -> "tap(${it.x.toInt()},${it.y.toInt()})"
                is Action.Swipe -> "swipe(${it.points.size} pts)"
            }
        }.ifEmpty { "no action" }
        history.addLast("[$time] ${d.screen}: ${d.note} -> $acts")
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

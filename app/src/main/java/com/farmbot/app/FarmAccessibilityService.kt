package com.farmbot.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Performs taps and swipes, tracks which app is in front, and shows a small
 * status/pause box on top of the game.
 */
class FarmAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: FarmAccessibilityService? = null

        /** Package of the app currently in front (from window events). */
        @Volatile
        var foregroundPackage: String = ""
    }

    private val main = Handler(Looper.getMainLooper())
    private val version by lazy { "v" + Prefs.version(this).replace(" · build ", "·b") }
    private var overlay: LinearLayout? = null
    private var statusText: TextView? = null
    private var pauseButton: TextView? = null

    private val overlayTick = object : Runnable {
        override fun run() {
            val running = BotService.running
            overlay?.visibility = if (running) android.view.View.VISIBLE else android.view.View.GONE
            statusText?.text = "FB ${version} · " + BotService.status
            pauseButton?.text = if (BotService.paused) "▶" else "⏸"
            main.postDelayed(this, 1000)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        showOverlay()
        main.post(overlayTick)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // Ignore our own overlay and system UI (notification shade, etc.).
        if (pkg == packageName || pkg == "com.android.systemui") return
        foregroundPackage = pkg
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        main.removeCallbacks(overlayTick)
        overlay?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        overlay = null
        super.onDestroy()
    }

    // ---------- gestures ----------

    fun tap(x: Float, y: Float): Boolean = gesture(listOf(PointF(x, y)), 70)

    /** Drag through the points in order, keeping the finger down the whole time. */
    fun swipe(points: List<PointF>): Boolean {
        if (points.size < 2) return points.firstOrNull()?.let { tap(it.x, it.y) } ?: false
        var length = 0f
        for (i in 1 until points.size) {
            length += Math.hypot(
                (points[i].x - points[i - 1].x).toDouble(),
                (points[i].y - points[i - 1].y).toDouble()
            ).toFloat()
        }
        // About 1.1 px per ms: fast, but slow enough for the game to register every field.
        val duration = (length / 1.1f).toLong().coerceIn(350L, 20_000L)
        return gesture(points, duration)
    }

    /** Drag the map (no press-and-hold, so nothing gets picked up). */
    fun pan(from: PointF, to: PointF): Boolean {
        val path = Path().apply { moveTo(from.x, from.y); lineTo(to.x, to.y) }
        return runGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 500)).build(), 500
        )
    }

    /**
     * Two-finger pinch toward the screen centre, which zooms the farm out.
     * Fingers start near opposite corners and end close together.
     */
    fun pinchZoomOut(): Boolean {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val dx = w * 0.30f
        val dy = h * 0.30f
        val gap = 30f

        val a = Path().apply { moveTo(cx - dx, cy - dy); lineTo(cx - gap, cy - gap) }
        val b = Path().apply { moveTo(cx + dx, cy + dy); lineTo(cx + gap, cy + gap) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(a, 0, 450))
            .addStroke(GestureDescription.StrokeDescription(b, 0, 450))
            .build()
        return runGesture(gesture, 450)
    }

    /**
     * Two-finger pinch around the screen centre.
     * inward = fingers move together (normally zooms OUT); otherwise they spread (zooms IN).
     * strength = how far each finger travels, as a fraction of the screen.
     */
    fun pinch(inward: Boolean, strength: Float): Boolean {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val cx = w / 2f; val cy = h / 2f
        val near = 0.06f
        val far = (near + strength).coerceAtMost(0.40f)
        val (from, to) = if (inward) far to near else near to far
        val a = Path().apply { moveTo(cx - w * from, cy - h * from); lineTo(cx - w * to, cy - h * to) }
        val b = Path().apply { moveTo(cx + w * from, cy + h * from); lineTo(cx + w * to, cy + h * to) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(a, 0, 700))
            .addStroke(GestureDescription.StrokeDescription(b, 0, 700))
            .build()
        return runGesture(gesture, 700)
    }

    private fun runGesture(gesture: GestureDescription, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val dispatched = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                ok = true; latch.countDown()
            }

            override fun onCancelled(g: GestureDescription?) {
                latch.countDown()
            }
        }, main)
        if (!dispatched) return false
        latch.await(durationMs + 3000, TimeUnit.MILLISECONDS)
        return ok
    }

    /**
     * Single-finger gesture through [points]. For drags the finger first rests on the
     * start point for a moment (like a real press on the sickle/seed), then moves.
     */
    private fun gesture(points: List<PointF>, durationMs: Long): Boolean {
        val start = points[0]
        if (points.size == 1 || android.os.Build.VERSION.SDK_INT < 26) {
            val path = Path().apply {
                moveTo(start.x, start.y)
                for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
            }
            return runGesture(
                GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build(),
                durationMs
            )
        }
        // 1) press and hold on the start point (a tiny 1 px move keeps the path non-empty)
        val hold = Path().apply { moveTo(start.x, start.y); lineTo(start.x + 1f, start.y + 1f) }
        val pressMs = 150L
        val first = GestureDescription.StrokeDescription(hold, 0, pressMs, true)
        if (!runGesture(GestureDescription.Builder().addStroke(first).build(), pressMs)) return false
        // 2) continue the same finger through the rest of the path
        val move = Path().apply {
            moveTo(start.x + 1f, start.y + 1f)
            for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
        }
        val second = first.continueStroke(move, 0, durationMs, false)
        return runGesture(GestureDescription.Builder().addStroke(second).build(), durationMs)
    }

    // ---------- overlay ----------

    /** A thin one-line strip in the bottom-left corner: "FB v1.2·b25 · status"  ⏸ */
    private fun showOverlay() {
        val wm = getSystemService(WindowManager::class.java)
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.argb(150, 10, 70, 25))
                cornerRadius = 6 * dp
            }
            setPadding((5 * dp).toInt(), (1 * dp).toInt(), (5 * dp).toInt(), (1 * dp).toInt())
            visibility = android.view.View.GONE
        }
        val text = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 8f
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = (170 * dp).toInt()
        }
        val pause = TextView(this).apply {
            setTextColor(Color.YELLOW)
            textSize = 12f
            setPadding((4 * dp).toInt(), (2 * dp).toInt(), (8 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener { BotService.paused = !BotService.paused }
        }
        box.addView(pause)   // fixed position at the left: easy to hit
        box.addView(text)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = (2 * dp).toInt()
            y = (2 * dp).toInt()
        }
        wm.addView(box, params)
        overlay = box
        statusText = text
        pauseButton = pause
    }
}

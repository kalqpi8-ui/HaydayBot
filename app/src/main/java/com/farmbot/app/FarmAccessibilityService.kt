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
    private var overlay: LinearLayout? = null
    private var statusText: TextView? = null
    private var pauseButton: TextView? = null

    private val overlayTick = object : Runnable {
        override fun run() {
            val running = BotService.running
            overlay?.visibility = if (running) android.view.View.VISIBLE else android.view.View.GONE
            statusText?.text = "FarmBot: " + BotService.status.take(60)
            pauseButton?.text = if (BotService.paused) "▶ Resume" else "⏸ Pause"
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
        // About 1.2 px per ms, at least 300 ms, capped well under Android's limit.
        val duration = (length / 1.2f).toLong().coerceIn(300L, 20_000L)
        return gesture(points, duration)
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

    private fun gesture(points: List<PointF>, durationMs: Long): Boolean {
        val path = Path()
        path.moveTo(points[0].x, points[0].y)
        for (i in 1 until points.size) path.lineTo(points[i].x, points[i].y)

        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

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

    // ---------- overlay ----------

    private fun showOverlay() {
        val wm = getSystemService(WindowManager::class.java)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(200, 20, 120, 40))
            setPadding(12, 6, 12, 6)
            visibility = android.view.View.GONE
        }
        val text = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            maxWidth = 520
        }
        val pause = TextView(this).apply {
            setTextColor(Color.YELLOW)
            textSize = 12f
            setPadding(18, 0, 0, 0)
            setOnClickListener { BotService.paused = !BotService.paused }
        }
        box.addView(text)
        box.addView(pause)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = 8
            y = 8
        }
        wm.addView(box, params)
        overlay = box
        statusText = text
        pauseButton = pause
    }
}

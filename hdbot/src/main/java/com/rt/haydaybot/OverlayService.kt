package com.rt.haydaybot

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * The floating bot button shown over the game. A tap opens a small menu (status, Start, Stop,
 * open the full panel). While the menu is open the bot waits, because the menu covers the game.
 * The windows are NOT marked secure: on Android 9 a visible secure window makes every screenshot
 * fail, and the bot lives on screenshots. The button is docked: only a thin strip shows at the left
 * edge; a tap (or mouse hover) slides it out, a second tap opens the menu, then it tucks back in.
 */
class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private var button: View? = null
    private var menu: LinearLayout? = null
    private var status: TextView? = null
    private lateinit var bp: WindowManager.LayoutParams
    private val ui = Handler(Looper.getMainLooper())
    private val pauseFlag: File get() = File(Bridge.home(this), "pause_menu.flag")

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Bridge.app = applicationContext
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        startForeground(8, note())
        pauseFlag.delete()
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        thread { py() }                      // make sure the panel side is up (Start/Stop live there)
        addButton()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        hideMenu()
        button?.let { runCatching { wm.removeView(it) } }
        button = null
        super.onDestroy()
    }

    private fun py() = run {
        if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
        val m = Python.getInstance().getModule("panel_android")
        m.callAttr("start", Bridge.home(this).absolutePath)
        m
    }

    private fun overlayType() =
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private var expanded = false
    private var btnSize = 0
    private val collapseLater = Runnable { if (menu == null) setExpanded(false) }

    /** Docked: only a thin, half-transparent strip of the icon shows at the left edge. Expanded: the whole icon. */
    private fun setExpanded(on: Boolean) {
        val v = button ?: return
        expanded = on
        bp.x = if (on) dp(4f) else -(btnSize * 0.64f).toInt()
        v.alpha = if (on) 1f else 0.6f
        runCatching { wm.updateViewLayout(v, bp) }
        ui.removeCallbacks(collapseLater)
        if (on) ui.postDelayed(collapseLater, 4000)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addButton() {
        val dm = resources.displayMetrics
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        val size = (shortSide * 0.09f).toInt().coerceAtLeast(40)
        btnSize = size
        val v = ImageView(this)
        v.setImageResource(R.drawable.ic_bot)
        v.contentDescription = "HayDay Bot RT menu"
        bp = WindowManager.LayoutParams(
            size, size, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,          // lets the docked icon hang off the left edge
            PixelFormat.TRANSLUCENT
        )
        bp.gravity = Gravity.TOP or Gravity.START
        bp.y = (dm.heightPixels * 0.57f).toInt()         // left edge, in the gap between the game's own buttons
        var downY = 0f; var downX = 0f; var startY = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startY = bp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downY
                    if (abs(dy) > dp(6f) || abs(e.rawX - downX) > dp(6f)) moved = true
                    if (moved) {                         // the button stays on the left edge; a drag only slides it up or down
                        bp.y = (startY + dy).toInt().coerceIn(0, dm.heightPixels - size)
                        runCatching { wm.updateViewLayout(v, bp) }
                        if (menu != null) hideMenu()
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    when {
                        menu != null -> hideMenu()
                        !expanded -> setExpanded(true)   // first tap: slide out
                        else -> showMenu()               // second tap: open the menu
                    }
                }
            }
            true
        }
        v.setOnHoverListener { _, e ->                   // with a real mouse pointer: slide out on hover
            when (e.action) {
                MotionEvent.ACTION_HOVER_ENTER -> if (!expanded) setExpanded(true)
                MotionEvent.ACTION_HOVER_EXIT -> if (menu == null) { ui.removeCallbacks(collapseLater); ui.postDelayed(collapseLater, 1200) }
            }
            false
        }
        wm.addView(v, bp)
        button = v
        setExpanded(false)
    }

    private fun pill(color: Int, radius: Float, stroke: Int = 0): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = radius
        if (stroke != 0) g.setStroke(dp(1f), stroke)
        return g
    }

    private fun mkButton(text: String, bg: Int, stroke: Int = 0, onTap: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.setTextColor(Color.WHITE)
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        b.background = pill(bg, dp(10f).toFloat(), stroke)
        b.minHeight = dp(44f)
        b.setOnClickListener { onTap() }
        return b
    }

    private fun showMenu() {
        runCatching { pauseFlag.writeText("menu") }       // the bot waits while the menu covers the game
        ui.removeCallbacks(collapseLater)                 // stay out while the menu is open
        val dm = resources.displayMetrics
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.background = pill(Color.parseColor("#12281A"), dp(16f).toFloat())
        val pad = dp(12f)
        box.setPadding(pad, pad, pad, pad)

        val title = TextView(this)
        title.text = "HayDay Bot RT"
        title.setTextColor(Color.WHITE)
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        box.addView(title)

        val st = TextView(this)
        st.text = "..."
        st.setTextColor(Color.parseColor("#C7D6CB"))
        st.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        st.maxLines = 2
        st.setPadding(0, dp(4f), 0, dp(8f))
        box.addView(st)
        status = st

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val start = mkButton("Start", Color.parseColor("#2E9B57")) {
            status?.text = "Starting..."
            thread { runCatching { py().callAttr("start_bot") } }
            ui.postDelayed({ hideMenu() }, 600)
        }
        val stop = mkButton("Stop", Color.parseColor("#D8452F")) {
            status?.text = "Stopping..."
            thread { runCatching { py().callAttr("stop_bot") } }
        }
        row.addView(start, lp)
        val lp2 = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        lp2.leftMargin = dp(8f)
        row.addView(stop, lp2)
        box.addView(row)

        val open = mkButton("Open log and settings", Color.TRANSPARENT, Color.parseColor("#3C5A46")) {
            hideMenu()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val lp3 = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp3.topMargin = dp(8f)
        box.addView(open, lp3)

        val close = mkButton("Close menu", Color.TRANSPARENT) { hideMenu() }
        close.setTextColor(Color.parseColor("#9FB3A5"))
        box.addView(close, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val w = (dm.widthPixels * 0.34f).toInt().coerceAtLeast(dp(200f))
        val mp = WindowManager.LayoutParams(
            w, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        mp.gravity = Gravity.TOP or Gravity.START
        val right = bp.x + bp.width + dp(8f)
        mp.x = if (right + w <= dm.widthPixels) right else (bp.x - w - dp(8f)).coerceAtLeast(0)
        mp.y = (bp.y - dm.heightPixels / 4).coerceIn(0, (dm.heightPixels * 0.45f).toInt())
        wm.addView(box, mp)
        menu = box
        refresh()
    }

    private fun refresh() {
        if (menu == null) return
        pauseFlag.setLastModified(System.currentTimeMillis())      // keep the pause alive while the menu is open
        thread {
            val line = runCatching { py().callAttr("status_line").toString() }.getOrDefault("")
            ui.post { if (menu != null && line.isNotEmpty()) status?.text = line }
        }
        ui.postDelayed({ refresh() }, 1000)
    }

    private fun hideMenu() {
        menu?.let { runCatching { wm.removeView(it) } }
        menu = null
        status = null
        pauseFlag.delete()
        ui.removeCallbacks(collapseLater)
        ui.postDelayed(collapseLater, 1500)               // tuck back into the edge
    }

    private fun note(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("button", "Floating bot button", NotificationManager.IMPORTANCE_MIN))
        }
        val flags = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val open = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), flags)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "button") else Notification.Builder(this)
        return b.setContentTitle("HayDay Bot RT")
            .setContentText("Floating button is on")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}

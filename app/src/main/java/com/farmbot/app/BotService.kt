package com.farmbot.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min

/**
 * Foreground service that owns the screen capture and runs the bot loop
 * on a background thread.
 */
class BotService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_ROOT = "root"
        const val ACTION_STOP = "com.farmbot.app.STOP"
        private const val CHANNEL = "farmbot"

        @Volatile var running = false
        @Volatile var paused = false
        @Volatile var status = "Idle"
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var worker: Thread? = null
    private var lastFrame: Bitmap? = null
    private var rootMode = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        rootMode = intent?.getBooleanExtra(EXTRA_ROOT, false) ?: false
        startInForeground()

        if (rootMode) {
            startEngine()
            return START_NOT_STICKY
        }

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = intent?.let { readDataExtra(it) }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data)
        if (mp == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))
        projection = mp
        setupCapture(mp)
        startEngine()
        return START_NOT_STICKY
    }

    private fun startEngine() {
        running = true
        paused = false
        status = if (rootMode) "Starting (root mode)" else "Starting"
        worker = Thread({ BotEngine(this).run() }, "farmbot-engine").also { it.start() }
    }

    override fun onDestroy() {
        running = false
        status = "Stopped"
        worker?.interrupt()
        virtualDisplay?.release()
        reader?.close()
        projection?.stop()
        virtualDisplay = null; reader = null; projection = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun readDataExtra(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else intent.getParcelableExtra<Intent>(EXTRA_DATA)

    private fun setupCapture(mp: MediaProjection) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        // Hay Day is a landscape game, so always capture landscape.
        val w = max(metrics.widthPixels, metrics.heightPixels)
        val h = min(metrics.widthPixels, metrics.heightPixels)
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader = r
        virtualDisplay = mp.createVirtualDisplay(
            "farmbot", w, h, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, null
        )
    }

    /**
     * Returns the newest screen frame. If the screen hasn't changed since the
     * last call, Android produces no new frame, so the previous one is reused.
     */
    @Synchronized
    fun capture(): Bitmap? {
        if (rootMode) return Root.screenshot()
        val r = reader ?: return null
        val image = r.acquireLatestImage() ?: return lastFrame
        try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * image.width
            val padded = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888
            )
            padded.copyPixelsFromBuffer(plane.buffer)
            val frame = if (rowPadding == 0) padded
            else Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
            lastFrame = frame
            return frame
        } finally {
            image.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun newNotificationBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "FarmBot", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopIntent = PendingIntent.getService(
            this, 0, Intent(this, BotService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = newNotificationBuilder()
        val notification = builder
            .setContentTitle("FarmBot is running")
            .setContentText("Playing Hay Day")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    "Stop", stopIntent
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            val type = if (rootMode) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(1, notification, type)
        } else {
            startForeground(1, notification)
        }
    }
}

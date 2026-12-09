package com.farmbot.app

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Collects training pictures for the on-device object detector and labels them with the AI
 * in the background. Output (shared with Windows):
 *   /mnt/shared/Pictures/FarmBot/train/<time>.jpg   clean 960x540 screenshot
 *   /mnt/shared/Pictures/FarmBot/train/<time>.json  {"objects":[{"label":..,"x1":..,"y1":..,"x2":..,"y2":..}]}
 */
object TrainCollector {
    private const val DIR = "/mnt/shared/Pictures/FarmBot/train"
    private const val EVERY_MS = 20_000L
    private const val MAX_PER_DAY = 400

    private val worker = Executors.newSingleThreadExecutor()
    private val queued = AtomicInteger(0)
    @Volatile private var lastSave = 0L

    /** Save this frame if enough time has passed, or always when [force] (a menu/shop is open). */
    fun offer(ctx: Context, frame: Bitmap, reason: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSave < EVERY_MS) return
        if (queued.get() > 3) return                 // labeling is behind; skip this one
        if (!underDailyCap(ctx)) return
        lastSave = now
        val copy = Bitmap.createScaledBitmap(frame, 960, 540, true)
        queued.incrementAndGet()
        worker.execute {
            try { saveAndLabel(ctx, copy, reason) } catch (e: Throwable) {} finally { queued.decrementAndGet() }
        }
    }

    private fun underDailyCap(ctx: Context): Boolean {
        val p = Prefs.get(ctx)
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val n = if (p.getString("train_day", "") == day) p.getInt("train_count", 0) else 0
        if (n >= MAX_PER_DAY) return false
        p.edit().putString("train_day", day).putInt("train_count", n + 1).apply()
        return true
    }

    private fun saveAndLabel(ctx: Context, img: Bitmap, reason: String) {
        val stamp = java.text.SimpleDateFormat("MMdd_HHmmss_SSS", java.util.Locale.US).format(java.util.Date())
        val jpg = File(ctx.cacheDir, "$stamp.jpg")
        FileOutputStream(jpg).use { img.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        Root.run("mkdir -p $DIR && cp ${jpg.absolutePath} $DIR/")
        jpg.delete()

        val p = Prefs.get(ctx)
        val vision = VisionClient(p.getString(Prefs.API_KEY, "") ?: "", p.getString(Prefs.MODEL, Prefs.DEFAULT_MODEL) ?: Prefs.DEFAULT_MODEL)
        val labels = vision.labelObjects(img) ?: return
        val json = File(ctx.cacheDir, "$stamp.json")
        json.writeText(org.json.JSONObject().put("reason", reason).put("width", 960).put("height", 540).put("objects", labels).toString())
        Root.run("cp ${json.absolutePath} $DIR/")
        json.delete()
    }
}

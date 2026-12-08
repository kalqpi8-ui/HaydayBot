package com.farmbot.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Annotated screenshots + a text log, copied (with root) to /mnt/shared/Pictures/FarmBot,
 * which LDPlayer shares with Windows at Documents\XuanZhi9\Pictures\FarmBot.
 */
object DebugShots {
    private const val SHARED_DIR = "/mnt/shared/Pictures/FarmBot"
    private const val KEEP = 30
    private val stamp get() = SimpleDateFormat("HHmmss_SSS", Locale.US).format(Date())

    fun log(ctx: Context, line: String) {
        runCatching {
            val f = File(ctx.cacheDir, "farmbot_log.txt")
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            f.appendText("[$time] $line\n")
            if (f.length() > 200_000) f.writeText(f.readLines().takeLast(500).joinToString("\n") + "\n")
            Root.run("mkdir -p $SHARED_DIR && cp ${f.absolutePath} $SHARED_DIR/log.txt")
        }
    }

    fun shot(
        ctx: Context, name: String, frame: Bitmap, scan: LocalFarm.Scan?,
        marks: Map<String, PointF?> = emptyMap(), path: List<PointF> = emptyList(),
    ) {
        runCatching {
            val bmp = frame.copy(Bitmap.Config.ARGB_8888, true)
            val c = Canvas(bmp)
            val dot = Paint().apply { isAntiAlias = true }
            fun dots(points: List<PointF>, color: Int) {
                dot.color = color
                points.forEach { c.drawCircle(it.x, it.y, 4f, dot) }
            }
            scan?.let {
                dots(it.ripe, Color.RED)
                dots(it.empty, Color.BLUE)
                dots(it.growing, Color.CYAN)
            }
            val line = Paint().apply { color = Color.MAGENTA; strokeWidth = 4f; isAntiAlias = true }
            for (i in 1 until path.size) c.drawLine(path[i - 1].x, path[i - 1].y, path[i].x, path[i].y, line)
            val ring = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 4f; isAntiAlias = true }
            val text = Paint().apply { color = Color.WHITE; textSize = 26f; isAntiAlias = true; setShadowLayer(3f, 1f, 1f, Color.BLACK) }
            marks.forEach { (label, p) ->
                if (p == null) return@forEach
                ring.color = if (label.startsWith("expected")) Color.YELLOW else Color.GREEN
                c.drawCircle(p.x, p.y, 22f, ring)
                c.drawText(label, p.x + 26f, p.y, text)
            }
            val f = File(ctx.cacheDir, "${stamp}_$name.jpg")
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it) }
            Root.run(
                "mkdir -p $SHARED_DIR && cp ${f.absolutePath} $SHARED_DIR/ && " +
                    "ls -t $SHARED_DIR/*.jpg | tail -n +${KEEP + 1} | xargs rm -f"
            )
            f.delete()
        }
    }
}

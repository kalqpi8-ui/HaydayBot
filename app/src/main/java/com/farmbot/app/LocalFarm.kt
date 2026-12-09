package com.farmbot.app

import android.graphics.Bitmap
import android.graphics.PointF
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Fast, local field detection by colour. No API calls.
 *
 * Colours measured on the user's farm (LDPlayer, Hay Day):
 *   ripe wheat   ~ (251,222, 13)  bright yellow
 *   growing      ~ (125,110, 25)  olive sprouts on soil
 *   empty soil   ~ (160, 79, 36)  dark orange-brown
 *   grass        ~ (157,182, 91)  (rejected: blue too high, green > red)
 *   road         ~ (223,178,118)  (rejected: blue too high)
 *
 * Menu offsets, as fractions of screen size, measured from a tap on a field:
 *   sickle      (-0.126, -0.056)
 *   wheat seed  (-0.090, -0.173)
 */
object LocalFarm {

    enum class Cell { RIPE, GROWING, EMPTY, OTHER }

    data class Scan(
        val ripe: List<PointF>,
        val empty: List<PointF>,
        val growing: List<PointF>,
    ) {
        val hasFields get() = ripe.size + empty.size + growing.size >= MIN_CLUSTER
    }

    const val MIN_CLUSTER = 4
    const val MIN_EMPTY = 8

    private const val SICKLE_DX = -0.126f
    private const val SICKLE_DY = -0.056f
    private const val SEED_DX = -0.090f
    private const val SEED_DY = -0.173f

    // Areas covered by game UI (level badge, buttons, coin bar, FarmBot box).
    private const val SAFE_LEFT = 0.10f
    private const val SAFE_RIGHT = 0.88f
    private const val SAFE_TOP = 0.14f
    private const val SAFE_BOTTOM = 0.86f

    fun classify(r: Int, g: Int, b: Int): Cell = when {
        r > 200 && g > 160 && b < 90 && r - g < 70 -> Cell.RIPE
        r in 135..175 && g in 60..92 && b in 18..52 && (r - g) in 65..105 -> Cell.EMPTY
        b < 45 && r in 95..170 && g in 92..165 && abs(r - g) < 25 -> Cell.GROWING
        else -> Cell.OTHER
    }

    /** Samples a grid over the safe area and classifies each point (3x3 average). */
    fun scan(bmp: Bitmap, fullFrame: Boolean = false): Scan {
        val w = bmp.width
        val h = bmp.height
        val step = (w * 0.012f).toInt().coerceAtLeast(6)
        val x0 = if (fullFrame) step else (w * SAFE_LEFT).toInt()
        val x1 = if (fullFrame) w - step else (w * SAFE_RIGHT).toInt()
        val y0 = if (fullFrame) step else (h * SAFE_TOP).toInt()
        val y1 = if (fullFrame) h - step else (h * SAFE_BOTTOM).toInt()
        val cols = (x1 - x0) / step + 1
        val rows = (y1 - y0) / step + 1
        val grid = Array(rows) { arrayOfNulls<Cell>(cols) }

        for (ry in 0 until rows) for (cx in 0 until cols) {
            val x = x0 + cx * step
            val y = y0 + ry * step
            var r = 0; var g = 0; var b = 0; var n = 0
            for (dy in -2..2 step 2) for (dx in -2..2 step 2) {
                val px = (x + dx).coerceIn(0, w - 1)
                val py = (y + dy).coerceIn(0, h - 1)
                val c = bmp.getPixel(px, py)
                r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; n++
            }
            grid[ry][cx] = classify(r / n, g / n, b / n)
        }

        // 1) Keep points inside a patch of the same kind (filters icons and specks).
        val keep = Array(rows) { BooleanArray(cols) }
        for (ry in 0 until rows) for (cx in 0 until cols) {
            val cell = grid[ry][cx] ?: continue
            if (cell == Cell.OTHER) continue
            var same = 0
            for (dy in -1..1) for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                if (grid.getOrNull(ry + dy)?.getOrNull(cx + dx) == cell) same++
            }
            keep[ry][cx] = same >= 3
        }

        // 2) Group touching field points; keep only the big blocks (drops road/pen patches).
        val comp = Array(rows) { IntArray(cols) { -1 } }
        val sizes = mutableListOf<Int>()
        for (ry in 0 until rows) for (cx in 0 until cols) {
            if (!keep[ry][cx] || comp[ry][cx] >= 0) continue
            val id = sizes.size
            var n = 0
            val stack = ArrayDeque<Int>()
            stack.addLast(ry * cols + cx); comp[ry][cx] = id
            while (stack.isNotEmpty()) {
                val v = stack.removeLast(); n++
                val a = v / cols; val b = v % cols
                for (dy in -1..1) for (dx in -1..1) {
                    val y2 = a + dy; val x2 = b + dx
                    if (y2 in 0 until rows && x2 in 0 until cols && keep[y2][x2] && comp[y2][x2] < 0) {
                        comp[y2][x2] = id; stack.addLast(y2 * cols + x2)
                    }
                }
            }
            sizes += n
        }
        // Soil (empty or sprouting) points per group: a real field block always has some.
        // This drops shop crates, menu icons and the yellow speed-up button.
        val soil = IntArray(sizes.size)
        for (ry in 0 until rows) for (cx in 0 until cols) {
            if (keep[ry][cx] && (grid[ry][cx] == Cell.EMPTY || grid[ry][cx] == Cell.GROWING)) soil[comp[ry][cx]]++
        }
        val biggest = sizes.maxOrNull() ?: 0
        val good = sizes.indices.filter {
            sizes[it] >= maxOf(12, (biggest * 0.4).toInt()) && soil[it] >= maxOf(3, (sizes[it] * 0.15).toInt())
        }.toSet()

        val ripe = mutableListOf<PointF>()
        val empty = mutableListOf<PointF>()
        val growing = mutableListOf<PointF>()
        for (ry in 0 until rows) for (cx in 0 until cols) {
            if (!keep[ry][cx] || comp[ry][cx] !in good) continue
            val p = PointF((x0 + cx * step).toFloat(), (y0 + ry * step).toFloat())
            when (grid[ry][cx]) {
                Cell.RIPE -> ripe += p
                Cell.GROWING -> growing += p
                Cell.EMPTY -> {
                    // Soil between sprouts of a planted field is not "empty": skip it.
                    var nearSprout = false
                    for (dy in -2..2) for (dx in -2..2) {
                        if (grid.getOrNull(ry + dy)?.getOrNull(cx + dx) == Cell.GROWING) nearSprout = true
                    }
                    if (!nearSprout) empty += p
                }
                else -> {}
            }
        }
        return Scan(
            if (ripe.size >= MIN_CLUSTER) ripe else emptyList(),
            // A few stray "empty" points are sunlit soil between sprouts, not a free field.
            if (empty.size >= MIN_EMPTY) empty else emptyList(),
            if (growing.size >= MIN_CLUSTER) growing else emptyList(),
        )
    }

    /**
     * Where the field block is, using the whole screen (including UI edges), or null.
     * Ripe and empty points count more than growing ones (sprout colour is less distinctive).
     */
    fun fieldCentre(bmp: Bitmap): PointF? {
        val s = scan(bmp, fullFrame = true)
        val pts = s.ripe + s.empty + s.growing
        if (pts.size < MIN_CLUSTER) return null
        return PointF(pts.map { it.x }.average().toFloat(), pts.map { it.y }.average().toFloat())
    }

    /**
     * How wide the field block looks, as a fraction of the screen width (5th-95th percentile
     * of the field points, so stray points don't count), or null if no fields are visible.
     */
    fun fieldSpan(bmp: Bitmap): Float? {
        val s = scan(bmp, fullFrame = true)
        val xs = (s.ripe + s.empty + s.growing).map { it.x }.sorted()
        if (xs.size < 12) return null
        val lo = xs[(xs.size * 0.05).toInt()]
        val hi = xs[((xs.size - 1) * 0.95).toInt()]
        return (hi - lo) / bmp.width
    }

    /** Bounding box of the field block (3rd-97th percentile, full screen), or null. */
    fun fieldBox(bmp: Bitmap): android.graphics.RectF? {
        val s = scan(bmp, fullFrame = true)
        val pts = s.ripe + s.empty + s.growing
        if (pts.size < 12) return null
        val xs = pts.map { it.x }.sorted(); val ys = pts.map { it.y }.sorted()
        fun pct(l: List<Float>, f: Double) = l[((l.size - 1) * f).toInt()]
        return android.graphics.RectF(pct(xs, 0.03), pct(ys, 0.03), pct(xs, 0.97), pct(ys, 0.97))
    }

    /** The point with the most same-kind points around it: the middle of a real free field. */
    fun densestTarget(points: List<PointF>, width: Int): PointF {
        val r = width * 0.035f
        return points.maxBy { p -> points.count { hypot(it.x - p.x, it.y - p.y) < r } }
    }

    /** The point closest to the middle of the group: the safest one to tap. */
    fun tapTarget(points: List<PointF>): PointF {
        val mx = points.map { it.x }.average().toFloat()
        val my = points.map { it.y }.average().toFloat()
        return points.minBy { hypot(it.x - mx, it.y - my) }
    }

    fun expectedSickle(tap: PointF, w: Int, h: Int) = PointF(tap.x + SICKLE_DX * w, tap.y + SICKLE_DY * h)
    fun expectedSeed(tap: PointF, w: Int, h: Int) = PointF(tap.x + SEED_DX * w, tap.y + SEED_DY * h)

    /** Centre of matching pixels near [around], or null if there are too few. */
    fun findNear(bmp: Bitmap, around: PointF, radiusFrac: Float, match: (Int, Int, Int) -> Boolean): PointF? {
        val rad = (bmp.width * radiusFrac).toInt()
        var sx = 0L; var sy = 0L; var n = 0
        val x0 = (around.x.toInt() - rad).coerceAtLeast(0)
        val x1 = (around.x.toInt() + rad).coerceAtMost(bmp.width - 1)
        val y0 = (around.y.toInt() - rad).coerceAtLeast(0)
        val y1 = (around.y.toInt() + rad).coerceAtMost(bmp.height - 1)
        for (y in y0..y1 step 3) for (x in x0..x1 step 3) {
            val c = bmp.getPixel(x, y)
            if (match((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)) { sx += x; sy += y; n++ }
        }
        return if (n >= 12) PointF(sx.toFloat() / n, sy.toFloat() / n) else null
    }

    /**
     * The red round close button (X) of a dialog or the shop, or null.
     * Searched in the upper middle (red notification badges sit at the far right edge).
     * Only call this when the screen is clearly not the plain farm view.
     */
    fun findCloseButton(bmp: Bitmap): PointF? {
        val w = bmp.width
        val h = bmp.height
        val step = maxOf(2, w / 300)
        val pts = mutableListOf<PointF>()
        for (y in 0 until (h * 0.45f).toInt() step step) for (x in (w * 0.3f).toInt() until (w * 0.9f).toInt() step step) {
            val c = bmp.getPixel(x, y)
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            if (r > 205 && g < 90 && b < 110 && b >= g) pts += PointF(x.toFloat(), y.toFloat())
        }
        if (pts.size < 30) return null
        val rad = w * 0.04f
        val best = pts.map { p -> pts.filter { abs(it.x - p.x) < rad && abs(it.y - p.y) < rad } }.maxBy { it.size }
        if (best.size < 30) return null
        return PointF(best.map { it.x }.average().toFloat(), best.map { it.y }.average().toFloat())
    }

    /**
     * Fingerprint of the diamond counter's white digits (top right, under the coins):
     * a 24x12 grid of "is this pixel white". The farm behind the number doesn't affect it.
     */
    fun diamondSignature(bmp: Bitmap): BooleanArray {
        val x0 = (bmp.width * 0.835f).toInt(); val x1 = (bmp.width * 0.885f).toInt()
        val y0 = (bmp.height * 0.09f).toInt(); val y1 = (bmp.height * 0.16f).toInt()
        val out = BooleanArray(24 * 12)
        val d = maxOf(1, bmp.width / 320)
        fun luma(x: Int, y: Int): Int {
            val c = bmp.getPixel(x.coerceIn(0, bmp.width - 1), y.coerceIn(0, bmp.height - 1))
            return (((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)) / 10
        }
        for (j in 0 until 12) for (i in 0 until 24) {
            val x = x0 + (x1 - x0) * i / 24
            val y = y0 + (y1 - y0) * j / 12
            val c = bmp.getPixel(x, y)
            val white = minOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF) > 225
            // Digits are white with a black outline; snow and flying icons are not.
            var outline = false
            if (white) for (dy in -3..3) for (dx in -3..3) if (luma(x + dx * d, y + dy * d) < 40) outline = true
            out[j * 24 + i] = white && outline
        }
        return out
    }

    /** Number of grid cells that differ (0-2 when unchanged, many more when a digit changes). */
    fun signatureDiff(a: BooleanArray, b: BooleanArray): Int = a.indices.count { a[it] != b[it] }

    /**
     * The seed menu (big cream-white discs up-left of the tapped field) is open.
     * Measured: seed menu ~12-13% warm-white area, sickle menu / plain farm < 1%.
     */
    fun isSeedMenuOpen(bmp: Bitmap, tap: PointF): Boolean {
        val w = bmp.width; val h = bmp.height
        val x0 = (tap.x - 0.30f * w).toInt().coerceAtLeast(0); val x1 = (tap.x + 0.02f * w).toInt().coerceAtMost(w - 1)
        val y0 = (tap.y - 0.42f * h).toInt().coerceAtLeast(0); val y1 = (tap.y + 0.20f * h).toInt().coerceAtMost(h - 1)
        var n = 0; var t = 0
        for (y in y0 until y1 step 3) for (x in x0 until x1 step 3) {
            val c = bmp.getPixel(x, y)
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            t++
            if (r > 240 && g > 236 && b < r - 4 && b > 200) n++
        }
        return t > 0 && n.toFloat() / t > 0.05f
    }

    /** Light grey/silver sickle blade. */
    val isSickle: (Int, Int, Int) -> Boolean = { r, g, b ->
        r in 170..235 && g in 165..235 && b in 150..230 && maxOf(r, g, b) - minOf(r, g, b) < 45
    }

    /**
     * Wheat icon gold, measured: wheat (238,201,33)/(234,210,73) - red clearly above green.
     * Corn (226,214,26) has red ~ green; the orange ring of "+" buttons has red far above green.
     */
    val isWheatGold: (Int, Int, Int) -> Boolean = { r, g, b -> r > 215 && (r - g) in 18..60 && b < 90 }

    /** Golden wheat icon in the seed menu. */
    val isWheatIcon: (Int, Int, Int) -> Boolean = { r, g, b -> r > 215 && g > 170 && b < 80 }

    /**
     * Orders points into a zigzag sweep over the field rows, bottom row first:
     * Hay Day's field rows run diagonally up-right (y drops ~0.5 px per x px),
     * so points are grouped into rows by (y + 0.5x), swept bottom to top,
     * alternating left->right and right->left. The drag starts at [start].
     */
    fun dragPath(start: PointF, points: List<PointF>, width: Int, maxPoints: Int = 160): List<PointF> {
        if (points.isEmpty()) return listOf(start)
        // Rows are thinner than one field row, so no row of fields is skipped even when zoomed out.
        val band = width * 0.015f
        val minGap = width * 0.012f    // drop points closer than this along a row
        val rows = points.groupBy { ((it.y + 0.5f * it.x) / band).toInt() }
            .toSortedMap(compareByDescending { it })   // bottom row first
        val path = mutableListOf(start)
        var leftToRight = true
        for ((_, row) in rows) {
            val sorted = if (leftToRight) row.sortedBy { it.x } else row.sortedByDescending { it.x }
            for (p in sorted) {
                val last = path.last()
                if (path.size > 1 && hypot(p.x - last.x, p.y - last.y) < minGap) continue
                path += p
                if (path.size >= maxPoints) return path
            }
            leftToRight = !leftToRight
        }
        return path
    }
}

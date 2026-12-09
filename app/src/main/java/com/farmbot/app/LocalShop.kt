package com.farmbot.app

import android.graphics.Bitmap
import android.graphics.PointF

/**
 * Roadside shop screens, with button positions measured on the user's LDPlayer
 * (as fractions of the screen, so they work at any resolution).
 *
 * Shop view: 2 rows x 5 crates, red X top right.
 * New Sale screen: silo item list on the left, then on the right:
 *   price "<<" (minimum) button, "Advertise now" newspaper toggle, "Put on sale".
 */
object LocalShop {
    // Shop view
    val SHOP_CLOSE = PointF(0.842f, 0.098f)
    private val CRATE_X = floatArrayOf(0.198f, 0.345f, 0.493f, 0.641f, 0.788f)
    private val CRATE_Y = floatArrayOf(0.379f, 0.659f)
    val CRATES: List<PointF> = CRATE_Y.flatMap { y -> CRATE_X.map { x -> PointF(x, y) } }

    // New Sale screen
    val FIRST_ITEM = PointF(0.260f, 0.273f)
    val PRICE_MIN = PointF(0.669f, 0.530f)
    val QTY_MINUS = PointF(0.621f, 0.276f)
    /** The silo count printed next to the first item in the list (e.g. "34"). */
    fun firstItemCountCrop(bmp: Bitmap): Bitmap {
        val x0 = (0.235f * bmp.width).toInt(); val x1 = (0.345f * bmp.width).toInt()
        val y0 = (0.215f * bmp.height).toInt(); val y1 = (0.365f * bmp.height).toInt()
        return Bitmap.createBitmap(bmp, x0, y0, x1 - x0, y1 - y0)
    }
    val ADVERTISE = PointF(0.657f, 0.777f)
    val PUT_ON_SALE = PointF(0.710f, 0.930f)
    val SALE_CLOSE = PointF(0.849f, 0.100f)

    fun px(p: PointF, bmp: Bitmap) = PointF(p.x * bmp.width, p.y * bmp.height)

    private fun avg(bmp: Bitmap, fx0: Float, fy0: Float, fx1: Float, fy1: Float): IntArray {
        var r = 0L; var g = 0L; var b = 0L; var n = 0
        val x0 = (fx0 * bmp.width).toInt(); val x1 = (fx1 * bmp.width).toInt()
        val y0 = (fy0 * bmp.height).toInt(); val y1 = (fy1 * bmp.height).toInt()
        for (y in y0 until y1 step 4) for (x in x0 until x1 step 4) {
            val c = bmp.getPixel(x, y)
            r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; n++
        }
        return if (n == 0) intArrayOf(0, 0, 0) else intArrayOf((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }

    /** Red round X where the shop's close button sits. */
    fun isShopOpen(bmp: Bitmap): Boolean {
        val x = LocalFarm.findCloseButton(bmp) ?: return false
        return kotlin.math.abs(x.x / bmp.width - SHOP_CLOSE.x) < 0.05f &&
            kotlin.math.abs(x.y / bmp.height - SHOP_CLOSE.y) < 0.06f && !isNewSaleOpen(bmp)
    }

    /** The New Sale screen has a big cream-coloured item list on the left. */
    fun isNewSaleOpen(bmp: Bitmap): Boolean {
        val c = avg(bmp, 0.22f, 0.45f, 0.52f, 0.85f)
        return c[0] > 235 && c[1] > 225 && c[2] > 185
    }

    /** Yellow wheat icon in the first item slot of the silo list. */
    fun firstItemIsWheat(bmp: Bitmap): Boolean =
        LocalFarm.findNear(bmp, px(FIRST_ITEM, bmp), 0.04f, LocalFarm.isWheatIcon) != null

    /**
     * True if the advertise area shows a diamond (an advert would cost diamonds, e.g. on cooldown).
     * Diamonds are drawn white/light-cyan with a blue outline.
     */
    fun advertCostsDiamonds(bmp: Bitmap): Boolean {
        var cyan = 0
        val x0 = (0.58f * bmp.width).toInt(); val x1 = (0.84f * bmp.width).toInt()
        val y0 = (0.66f * bmp.height).toInt(); val y1 = (0.88f * bmp.height).toInt()
        for (y in y0 until y1 step 3) for (x in x0 until x1 step 3) {
            val c = bmp.getPixel(x, y)
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            if (b > 200 && g > 190 && r < 170) cyan++
        }
        return cyan > 15
    }
}

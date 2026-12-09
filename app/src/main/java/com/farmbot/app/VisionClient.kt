package com.farmbot.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

sealed class Action {
    /** Tap once, or [repeat] times in a row (e.g. a price "-" button). */
    data class Tap(val x: Float, val y: Float, val repeat: Int = 1) : Action()
    data class Swipe(val points: List<PointF>) : Action()
    object ZoomOut : Action()
}

/** What the bot is trying to do right now. */
enum class Goal { SURVEY, FARM, SELL }

data class BotSettings(val crop: String, val sellPrice: Int, val keepInSilo: Int)

/** One answer from the vision model. Coordinates are in the sent image's pixels. */
data class Decision(
    val screen: String,
    val actions: List<Action>,
    val nextCheckSeconds: Int,
    val note: String,
    val goalDone: Boolean,
    /** SURVEY results, in the sent image's pixels. */
    val ripeFields: List<PointF>,
    val emptyFields: List<PointF>,
    val growingCount: Int,
    val fieldsHidden: Boolean,
    val raw: String,
    val imageWidth: Int,
    val imageHeight: Int,
)

/** Sends a screenshot to the Claude Messages API and parses its JSON plan. */
class VisionClient(private val apiKey: String, private val model: String) {

    companion object {
        private const val SEND_WIDTH = 1024
        private const val GRID = 64
    }

    fun decide(frame: Bitmap, goal: Goal, settings: BotSettings, history: List<String>, survey: String? = null): Decision {
        val w = SEND_WIDTH
        val h = (frame.height * SEND_WIDTH.toFloat() / frame.width).roundToInt()
        val image = drawGrid(Bitmap.createScaledBitmap(frame, w, h, true))

        val jpeg = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        val b64 = Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)

        val historyText = if (history.isEmpty()) "(none yet)"
        else history.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")

        val goalText = when (goal) {
            Goal.SURVEY -> "CURRENT GOAL: SURVEY - do not harvest or plant yet. List every field: which have ripe ${settings.crop}, which are empty, how many are still growing." 
            Goal.FARM -> "CURRENT GOAL: FARM - harvest ripe ${settings.crop} and replant empty fields with ${settings.crop}."
            Goal.SELL -> "CURRENT GOAL: SELL - your only job is to OPEN the roadside shop (tap the market stall with the red-and-white awning). The bot does the selling itself once the shop window is open. If a different window is open, close it with its red X first."
        }
        val userText = """
            $goalText
            ${survey ?: ""}
            Your recent steps (oldest first):
            $historyText

            What should happen next? Reply with JSON only.
        """.trimIndent()

        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 1024)
            .put("system", systemPrompt(w, h, settings))
            .put("messages", JSONArray().put(
                JSONObject().put("role", "user").put("content", JSONArray()
                    .put(JSONObject().put("type", "image").put("source", JSONObject()
                        .put("type", "base64").put("media_type", "image/jpeg").put("data", b64)))
                    .put(JSONObject().put("type", "text").put("text", userText)))
            ))

        val conn = (URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("x-api-key", apiKey)
            setRequestProperty("anthropic-version", "2023-06-01")
            setRequestProperty("content-type", "application/json")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = conn.responseCode
        val response = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        if (code !in 200..299) throw IOException("API error $code: ${response.take(300)}")

        val content = JSONObject(response).getJSONArray("content")
        val text = buildString {
            for (i in 0 until content.length()) {
                val part = content.getJSONObject(i)
                if (part.optString("type") == "text") append(part.optString("text"))
            }
        }
        return parse(text, w, h)
    }

    /**
     * Asks the model where one specific thing is on screen. Returns its pixel position
     * in the full frame, or null if it isn't visible.
     */
    fun locate(frame: Bitmap, what: String): PointF? {
        val w = SEND_WIDTH
        val h = (frame.height * SEND_WIDTH.toFloat() / frame.width).roundToInt()
        val image = drawGrid(Bitmap.createScaledBitmap(frame, w, h, true))
        val jpeg = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        val b64 = Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)
        val prompt = "Hay Day screenshot, $w x $h pixels, faint grid every $GRID px labelled with coordinates. " +
            "Find $what. Reply with ONLY JSON {\"x\":..,\"y\":..} giving its centre in pixels, or {\"x\":-1,\"y\":-1} if it is not visible."
        val body = JSONObject().put("model", model).put("max_tokens", 60).put("messages", JSONArray().put(
            JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "image").put("source", JSONObject()
                    .put("type", "base64").put("media_type", "image/jpeg").put("data", b64)))
                .put(JSONObject().put("type", "text").put("text", prompt)))))
        val conn = (URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 15_000; readTimeout = 40_000; doOutput = true
            setRequestProperty("x-api-key", apiKey)
            setRequestProperty("anthropic-version", "2023-06-01")
            setRequestProperty("content-type", "application/json")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        if (conn.responseCode !in 200..299) { conn.disconnect(); return null }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        val reply = JSONObject(text).getJSONArray("content").optJSONObject(0)?.optString("text") ?: return null
        val a = reply.indexOf('{'); val b = reply.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        val j = JSONObject(reply.substring(a, b + 1))
        val x = j.optDouble("x", -1.0).toFloat(); val y = j.optDouble("y", -1.0).toFloat()
        if (x < 0 || y < 0 || x > w || y > h) return null
        return PointF(x * frame.width / w, y * frame.height / h)
    }

    /**
     * Bounding boxes of every game object in a 960x540 screenshot, for training the on-device detector.
     * Returns a JSONArray of {"label","x1","y1","x2","y2"} in the image's pixels, or null on failure.
     */
    fun labelObjects(img: Bitmap): JSONArray? {
        val w = img.width; val h = img.height
        val gridded = drawGrid(img)
        val jpeg = ByteArrayOutputStream().also { gridded.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        val b64 = Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)
        val prompt = """
            Hay Day screenshot, $w x $h pixels, faint grid every $GRID px labelled with coordinates.
            Draw a tight bounding box around EVERY visible instance of these objects (use exactly these labels):
            field_ripe (one field plot with tall golden wheat), field_growing (plot with green sprouts),
            field_empty (bare brown ploughed plot), sickle, seed_wheat, seed_corn, seed_carrot, seed_soybean,
            seed_sugarcane, seed_other, plus_button (round yellow/orange button with a white +),
            speedup_button (lightning bolt button), diamond_button (any button showing a diamond price),
            close_x (red round X), shop_stall (roadside shop on the farm), crate_empty, crate_listed, crate_sold,
            price_min_button, advertise_button, put_on_sale_button, popup_window, silo, barn, truck.
            Each field plot gets its own box. Skip objects that are mostly hidden.
            Reply with ONLY JSON: {"objects":[{"label":"field_ripe","x1":0,"y1":0,"x2":0,"y2":0}]}
        """.trimIndent()
        val body = JSONObject().put("model", model).put("max_tokens", 4096).put("messages", JSONArray().put(
            JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "image").put("source", JSONObject()
                    .put("type", "base64").put("media_type", "image/jpeg").put("data", b64)))
                .put(JSONObject().put("type", "text").put("text", prompt)))))
        val conn = (URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 15_000; readTimeout = 120_000; doOutput = true
            setRequestProperty("x-api-key", apiKey)
            setRequestProperty("anthropic-version", "2023-06-01")
            setRequestProperty("content-type", "application/json")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        if (conn.responseCode !in 200..299) { conn.disconnect(); return null }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        val reply = JSONObject(text).getJSONArray("content").optJSONObject(0)?.optString("text") ?: return null
        val a = reply.indexOf('{'); val b = reply.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        return runCatching { JSONObject(reply.substring(a, b + 1)).getJSONArray("objects") }.getOrNull()
    }

    /** Reads a single number from a small screenshot crop (e.g. the silo wheat count). */
    fun readNumber(crop: Bitmap): Int? {
        val big = Bitmap.createScaledBitmap(crop, crop.width * 3, crop.height * 3, true)
        val png = ByteArrayOutputStream().also { big.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val b64 = Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 10)
            .put("messages", JSONArray().put(
                JSONObject().put("role", "user").put("content", JSONArray()
                    .put(JSONObject().put("type", "image").put("source", JSONObject()
                        .put("type", "base64").put("media_type", "image/png").put("data", b64)))
                    .put(JSONObject().put("type", "text").put("text",
                        "This is a crop from the game Hay Day showing an item count. Reply with only the number, digits only.")))
            ))
        val conn = (URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 15_000; readTimeout = 30_000; doOutput = true
            setRequestProperty("x-api-key", apiKey)
            setRequestProperty("anthropic-version", "2023-06-01")
            setRequestProperty("content-type", "application/json")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        if (conn.responseCode !in 200..299) { conn.disconnect(); return null }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        val reply = JSONObject(text).getJSONArray("content").optJSONObject(0)?.optString("text") ?: return null
        return Regex("\\d+").find(reply)?.value?.toIntOrNull()
    }

    private fun parse(text: String, w: Int, h: Int): Decision {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) throw IOException("Model reply had no JSON: ${text.take(200)}")
        val json = JSONObject(text.substring(start, end + 1))

        val actions = mutableListOf<Action>()
        val arr = json.optJSONArray("actions") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            when (a.optString("type")) {
                "tap" -> {
                    val x = a.optDouble("x", -1.0).toFloat()
                    val y = a.optDouble("y", -1.0).toFloat()
                    val repeat = a.optInt("repeat", 1).coerceIn(1, 60)
                    if (x in 0f..w.toFloat() && y in 0f..h.toFloat()) actions += Action.Tap(x, y, repeat)
                }
                "zoom_out" -> actions += Action.ZoomOut
                "swipe" -> {
                    val pts = a.optJSONArray("points") ?: continue
                    val list = mutableListOf<PointF>()
                    for (j in 0 until pts.length()) {
                        val p = pts.optJSONArray(j) ?: continue
                        val x = p.optDouble(0, -1.0).toFloat()
                        val y = p.optDouble(1, -1.0).toFloat()
                        if (x in 0f..w.toFloat() && y in 0f..h.toFloat()) list += PointF(x, y)
                    }
                    if (list.size >= 2) actions += Action.Swipe(list.take(40))
                }
            }
        }
        fun points(key: String): List<PointF> {
            val arr2 = json.optJSONArray(key) ?: return emptyList()
            val out = mutableListOf<PointF>()
            for (i in 0 until arr2.length()) {
                val p = arr2.optJSONArray(i) ?: continue
                val x = p.optDouble(0, -1.0).toFloat()
                val y = p.optDouble(1, -1.0).toFloat()
                if (x in 0f..w.toFloat() && y in 0f..h.toFloat()) out += PointF(x, y)
            }
            return out
        }
        return Decision(
            screen = json.optString("screen", "unknown"),
            actions = actions.take(10),
            nextCheckSeconds = json.optInt("next_check_seconds", 30),
            note = json.optString("note", ""),
            goalDone = json.optBoolean("goal_done", false),
            ripeFields = points("ripe_fields"),
            emptyFields = points("empty_fields"),
            growingCount = json.optInt("growing_count", 0),
            fieldsHidden = json.optBoolean("fields_hidden", false),
            raw = text,
            imageWidth = w,
            imageHeight = h,
        )
    }

    /** Faint coordinate grid so the model can give accurate pixel positions. */
    private fun drawGrid(src: Bitmap): Bitmap {
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(bmp)
        val line = Paint().apply { color = Color.argb(70, 255, 255, 255); strokeWidth = 1f }
        val label = Paint().apply {
            color = Color.WHITE; textSize = 12f; isAntiAlias = true
            setShadowLayer(2f, 1f, 1f, Color.BLACK)
        }
        var x = GRID
        while (x < bmp.width) {
            c.drawLine(x.toFloat(), 0f, x.toFloat(), bmp.height.toFloat(), line)
            c.drawText(x.toString(), x + 2f, 12f, label)
            x += GRID
        }
        var y = GRID
        while (y < bmp.height) {
            c.drawLine(0f, y.toFloat(), bmp.width.toFloat(), y.toFloat(), line)
            c.drawText(y.toString(), 2f, y - 2f, label)
            y += GRID
        }
        return bmp
    }

    private fun systemPrompt(w: Int, h: Int, st: BotSettings) = """
        You play Hay Day for the user. Each turn you get a screenshot of the game, $w x $h pixels, with a faint grid: lines every $GRID px, labelled with pixel coordinates along the top and left edges. The user message says the CURRENT GOAL. Work only on that goal and decide the next actions.

        GOAL: SURVEY
        - Look carefully at EVERY field on screen before anything is harvested. Return no tap actions.
        - ripe_fields: the centre of every field with ripe ${st.crop} (tall golden-yellow stalks, ready to cut).
        - empty_fields: the centre of every empty field (bare brown soil).
        - growing_count: how many fields still have green, unripe crops.
        - fields_hidden: true if some fields are cut off at a screen edge or hidden behind buildings/menus. If so, you may return a zoom_out action, or a swipe on open grass to bring them into view; otherwise no actions.
        - Close any pop-up first (that tap is allowed).

        GOAL: FARM
        - If the roadside shop, a sale screen or any other window is open, close it with its red X first.
        - The user message lists the fields the survey found. Use that list so EVERY ripe field is harvested and EVERY empty field is planted, in as few swipes as possible.
        - Harvest: tap ONE field with ripe ${st.crop} (golden-yellow). A sickle icon appears next to it. Next turn, swipe starting ON the sickle and passing over the centre of every ripe field.
        - Plant: tap ONE empty field (bare brown soil). A seed menu appears next to it. Next turn, swipe starting ON the ${st.crop} seed and passing over the centre of every empty field.
        - Growing crops show small green sprouts; leave them alone.
        - If fields are cut off at the screen edge or look large, return a zoom_out action.
        - If the silo or barn is full message appears, close it and set goal_done true.
        - Set goal_done true when there is nothing ripe to harvest and no empty field to plant (everything is growing). Then also set next_check_seconds to the seconds until the crops are ready (wheat 120, corn 300, carrot 600, soybean 1200, sugarcane 1800; unsure: 60).

        GOAL: SELL (roadside shop)
        - The roadside shop is the wooden market stall with crates beside the road at the front of the farm. If it isn't visible, zoom_out or swipe the grass to find it, then tap the stall to open it.
        - In the shop: a crate showing coins is SOLD - tap it to collect the coins (free). An empty crate - tap it to open the sale screen.
        - In the sale screen: pick ${st.crop} from the item list (switch to the silo/crops tab if needed). Set the quantity with + / - (up to the maximum for the crate) but leave at least ${st.keepInSilo} ${st.crop} in storage; the screen shows how many you have. Then tap the PRICE "-" button until the price shows ${st.sellPrice} (use one tap action with "repeat"; the price cannot go below the minimum). Leave "Advertise" unchecked. Then tap "Put on sale".
        - Repeat for further empty crates.
        - Before setting goal_done, close every open window (Edit Sale, sale screen) AND the shop itself with their red X, until the plain farm is visible again. Only then set goal_done true.
        - Set goal_done true (after closing everything) when: no empty crates remain, or you have ${st.keepInSilo} or fewer ${st.crop}, or the sale screen offers no ${st.crop}.

        Always:
        - NEVER spend diamonds, buy anything, open the paid shop, watch ads, use "speed up", buy crates/slots, or confirm any purchase. If a dialog asks for diamonds or real money, close it.
        - Pop-ups (level up, rewards, news, offers, visitors): close them with X, OK, Continue or Collect.
        - Ignore the small green "FarmBot" box at the bottom-left; it is the bot's own control.
        - A menu only appears after a tap, so when the next step depends on what opens, return just that tap; you get a new screenshot next turn.
        - Swipe points go in order: the start point first (sickle or seed), then each field centre in a sensible path, row by row. At most 40 points.
        - If the screen is not Hay Day, or is loading, return no actions and next_check_seconds 10.
        - After actions, next_check_seconds should be 2.
        - ripe_fields, empty_fields, growing_count and fields_hidden are only needed for SURVEY; use [] / 0 / false otherwise.

        Reply with ONLY this JSON, no other text:
        {"screen":"farm|sickle_menu|seed_menu|shop|sale_screen|popup|loading|not_hayday|unknown","actions":[{"type":"tap","x":0,"y":0,"repeat":1},{"type":"swipe","points":[[0,0],[0,0]]},{"type":"zoom_out"}],"goal_done":false,"ripe_fields":[[0,0]],"empty_fields":[[0,0]],"growing_count":0,"fields_hidden":false,"next_check_seconds":0,"note":"one short sentence: what you see and what you did"}
    """.trimIndent()
}

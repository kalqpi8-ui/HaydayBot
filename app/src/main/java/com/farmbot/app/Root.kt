package com.farmbot.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.util.concurrent.TimeUnit

/**
 * Superuser helpers for LDPlayer (turn on Settings > Other settings > Root permission).
 * Every call runs `su -c <command>`, so LDPlayer's SuperUser prompt appears once.
 */
object Root {

    fun available(): Boolean = runCatching { run("id").contains("uid=0") }.getOrDefault(false)

    fun run(cmd: String, timeoutSec: Long = 15): String {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        val out = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor(timeoutSec, TimeUnit.SECONDS)
        return out
    }

    /** Full-resolution screenshot in the current orientation, via screencap. */
    fun screenshot(): Bitmap? = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "screencap -p"))
        val bytes = p.inputStream.use { it.readBytes() }
        p.waitFor(10, TimeUnit.SECONDS)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()

    /** Turns on FarmBot's accessibility service without visiting Settings. */
    fun enableAccessibility(ctx: Context) {
        val component = "${ctx.packageName}/${FarmAccessibilityService::class.java.name}"
        val current = run("settings get secure enabled_accessibility_services").trim()
        val updated = when {
            current.isEmpty() || current == "null" -> component
            current.split(':').contains(component) -> current
            else -> "$current:$component"
        }
        run("settings put secure enabled_accessibility_services $updated")
        run("settings put secure accessibility_enabled 1")
    }

    /** Fallback tap if the accessibility service isn't connected. */
    fun tap(x: Float, y: Float) {
        run("input tap ${x.toInt()} ${y.toInt()}")
    }
}

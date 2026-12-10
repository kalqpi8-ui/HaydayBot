package com.rt.haydaybot

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File

/** Small helpers shared by the screen, the bot service and the Python side. */
object Bridge {
    @JvmStatic
    lateinit var app: Context

    @JvmStatic
    fun home(ctx: Context): File = File(ctx.filesDir, "hd")

    /** Copies templates, the UI page and the touch server out of the APK into the app folder. */
    @JvmStatic
    fun unpack(ctx: Context) {
        fun copy(path: String, out: File) {
            val kids = ctx.assets.list(path) ?: emptyArray()
            if (kids.isEmpty()) {
                out.parentFile?.mkdirs()
                ctx.assets.open(path).use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            } else {
                out.mkdirs()
                for (k in kids) copy("$path/$k", File(out, k))
            }
        }
        copy("bot", home(ctx))
    }

    /** Called from Python (panel_android.py) when Start is pressed or the bot has to be restarted. */
    @JvmStatic
    fun startBot() {
        val i = Intent(app, BotService::class.java)
        if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i) else app.startService(i)
    }

    /** Ends the bot process for sure (after it was asked to stop through stop.flag). */
    @JvmStatic
    fun killBot() {
        app.stopService(Intent(app, BotService::class.java))
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        for (p in am.runningAppProcesses ?: emptyList()) {
            if (p.processName.endsWith(":bot")) android.os.Process.killProcess(p.pid)
        }
    }
}

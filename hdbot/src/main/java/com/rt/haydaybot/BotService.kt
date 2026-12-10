package com.rt.haydaybot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Runs the bot in its own process (":bot"), exactly like the separate bot process on the PC:
 * if the bot ends itself (watchdog, restart request) only this process goes, and the panel starts it again.
 */
class BotService : Service() {
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Bridge.app = applicationContext
        startForeground(7, note())
        if (!running) {
            running = true
            thread(name = "hayday-bot") {
                try {
                    Bridge.unpack(this)
                    if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                    Python.getInstance().getModule("hd_entry").callAttr("run", Bridge.home(this).absolutePath)
                } catch (e: Throwable) {
                    File(Bridge.home(this), "bot_log.txt")
                        .appendText("[app] bot process error: " + android.util.Log.getStackTraceString(e) + "\n")
                } finally {
                    stopForeground(true)
                    stopSelf()
                    exitProcess(0)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun note(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("bot", "HayDay Bot", NotificationManager.IMPORTANCE_LOW))
        }
        val flags = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val stop = PendingIntent.getBroadcast(this, 1, Intent(this, StopReceiver::class.java), flags)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), flags)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "bot") else Notification.Builder(this)
        return b.setContentTitle("HayDay Bot is running")
            .setContentText("Developer: RT  -  tap to open, or press Stop")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }
}

/** "Stop" on the notification: the bot sees stop.flag and ends, the panel does not restart it. */
class StopReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        runCatching { File(Bridge.home(ctx), "stop.flag").writeText("stop") }
    }
}

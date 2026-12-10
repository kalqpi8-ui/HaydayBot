package com.rt.haydaybot

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import java.io.File
import android.webkit.WebView
import android.webkit.WebViewClient
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlin.concurrent.thread

/** The app's only screen: the same colourful control panel as on the PC (Start / Stop / log / settings). */
class MainActivity : Activity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Bridge.app = applicationContext
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        setContentView(web)
        web.loadData("<body style='font-family:sans-serif;padding:24px'>Starting HayDay Bot&hellip;</body>", "text/html", "utf-8")
        thread {
            val url = try {
                Bridge.unpack(this)
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                Python.getInstance().getModule("panel_android")
                    .callAttr("start", Bridge.home(this).absolutePath).toString()
            } catch (e: Throwable) {
                val msg = android.util.Log.getStackTraceString(e)
                runOnUiThread { web.loadData("<pre>" + android.text.TextUtils.htmlEncode(msg) + "</pre>", "text/html", "utf-8") }
                null
            }
            if (url != null) runOnUiThread { web.loadUrl(url) }
        }
    }

    private var askedOverlay = false

    override fun onResume() {
        super.onResume()
        // the panel covers the game: the bot waits while it is on screen
        runCatching { File(Bridge.home(this).also { it.mkdirs() }, "pause_panel.flag").writeText("panel") }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            if (!askedOverlay) {
                askedOverlay = true      // once: Android's own screen where the user allows the floating button
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            }
        } else {
            val i = Intent(this, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        }
    }

    override fun onPause() {
        runCatching { File(Bridge.home(this), "pause_panel.flag").delete() }
        super.onPause()
    }

    override fun onBackPressed() {
        moveTaskToBack(true)          // keep the panel (and the bot) alive
    }
}

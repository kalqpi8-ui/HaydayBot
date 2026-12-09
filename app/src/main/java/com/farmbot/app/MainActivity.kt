package com.farmbot.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var apiKey: EditText
    private lateinit var crop: EditText
    private lateinit var model: EditText
    private lateinit var maxCalls: EditText
    private lateinit var sellEnabled: CheckBox
    private lateinit var sellPrice: EditText
    private lateinit var keepInSilo: EditText

    private val refresh = object : Runnable {
        override fun run() {
            updateStatus()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusView = findViewById(R.id.status)
        apiKey = findViewById(R.id.apiKey)
        crop = findViewById(R.id.crop)
        model = findViewById(R.id.model)
        maxCalls = findViewById(R.id.maxCalls)
        sellEnabled = findViewById(R.id.sellEnabled)
        sellPrice = findViewById(R.id.sellPrice)
        keepInSilo = findViewById(R.id.keepInSilo)

        val p = Prefs.get(this)
        // One-time move to the new default: keep 10 wheat in the silo (the user asked for 10).
        if (!p.getBoolean("keep10_migrated", false)) {
            p.edit().putInt(Prefs.KEEP_IN_SILO, Prefs.DEFAULT_KEEP_IN_SILO).putBoolean("keep10_migrated", true).apply()
        }
        // The AI is now only used for selling and recovery, so default to the stronger model.
        if (p.getString(Prefs.MODEL, null) == Prefs.OLD_DEFAULT_MODEL) {
            p.edit().putString(Prefs.MODEL, Prefs.DEFAULT_MODEL).apply()
        }
        apiKey.setText(p.getString(Prefs.API_KEY, ""))
        crop.setText(p.getString(Prefs.CROP, Prefs.DEFAULT_CROP))
        model.setText(p.getString(Prefs.MODEL, Prefs.DEFAULT_MODEL))
        maxCalls.setText(p.getInt(Prefs.MAX_CALLS, Prefs.DEFAULT_MAX_CALLS).toString())
        sellEnabled.isChecked = p.getBoolean(Prefs.SELL_ENABLED, true)
        sellPrice.setText(p.getInt(Prefs.SELL_PRICE, Prefs.DEFAULT_SELL_PRICE).toString())
        keepInSilo.setText(p.getInt(Prefs.KEEP_IN_SILO, Prefs.DEFAULT_KEEP_IN_SILO).toString())

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener { startBot() }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, BotService::class.java))
            toast("Bot stopped")
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        save()
        handler.removeCallbacks(refresh)
    }

    private fun updateStatus() {
        val a11y = if (FarmAccessibilityService.instance != null) "ON" else "OFF"
        val bot = if (BotService.running) BotService.status else "Stopped"
        statusView.text = "FarmBot v${Prefs.version(this)}\nAccessibility: $a11y\nBot: $bot"
    }

    private fun save() {
        Prefs.get(this).edit()
            .putString(Prefs.API_KEY, apiKey.text.toString().trim())
            .putString(Prefs.CROP, crop.text.toString().trim().ifEmpty { Prefs.DEFAULT_CROP })
            .putString(Prefs.MODEL, model.text.toString().trim().ifEmpty { Prefs.DEFAULT_MODEL })
            .putInt(Prefs.MAX_CALLS, maxCalls.text.toString().toIntOrNull() ?: Prefs.DEFAULT_MAX_CALLS)
            .putBoolean(Prefs.SELL_ENABLED, sellEnabled.isChecked)
            .putInt(Prefs.SELL_PRICE, (sellPrice.text.toString().toIntOrNull() ?: Prefs.DEFAULT_SELL_PRICE).coerceAtLeast(1))
            .putInt(Prefs.KEEP_IN_SILO, (keepInSilo.text.toString().toIntOrNull() ?: Prefs.DEFAULT_KEEP_IN_SILO).coerceAtLeast(0))
            .apply()
    }

    private fun startBot() {
        save()
        if (apiKey.text.isNullOrBlank()) {
            toast("Enter your Anthropic API key first")
            return
        }
        if (BotService.running) {
            toast("Bot is already running")
            return
        }
        statusView.text = "Checking root…"
        // su can block while LDPlayer shows its SuperUser prompt, so run it off the UI thread.
        Thread {
            val hasRoot = Root.available()
            if (hasRoot && FarmAccessibilityService.instance == null) {
                runCatching { Root.enableAccessibility(this) }
                repeat(30) {
                    if (FarmAccessibilityService.instance != null) return@repeat
                    Thread.sleep(200)
                }
            }
            runOnUiThread { continueStart(hasRoot) }
        }.start()
    }

    private fun continueStart(hasRoot: Boolean) {
        if (FarmAccessibilityService.instance == null) {
            toast(
                if (hasRoot) "Couldn't turn on Accessibility automatically. Use button 1."
                else "No root. Turn on FarmBot in Accessibility first (button 1)."
            )
            return
        }
        if (hasRoot) {
            val intent = Intent(this, BotService::class.java).putExtra(BotService.EXTRA_ROOT, true)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
            toast("Started in root mode")
            launchHayDay()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            toast("Screen capture permission is needed")
            return
        }
        val intent = Intent(this, BotService::class.java)
            .putExtra(BotService.EXTRA_CODE, resultCode)
            .putExtra(BotService.EXTRA_DATA, data)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        launchHayDay()
    }

    private fun launchHayDay() {
        val launch = packageManager.getLaunchIntentForPackage(Prefs.HAYDAY_PACKAGE)
        if (launch != null) startActivity(launch) else toast("Hay Day not found. Open it yourself.")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_CAPTURE = 1
        private const val REQ_NOTIF = 2
    }
}

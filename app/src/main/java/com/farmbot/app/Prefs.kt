package com.farmbot.app

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val API_KEY = "api_key"
    const val CROP = "crop"
    const val MODEL = "model"
    const val MAX_CALLS = "max_calls"
    const val SELL_ENABLED = "sell_enabled"
    const val SELL_PRICE = "sell_price"
    const val KEEP_IN_SILO = "keep_in_silo"
    const val CALLS_DAY = "calls_day"
    const val CALLS_COUNT = "calls_count"

    const val DEFAULT_MODEL = "claude-sonnet-5-5"
    const val OLD_DEFAULT_MODEL = "claude-haiku-5-5"
    const val DEFAULT_CROP = "wheat"
    const val DEFAULT_MAX_CALLS = 1500
    const val DEFAULT_SELL_PRICE = 1
    const val DEFAULT_KEEP_IN_SILO = 10

    const val HAYDAY_PACKAGE = "com.supercell.hayday"

    /** e.g. "0.8 · build 8", from the APK itself. */
    fun version(ctx: Context): String = runCatching {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    fun get(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("farmbot", Context.MODE_PRIVATE)
}

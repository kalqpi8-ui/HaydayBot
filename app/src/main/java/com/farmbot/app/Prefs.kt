package com.farmbot.app

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val API_KEY = "api_key"
    const val CROP = "crop"
    const val MODEL = "model"
    const val MAX_CALLS = "max_calls"
    const val CALLS_DAY = "calls_day"
    const val CALLS_COUNT = "calls_count"

    const val DEFAULT_MODEL = "claude-haiku-5-5"
    const val DEFAULT_CROP = "wheat"
    const val DEFAULT_MAX_CALLS = 1500

    const val HAYDAY_PACKAGE = "com.supercell.hayday"

    fun get(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("farmbot", Context.MODE_PRIVATE)
}

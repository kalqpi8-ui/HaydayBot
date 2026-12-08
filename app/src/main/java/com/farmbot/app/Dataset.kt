package com.farmbot.app

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream

/**
 * Saves each screenshot with the model's answer. Useful for debugging, and
 * later as ready-labelled data for training a local detector.
 */
object Dataset {
    private const val KEEP = 300

    fun save(ctx: Context, frame: Bitmap, decisionJson: String) {
        runCatching {
            val dir = ctx.getExternalFilesDir("dataset") ?: return
            val stamp = System.currentTimeMillis()
            FileOutputStream(File(dir, "$stamp.jpg")).use {
                frame.compress(Bitmap.CompressFormat.JPEG, 75, it)
            }
            File(dir, "$stamp.json").writeText(decisionJson)

            val files = dir.listFiles()?.sortedBy { it.name } ?: return
            if (files.size > KEEP * 2) files.take(files.size - KEEP * 2).forEach { it.delete() }
        }
    }
}

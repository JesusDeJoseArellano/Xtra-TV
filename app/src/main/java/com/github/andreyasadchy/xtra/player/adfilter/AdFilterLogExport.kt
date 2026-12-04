package com.github.andreyasadchy.xtra.player.adfilter

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves the ad blocking log to the public Downloads folder, where file managers and apps like
 * Send Files to TV can reach it (since Android 11 they can't read the app's own folder in
 * Android/data).
 */
object AdFilterLogExport {

    sealed class Result {
        class Saved(val name: String) : Result()
        /** Android 9 and older: storage permission needed first. */
        object NeedsPermission : Result()
        class Failed(val reason: String) : Result()
    }

    const val PERMISSION = Manifest.permission.WRITE_EXTERNAL_STORAGE

    fun save(context: Context): Result {
        val name = "xtra-tv-adblock-log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        val text = AdFilterLog.fullText().ifBlank { "(empty)" }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return Result.Failed("no Downloads folder")
                resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } ?: return Result.Failed("couldn't write")
            } else {
                if (ContextCompat.checkSelfPermission(context, PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                    return Result.NeedsPermission
                }
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                File(dir, name).writeText(text)
            }
            Result.Saved(name)
        } catch (e: Exception) {
            Result.Failed(e.message ?: e.javaClass.simpleName)
        }
    }
}

package com.github.andreyasadchy.xtra.player.adfilter

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.content.Intent
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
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

    private fun fileName() = "xtra-tv-adblock-log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"

    /**
     * A share intent with the whole log as a text file, for apps like LocalSend (no file manager
     * or Downloads folder needed); null if it couldn't be written.
     */
    fun shareIntent(context: Context): Intent? {
        return try {
            val dir = File(context.cacheDir, "shared-logs").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, fileName())
            file.writeText(AdFilterLog.fullText().ifBlank { "(empty)" })
            val uri = FileProvider.getUriForFile(context, context.packageName + ".logprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Intent.createChooser(send, file.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            null
        }
    }

    fun save(context: Context): Result {
        val name = fileName()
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

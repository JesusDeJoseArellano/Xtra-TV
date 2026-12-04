package com.github.andreyasadchy.xtra.player.adfilter

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the ad filter did during ad breaks: which backups were tried and had ads, what was played,
 * how far behind the live archive was, how long the picture waited. Kept in memory (the last
 * [MAX_LINES] lines, shown in Settings > Playback) and appended to [file] when set
 * (`Android/data/<app>/files/adfilter-log.txt`), so it can be read after a session.
 */
object AdFilterLog {

    private const val MAX_LINES = 500
    private const val MAX_FILE_BYTES = 512 * 1024L

    private val lines = ArrayDeque<String>()
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile
    var file: File? = null

    fun log(message: String) {
        synchronized(this) {
            val line = time.format(Date()) + " " + message
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
            file?.let { file ->
                try {
                    if (file.length() > MAX_FILE_BYTES) {
                        file.renameTo(File(file.path + ".1"))
                    }
                    file.appendText(line + "\n")
                } catch (e: Exception) {
                }
            }
        }
    }

    /** The log, newest line last: from the file if there is one, else from memory. */
    fun text(maxLines: Int = MAX_LINES): String {
        synchronized(this) {
            val fromFile = file?.takeIf { it.exists() }?.let { file ->
                try {
                    file.readLines().takeLast(maxLines)
                } catch (e: Exception) {
                    null
                }
            }
            return (fromFile ?: lines.toList().takeLast(maxLines)).joinToString("\n")
        }
    }

    /** The whole log kept: the previous file (if the log was rotated) then the current one, or memory. */
    fun fullText(): String {
        synchronized(this) {
            val current = file?.takeIf { it.exists() } ?: return lines.joinToString("\n")
            return try {
                val previous = File(current.path + ".1").takeIf { it.exists() }?.readText().orEmpty()
                previous + current.readText()
            } catch (e: Exception) {
                lines.joinToString("\n")
            }
        }
    }

    fun clear() {
        synchronized(this) {
            lines.clear()
            file?.let {
                it.delete()
                File(it.path + ".1").delete()
            }
        }
    }
}

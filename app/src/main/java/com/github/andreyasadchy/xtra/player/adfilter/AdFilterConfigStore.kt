package com.github.andreyasadchy.xtra.player.adfilter

import java.io.File

/**
 * Keeps the current [AdFilterConfig]: the built-in defaults, replaced by the last config file
 * downloaded from [url] (cached in a file so it also applies offline and right after a restart).
 * The file is downloaded at most every [MAX_AGE_MS].
 */
object AdFilterConfigStore {

    const val DEFAULT_URL = "https://raw.githubusercontent.com/JesusDeJoseArellano/Xtra-TV/master/adfilter-config.json"
    private const val MAX_AGE_MS = 6 * 60 * 60 * 1000L
    private const val FAILED_RETRY_MS = 15 * 60 * 1000L

    @Volatile
    var current: AdFilterConfig = AdFilterConfig.DEFAULT
        private set

    @Volatile
    private var loadedCache = false

    @Volatile
    private var nextFetchAt = 0L

    /** Applies the cached file once, then downloads a new one if it's due. Blocking; call off the main thread. */
    fun refresh(url: String?, cacheFile: File, fetchText: (String) -> String?, now: Long = System.currentTimeMillis()) {
        synchronized(this) {
            if (!loadedCache) {
                loadedCache = true
                try {
                    if (cacheFile.exists()) {
                        AdFilterConfig.parse(cacheFile.readText())?.let { current = it }
                        nextFetchAt = cacheFile.lastModified() + MAX_AGE_MS
                    }
                } catch (e: Exception) {
                }
            }
        }
        if (url.isNullOrBlank()) {
            current = AdFilterConfig.DEFAULT
            return
        }
        if (now < nextFetchAt) return
        nextFetchAt = now + FAILED_RETRY_MS
        val text = try {
            fetchText(url)
        } catch (e: Exception) {
            null
        }
        val config = text?.let { AdFilterConfig.parse(it) }
        if (config == null) {
            AdFilterLog.log("config: couldn't load $url, keeping the current settings")
            return
        }
        if (config != current) {
            AdFilterLog.log("config: new settings from $url: $config")
        }
        current = config
        nextFetchAt = now + MAX_AGE_MS
        try {
            cacheFile.writeText(text)
        } catch (e: Exception) {
        }
    }
}

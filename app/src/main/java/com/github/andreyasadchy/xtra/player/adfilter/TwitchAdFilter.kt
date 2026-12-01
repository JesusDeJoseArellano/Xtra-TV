package com.github.andreyasadchy.xtra.player.adfilter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Keeps Twitch's stitched ads out of a live stream by rewriting its playlists.
 *
 * Until the first ad break, playlists pass through unchanged. When a media playlist contains
 * ads, the same quality is loaded from other player types (embed, popout, android autoplay),
 * which are often ad-free, and the first clean one is stitched into one continuous playlist.
 * If none is clean, the ad segments are cut out of Twitch's playlist instead.
 *
 * Called from the player's loader threads; network calls are blocking.
 *
 * @param fetchText loads a URL and returns its text, or null on failure
 * @param loadBackupMasterUrl returns the multivariant playlist URL of this stream for a
 * platform and player type, or null on failure
 * @param onAdBreak called when an ad break starts (true) or ends (false)
 */
class TwitchAdFilter(
    private val fetchText: (url: String) -> String?,
    private val loadBackupMasterUrl: (platform: String, playerType: String) -> String?,
    private val onAdBreak: (Boolean) -> Unit,
) {

    class Variant(val name: String, val bandwidth: Long, val pixels: Int, val url: String)

    private class Clean(val text: String, val url: String, val source: String, val exact: Boolean)

    /** Player types tried for an ad-free copy, in order of preference (player type, platform). */
    private val backupTypes = listOf("embed" to "web", "popout" to "web", "autoplay" to "android")

    private val lock = Any()

    @Volatile
    private var primary: List<Variant> = emptyList()
    private val backups = ConcurrentHashMap<String, Pair<List<Variant>, Long>>()

    /** The backup that was ad-free last time; tried first on the next refresh. */
    @Volatile
    private var lastGoodType: String? = null

    /** One continuous playlist per quality, created at the first ad break. */
    private val stitchers = HashMap<String, PlaylistStitcher>()

    /** Last ad-free playlist per quality, to start a stitcher with what the player already has. */
    private val lastPlaylists = HashMap<String, Pair<String, String>>()
    private var inAdBreak = false

    fun onMultivariantPlaylist(text: String, url: String) {
        primary = parseVariants(text, url)
    }

    fun onMediaPlaylist(text: String, url: String): String {
        val name = primary.find { it.url == url }?.name.orEmpty()
        val key = name.ifEmpty { url.substringBefore('?') }
        val hasAds = text.contains("stitched")
        reportAdBreak(hasAds)
        if (!hasAds) {
            synchronized(lock) {
                val stitcher = stitchers[key]
                if (stitcher == null) {
                    lastPlaylists[key] = text to url
                    return text
                }
                return stitcher.update(text, url, SOURCE_PRIMARY, false)
            }
        }
        val clean = try {
            cleanPlaylist(name)
        } catch (e: Exception) {
            null
        }
        synchronized(lock) {
            val stitcher = stitchers.getOrPut(key) {
                PlaylistStitcher().also { stitcher ->
                    lastPlaylists.remove(key)?.let { (lastText, lastUrl) ->
                        stitcher.update(lastText, lastUrl, SOURCE_PRIMARY, false)
                    }
                }
            }
            return if (clean != null) {
                stitcher.update(clean.text, clean.url, clean.source, false)
            } else {
                // No ad-free backup right now: keep Twitch's stream with the ad segments cut out.
                stitcher.update(text, url, SOURCE_PRIMARY, true)
            }
        }
    }

    private fun reportAdBreak(ads: Boolean) {
        val changed = synchronized(lock) {
            (inAdBreak != ads).also { inAdBreak = ads }
        }
        if (changed) onAdBreak(ads)
    }

    /**
     * An ad-free playlist for the same quality from another player type. Tries the backup that
     * worked last time first, then the others at the same time, so a refresh during an ad break
     * stays fast.
     */
    private fun cleanPlaylist(name: String): Clean? {
        val target = primary.find { it.name == name }
        lastGoodType?.let { good ->
            backupTypes.find { it.first == good }?.let { entry ->
                clean(entry, target, name)?.takeIf { it.exact }?.let { return it }
            }
        }
        val others = backupTypes.filter { it.first != lastGoodType }
        val results = runBlocking(Dispatchers.IO) {
            others.map { entry -> async { clean(entry, target, name) } }.awaitAll()
        }.filterNotNull()
        // The same quality if a backup has it, otherwise the first in order of preference.
        val found = results.minWithOrNull(
            compareBy<Clean>({ if (it.exact) 0 else 1 }, { result -> backupTypes.indexOfFirst { it.first == result.source } })
        )
        lastGoodType = found?.source
        return found
    }

    private fun clean(entry: Pair<String, String>, target: Variant?, name: String): Clean? {
        val variants = backupVariants(entry.first, entry.second) ?: return null
        val pick = best(variants, target, name) ?: return null
        val text = fetchText(pick.url) ?: return null
        if (text.contains("stitched")) return null
        return Clean(text, pick.url, entry.first, pick.name == name)
    }

    private fun backupVariants(playerType: String, platform: String): List<Variant>? {
        backups[playerType]?.let { (variants, time) ->
            if ((System.nanoTime() / 1_000_000) - time < BACKUP_CACHE_MS) return variants
        }
        val masterUrl = loadBackupMasterUrl(platform, playerType) ?: return null
        val text = fetchText(masterUrl) ?: return null
        val variants = parseVariants(text, masterUrl).takeIf { it.isNotEmpty() } ?: return null
        backups[playerType] = variants to (System.nanoTime() / 1_000_000)
        return variants
    }

    private fun best(variants: List<Variant>, target: Variant?, name: String): Variant? {
        variants.find { it.name == name }?.let { return it }
        if (target == null) return variants.firstOrNull()
        return if (target.pixels > 0) {
            variants.minByOrNull { abs(it.pixels - target.pixels) }
        } else {
            variants.minByOrNull { abs(it.bandwidth - target.bandwidth) }
        }
    }

    companion object {
        private const val SOURCE_PRIMARY = "primary"
        private const val BACKUP_CACHE_MS = 10 * 60 * 1000L

        fun parseVariants(text: String, baseUrl: String): List<Variant> {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val result = mutableListOf<Variant>()
            lines.forEachIndexed { index, line ->
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val uri = lines.getOrNull(index + 1)?.takeUnless { it.startsWith("#") } ?: return@forEachIndexed
                    val resolution = attribute("RESOLUTION", line)?.split('x')
                    val pixels = if (resolution?.size == 2) {
                        (resolution[0].toIntOrNull() ?: 0) * (resolution[1].toIntOrNull() ?: 0)
                    } else 0
                    result.add(Variant(
                        name = attribute("VIDEO", line).orEmpty(),
                        bandwidth = attribute("BANDWIDTH", line)?.toLongOrNull() ?: 0L,
                        pixels = pixels,
                        url = PlaylistStitcher.resolve(baseUrl, uri),
                    ))
                }
            }
            return result
        }

        fun attribute(key: String, line: String): String? {
            for (needle in listOf(":$key=", ",$key=")) {
                val start = line.indexOf(needle)
                if (start == -1) continue
                val rest = line.substring(start + needle.length)
                return if (rest.startsWith('"')) {
                    val end = rest.indexOf('"', 1)
                    if (end == -1) null else rest.substring(1, end)
                } else {
                    rest.substringBefore(',')
                }
            }
            return null
        }
    }
}

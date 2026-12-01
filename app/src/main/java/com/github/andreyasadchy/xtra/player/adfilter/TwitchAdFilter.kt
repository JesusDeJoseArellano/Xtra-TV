package com.github.andreyasadchy.xtra.player.adfilter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Keeps Twitch's stitched ads out of a live stream, the way TwitchAdSolutions' "vaft" script does,
 * rebuilt for ExoPlayer on Android TV.
 *
 * - A media playlist has an ad break when it contains Twitch's ad marker ("stitched").
 * - During an ad break the same quality is loaded from backup player types (embed, popout, then
 *   Android autoplay), each with its own playback access token. The first one without ads is used.
 * - A backup's multivariant playlist (its token session) is kept and reused only while it stays
 *   ad-free. As soon as it shows ads it's thrown away and a fresh token is requested, so a session
 *   that Twitch has flagged for ads isn't kept around.
 * - Backups are matched to the quality being watched by name, then resolution and frame rate,
 *   then the closest resolution.
 * - If every backup has ads, the ad segments (#EXTINF without ",live") are cut out of Twitch's
 *   playlist instead, and low latency prefetch is turned off so ad segments can't sneak in.
 * - During a pre-roll, one ad segment per refresh is requested in the background (and thrown
 *   away), like vaft does, so Twitch counts the pre-roll as played and ends it sooner.
 *
 * [PlaylistStitcher] turns all of this into one continuous playlist, so the player doesn't
 * stall or replay when switching between Twitch's stream and a backup.
 *
 * Called from the player's loader threads; network calls are blocking.
 *
 * @param fetchText loads a URL and returns its text, or null on failure
 * @param loadBackupMasterUrl returns the multivariant playlist URL of this stream for a
 * platform and player type (with a new access token), or null on failure
 * @param onAdBreak called when an ad break starts (true) or ends (false)
 */
class TwitchAdFilter(
    private val fetchText: (url: String) -> String?,
    private val loadBackupMasterUrl: (platform: String, playerType: String) -> String?,
    private val onAdBreak: (Boolean) -> Unit,
) {

    class Variant(
        val name: String,
        val bandwidth: Long,
        val resolution: String?,
        val frameRate: String?,
        val pixels: Int,
        val url: String,
    )

    private class Clean(val text: String, val url: String, val source: String, val exact: Boolean)

    private val lock = Any()

    @Volatile
    private var primary: List<Variant> = emptyList()

    /** Multivariant playlists of backup player types, kept while they are ad-free. */
    private val backups = ConcurrentHashMap<String, Pair<List<Variant>, Long>>()

    /** When each backup type may ask for a new access token again, after its last one had ads. */
    private val retryAt = ConcurrentHashMap<String, Long>()

    /** The backup that was ad-free last time; tried first on the next refresh. */
    @Volatile
    private var lastGoodType: String? = null

    /** One continuous playlist per quality, created at the first ad break. */
    private val stitchers = HashMap<String, PlaylistStitcher>()

    /** Last ad-free playlist per quality, to start a stitcher with what the player already has. */
    private val lastPlaylists = HashMap<String, Pair<String, String>>()
    private var inAdBreak = false

    /** Pre-roll ad segments already requested. */
    private val requestedAds = ConcurrentHashMap.newKeySet<String>()

    fun onMultivariantPlaylist(text: String, url: String) {
        primary = parseVariants(text, url)
    }

    fun onMediaPlaylist(text: String, url: String): String {
        val target = primary.find { it.url == url }
        val key = target?.name?.takeIf { it.isNotEmpty() } ?: url.substringBefore('?')
        val hasAds = text.contains(AD_SIGNIFIER)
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
        if (!isMidroll(text)) {
            requestOneAdSegment(text, url)
        }
        val clean = try {
            cleanPlaylist(target)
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
        if (changed) {
            if (!ads) {
                requestedAds.clear()
                retryAt.clear()
            }
            onAdBreak(ads)
        }
    }

    private fun isMidroll(text: String): Boolean {
        return text.contains("\"MIDROLL\"") || text.contains("\"midroll\"")
    }

    private fun requestOneAdSegment(text: String, baseUrl: String) {
        val lines = text.lines()
        for (i in 0 until lines.size - 1) {
            val line = lines[i].trim()
            if (line.startsWith("#EXTINF") && !line.contains(",live")) {
                val segment = lines[i + 1].trim().takeIf { it.isNotEmpty() && !it.startsWith("#") } ?: continue
                val segmentUrl = PlaylistStitcher.resolve(baseUrl, segment)
                if (requestedAds.add(segmentUrl)) {
                    adRequester.execute { fetchText(segmentUrl) }
                    return
                }
            }
        }
    }

    /**
     * An ad-free playlist for the same quality from a backup player type. Tries the backup that
     * worked last time first, then the others at the same time, so a refresh during an ad break
     * stays fast. Prefers the same quality, then the order of [BACKUP_TYPES].
     */
    private fun cleanPlaylist(target: Variant?): Clean? {
        lastGoodType?.let { good ->
            BACKUP_TYPES.find { it.first == good }?.let { entry ->
                tryBackup(entry, target)?.takeIf { it.exact }?.let { return it }
            }
        }
        val others = BACKUP_TYPES.filter { it.first != lastGoodType }
        val results = runBlocking(Dispatchers.IO) {
            others.map { entry -> async { tryBackup(entry, target) } }.awaitAll()
        }.filterNotNull()
        val found = results.minWithOrNull(
            compareBy<Clean>({ if (it.exact) 0 else 1 }, { result -> BACKUP_TYPES.indexOfFirst { it.first == result.source } })
        )
        lastGoodType = found?.source
        return found
    }

    /**
     * The backup's playlist if it has no ads. A kept multivariant playlist whose stream now has
     * ads is dropped and a fresh one (new access token) is tried once. If a fresh one has ads
     * too, that type waits [FRESH_RETRY_MS] before asking for another token, so an ad break
     * where every backup has ads doesn't send a burst of token requests on every refresh
     * (the ad segments are cut out meanwhile).
     */
    private fun tryBackup(entry: Pair<String, String>, target: Variant?): Clean? {
        val (playerType, platform) = entry
        repeat(2) {
            val cached = backups[playerType]?.takeIf { now() - it.second < BACKUP_MAX_AGE_MS }?.first
            if (cached == null && now() < (retryAt[playerType] ?: 0L)) return null
            val variants = cached ?: freshBackup(playerType, platform) ?: return null
            val pick = pickVariant(variants, target)
            val text = pick?.let { fetchText(it.url) }
            if (pick != null && text != null && !text.contains(AD_SIGNIFIER)) {
                return Clean(text, pick.url, playerType, isSameQuality(pick, target))
            }
            backups.remove(playerType)
            if (cached == null) {
                retryAt[playerType] = now() + FRESH_RETRY_MS
                return null
            }
        }
        return null
    }

    private fun freshBackup(playerType: String, platform: String): List<Variant>? {
        val variants = loadBackupMasterUrl(platform, playerType)?.let { masterUrl ->
            fetchText(masterUrl)?.let { parseVariants(it, masterUrl) }
        }?.takeIf { it.isNotEmpty() }
        if (variants == null) {
            retryAt[playerType] = now() + FRESH_RETRY_MS
            return null
        }
        backups[playerType] = variants to now()
        return variants
    }

    private fun isSameQuality(pick: Variant, target: Variant?): Boolean {
        if (target == null) return true
        return (target.name.isNotEmpty() && pick.name == target.name) ||
                (target.resolution != null && pick.resolution == target.resolution)
    }

    private fun now() = System.nanoTime() / 1_000_000

    companion object {
        const val AD_SIGNIFIER = "stitched"
        private const val SOURCE_PRIMARY = "primary"
        private const val BACKUP_MAX_AGE_MS = 10 * 60 * 1000L
        private const val FRESH_RETRY_MS = 6_000L

        /** One background thread, shared by every stream, for pre-roll ad segment requests. */
        private val adRequester = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TwitchAdFilter").apply { isDaemon = true }
        }

        /** Player types tried for an ad-free copy, in order of preference (player type, platform). */
        private val BACKUP_TYPES = listOf("embed" to "web", "popout" to "web", "autoplay" to "android")

        /** Same name, else same resolution (and frame rate if possible), else the closest resolution. */
        fun pickVariant(variants: List<Variant>, target: Variant?): Variant? {
            val list = variants.filter { !it.name.startsWith("audio", true) }.ifEmpty { variants }
            if (target == null) return list.firstOrNull()
            if (target.name.isNotEmpty()) {
                list.find { it.name == target.name }?.let { return it }
            }
            if (target.resolution != null) {
                val sameResolution = list.filter { it.resolution == target.resolution }
                (sameResolution.find { it.frameRate == target.frameRate } ?: sameResolution.firstOrNull())?.let { return it }
            }
            return if (target.pixels > 0) {
                list.filter { it.pixels > 0 }.minByOrNull { abs(it.pixels - target.pixels) } ?: list.firstOrNull()
            } else {
                list.minByOrNull { abs(it.bandwidth - target.bandwidth) }
            }
        }

        fun parseVariants(text: String, baseUrl: String): List<Variant> {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val result = mutableListOf<Variant>()
            lines.forEachIndexed { index, line ->
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val uri = lines.getOrNull(index + 1)?.takeUnless { it.startsWith("#") } ?: return@forEachIndexed
                    val resolution = attribute("RESOLUTION", line)
                    val size = resolution?.split('x')
                    val pixels = if (size?.size == 2) {
                        (size[0].toIntOrNull() ?: 0) * (size[1].toIntOrNull() ?: 0)
                    } else 0
                    result.add(Variant(
                        name = attribute("VIDEO", line).orEmpty(),
                        bandwidth = attribute("BANDWIDTH", line)?.toLongOrNull() ?: 0L,
                        resolution = resolution,
                        frameRate = attribute("FRAME-RATE", line),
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

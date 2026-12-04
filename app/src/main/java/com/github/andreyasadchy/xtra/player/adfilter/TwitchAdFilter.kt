package com.github.andreyasadchy.xtra.player.adfilter

import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs

/**
 * Keeps Twitch's stitched ads out of a live stream, the way TwitchAdSolutions' "vaft" script does,
 * rebuilt for ExoPlayer on Android TV. No ad segment is ever handed to the player: at worst the
 * picture waits until the ad is over.
 *
 * - Ads are found per segment. Twitch titles every segment: "live" for the stream, the ad's source
 *   and ID ("DCM|…", "Amazon|…") for an ad. While the playlist carries Twitch's ad marker
 *   ("stitched"), every segment not titled "live" counts as an ad; without the marker, only
 *   segments with an ad title do (Twitch can drop the marker while ad segments are still listed).
 * - If the newest segments of Twitch's own playlist are live, the ads in it are behind the live
 *   edge (the break has ended, or is announced but hasn't started): the stream keeps playing from
 *   Twitch's playlist with the ad segments cut out. Twitch keeps the marker for 20-30 seconds after
 *   the last ad, so this returns to full quality that much sooner. Low latency prefetch is left out
 *   while the marker is there, since an ad's first segments are listed as prefetch first.
 * - When the newest segments are ads, the same quality is loaded from backup player types, each
 *   with its own playback access token, and the first whose newest segments are live is used.
 * - A backup whose stream has ads is kept and checked again on the next refresh, instead of being
 *   replaced with a new access token: a new token is a new viewer session, which Twitch gives an
 *   ad of its own, so replacing ad-laden sessions over and over never gets an ad-free one. A
 *   session is replaced after [SESSION_HOLD_MS] of ads; the 360p types (autoplay,
 *   picture-by-picture) are kept for the whole break.
 * - Backup types: embed, popout, mobile_web (full quality), then Android autoplay and
 *   picture-by-picture (360p). At the start of a stream (pre-rolls), the PlayStation player
 *   (site on platform ps4) is tried as well; it is ad-free on pre-rolls but not on mid-rolls.
 * - Backups are matched to the quality being watched by name, then resolution and frame rate,
 *   then the closest resolution. A lower quality is used when it's the only ad-free one.
 * - The backup search runs in the background and a playlist refresh waits for it at most
 *   [searchBudgetMs], so slow token requests can't empty the player's small live buffer.
 * - If nothing ad-free is found, the ad segments are cut out of Twitch's playlist.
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
 * @param searchBudgetMs how long a playlist refresh waits for the backup search
 * @param clock milliseconds, for tests
 */
class TwitchAdFilter(
    private val fetchText: (url: String) -> String?,
    private val loadBackupMasterUrl: (platform: String, playerType: String) -> String?,
    private val onAdBreak: (Boolean) -> Unit,
    private val searchBudgetMs: Long = SEARCH_BUDGET_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {

    class Variant(
        val name: String,
        val bandwidth: Long,
        val resolution: String?,
        val frameRate: String?,
        val pixels: Int,
        val url: String,
    )

    /** What a media playlist holds: whether it has ads, how many ad segments, and how many live segments end it. */
    class PlaylistInfo(val ads: Boolean, val adSegments: Int, val liveTail: Int) {
        /** No ads, or the ads are behind at least [MIN_LIVE_TAIL] live segments at the end. */
        val playable get() = !ads || liveTail >= MIN_LIVE_TAIL
    }

    private class Clean(val text: String, val url: String, val source: String, val exact: Boolean, val adsPresent: Boolean)

    /** A backup player type's multivariant playlist, i.e. its access token (viewer session). */
    private class Session(val variants: List<Variant>, val createdAt: Long) {
        /** Since when its stream has had ads, or null while it's ad-free. */
        @Volatile
        var adSince: Long? = null
    }

    private val lock = Any()
    private val createdAt = clock()

    @Volatile
    private var primary: List<Variant> = emptyList()

    /** Sessions of the backup types, by [id]. */
    private val sessions = ConcurrentHashMap<String, Session>()

    /** When each backup type may ask for a new access token again, after a failed request. */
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

    /** The backup search running for each quality, at most one at a time. */
    private val searches = ConcurrentHashMap<String, Future<Clean?>>()

    fun onMultivariantPlaylist(text: String, url: String) {
        primary = parseVariants(text, url)
    }

    fun onMediaPlaylist(text: String, url: String): String {
        val target = primary.find { it.url == url }
        val key = target?.name?.takeIf { it.isNotEmpty() } ?: url.substringBefore('?')
        val info = analyze(text)
        reportAdBreak(info.ads)
        if (!info.ads) {
            synchronized(lock) {
                val stitcher = stitchers[key]
                if (stitcher == null) {
                    lastPlaylists[key] = text to url
                    return text
                }
                return stitcher.update(text, url, SOURCE_PRIMARY, false)
            }
        }
        val midroll = isMidroll(text)
        if (!midroll && info.adSegments > 0) {
            requestOneAdSegment(text, url)
        }
        // Stream starts count as pre-rolls: Twitch often labels the ad right after opening a channel a mid-roll.
        val preroll = !midroll || now() - createdAt < COLD_START_MS
        val clean = if (info.playable) {
            // Twitch's own stream is live at its newest segments. If no ad has been listed yet, one is
            // coming: start looking for a backup now so it's ready when the ad reaches the live edge.
            if (info.adSegments == 0) {
                try {
                    startSearch(key, target, preroll)
                } catch (e: Exception) {
                }
            }
            null
        } else {
            try {
                cleanPlaylist(key, target, preroll)
            } catch (e: Exception) {
                null
            }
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
                stitcher.update(clean.text, clean.url, clean.source, clean.adsPresent)
            } else {
                // Twitch's stream with the ad segments cut out.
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
                searches.clear()
                // Sessions that had ads in this break aren't kept for the next one.
                sessions.values.removeIf { it.adSince != null }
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

    /** Starts a backup search for this quality unless one is already running. */
    private fun startSearch(key: String, target: Variant?, preroll: Boolean): Future<Clean?>? {
        return searches.compute(key) { _, running ->
            running?.takeUnless { it.isDone } ?: searchPool.submit(Callable { searchBackups(target, preroll) })
        }
    }

    /**
     * A playable playlist from a backup player type, or null if none was found within
     * [searchBudgetMs]. A search that runs longer keeps going in the background; the next refresh
     * starts a new one, which is quick because the sessions and the working backup are known by then.
     */
    private fun cleanPlaylist(key: String, target: Variant?, preroll: Boolean): Clean? {
        val search = startSearch(key, target, preroll) ?: return null
        return try {
            search.get(searchBudgetMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            null
        }
    }

    /**
     * Tries the backup that worked last time first, then the others at the same time. Returns an
     * ad-free one with the same quality as soon as it's found; otherwise, once all are done, the
     * best playable one: same quality first, then without ads at all, then the order of the types
     * (a lower quality beats cutting out ads, which leaves the player waiting with nothing to play).
     */
    private fun searchBackups(target: Variant?, preroll: Boolean): Clean? {
        val types = backupTypes(preroll)
        val found = mutableListOf<Clean>()
        val good = lastGoodType?.let { good -> types.find { id(it) == good } }
        if (good != null) {
            tryBackup(good, target)?.let { result ->
                if (result.exact && !result.adsPresent) return result
                found.add(result)
            }
        }
        val others = types.filter { it != good }
        val completion = ExecutorCompletionService<Clean?>(searchPool)
        others.forEach { entry -> completion.submit { tryBackup(entry, target) } }
        repeat(others.size) {
            val result = try {
                completion.take().get()
            } catch (e: Exception) {
                null
            }
            if (result != null) {
                if (result.exact && !result.adsPresent) {
                    lastGoodType = result.source
                    return result
                }
                found.add(result)
            }
        }
        val best = found.minWithOrNull(
            compareBy<Clean>({ if (it.exact) 0 else 1 }, { if (it.adsPresent) 1 else 0 }, { result -> types.indexOfFirst { id(it) == result.source } })
        )
        if (best != null) {
            lastGoodType = best.source
        }
        return best
    }

    /**
     * The backup's playlist if its newest segments are live. An ad-laden session is kept (see the
     * class description) until it has had ads for longer than its hold time.
     */
    private fun tryBackup(entry: Pair<String, String>, target: Variant?): Clean? {
        val id = id(entry)
        val session = sessions[id]?.takeIf { now() - it.createdAt < SESSION_MAX_AGE_MS }
            ?: newSession(entry)
            ?: return null
        val pick = pickVariant(session.variants, target)
        val text = pick?.let { fetchText(it.url) }
        if (pick == null || text == null) {
            sessions.remove(id, session)
            retryAt[id] = now() + FRESH_RETRY_MS
            return null
        }
        val info = analyze(text)
        if (info.playable) {
            session.adSince = null
            return Clean(text, pick.url, id, isSameQuality(pick, target), info.ads)
        }
        val since = session.adSince ?: now().also { session.adSince = it }
        if (now() - since >= holdTime(entry.first)) {
            sessions.remove(id, session)
        }
        return null
    }

    private fun newSession(entry: Pair<String, String>): Session? {
        val id = id(entry)
        if (now() < (retryAt[id] ?: 0L)) return null
        val (playerType, platform) = entry
        val variants = loadBackupMasterUrl(platform, playerType)?.let { masterUrl ->
            fetchText(masterUrl)?.let { parseVariants(it, masterUrl) }
        }?.takeIf { it.isNotEmpty() }
        if (variants == null) {
            retryAt[id] = now() + FRESH_RETRY_MS
            return null
        }
        return Session(variants, now()).also { sessions[id] = it }
    }

    private fun holdTime(playerType: String): Long {
        return if (playerType in WHOLE_BREAK_TYPES) Long.MAX_VALUE else SESSION_HOLD_MS
    }

    private fun backupTypes(preroll: Boolean): List<Pair<String, String>> {
        return if (preroll) listOf(PREROLL_TYPE) + BACKUP_TYPES else BACKUP_TYPES
    }

    private fun isSameQuality(pick: Variant, target: Variant?): Boolean {
        if (target == null) return true
        return (target.name.isNotEmpty() && pick.name == target.name) ||
                (target.resolution != null && pick.resolution == target.resolution)
    }

    private fun now() = clock()

    companion object {
        const val AD_SIGNIFIER = "stitched"
        private const val SOURCE_PRIMARY = "primary"

        /** Live segments that must end a playlist with ads for it to be played (with the ads cut out). */
        const val MIN_LIVE_TAIL = 2

        /** A backup session older than this gets a new access token. */
        private const val SESSION_MAX_AGE_MS = 10 * 60 * 1000L

        /** How long a full quality backup session with ads is kept before it gets a new access token. */
        const val SESSION_HOLD_MS = 60_000L

        /** Wait after a failed access token or playlist request before asking again. */
        private const val FRESH_RETRY_MS = 6_000L

        /** An ad this soon after the stream was opened is treated as a pre-roll. */
        private const val COLD_START_MS = 90_000L

        /**
         * How long a playlist refresh waits for the backup search. Long enough for the usual
         * token + playlist requests, short enough that Twitch's low latency buffer (about 2
         * seconds) isn't drained by one slow request.
         */
        const val SEARCH_BUDGET_MS = 2_000L

        /** One background thread, shared by every stream, for pre-roll ad segment requests. */
        private val adRequester = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TwitchAdFilter").apply { isDaemon = true }
        }

        /** Threads for backup searches, shared by every stream; idle threads stop after a minute. */
        private val searchPool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "TwitchAdFilter-search").apply { isDaemon = true }
        }

        /** Player types tried for an ad-free copy, in order of preference (player type, platform). */
        private val BACKUP_TYPES = listOf(
            "embed" to "web",
            "popout" to "web",
            "mobile_web" to "web",
            "autoplay" to "android",
            "picture-by-picture" to "web",
        )

        /**
         * Twitch's PlayStation player: measured ad-free at full quality on 41 of 41 channels with a
         * pre-roll (2026-11-26) while every web player type got the ad. It gets mid-rolls, so it's
         * only tried on pre-rolls.
         */
        private val PREROLL_TYPE = "site" to "ps4"

        /** 360p types whose sessions are kept for the whole break, however long they have ads. */
        private val WHOLE_BREAK_TYPES = setOf("autoplay", "picture-by-picture")

        private fun id(entry: Pair<String, String>) = entry.first + "-" + entry.second

        /** Ad titles look like "DCM|<id>" or "Amazon|<id>"; the stream's own segments are titled "live". */
        private val AD_TITLE = Regex("^[A-Za-z][\\w.-]*\\|")

        fun isAdTitle(title: String): Boolean {
            return !title.startsWith("live", true) && AD_TITLE.containsMatchIn(title)
        }

        fun analyze(text: String): PlaylistInfo {
            val marker = text.contains(AD_SIGNIFIER)
            var adSegments = 0
            var liveTail = 0
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (!line.startsWith("#EXTINF:")) continue
                val title = line.substringAfter(',', "").trim()
                val isAd = if (marker) title != "live" else isAdTitle(title)
                if (isAd) {
                    adSegments++
                    liveTail = 0
                } else {
                    liveTail++
                }
            }
            return PlaylistInfo(marker || adSegments > 0, adSegments, liveTail)
        }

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

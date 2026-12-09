package com.github.andreyasadchy.xtra.player.adfilter

import com.github.andreyasadchy.xtra.player.adblock.AdMarkers
import com.github.andreyasadchy.xtra.player.adblock.StreamVariant
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToLong
import kotlin.time.Instant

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
 *   session is replaced after [AdFilterConfig.sessionHoldMs] of ads; the 360p types (autoplay,
 *   picture-by-picture) are kept for the whole break.
 * - Backup types come from [AdFilterConfig]: by default embed, popout, mobile_web (full quality),
 *   then Android autoplay and picture-by-picture (360p). At the start of a stream (pre-rolls), the
 *   PlayStation player (site on platform ps4) is tried as well; it is ad-free on pre-rolls but not
 *   on mid-rolls.
 * - Backups are matched to the quality being watched by name, then resolution and frame rate,
 *   then the closest resolution. A lower quality is used when it's the only ad-free one.
 * - The backup search runs in the background and a playlist refresh waits for it at most
 *   [AdFilterConfig.searchBudgetMs], so slow token requests can't empty the player's live buffer.
 * - If no backup is playable and the user has set an ad break proxy (a server in a country
 *   without Twitch ads, e.g. luminous-ttv; [loadProxyMasterUrl]), the stream is loaded through it.
 *   Only then: the proxy never sees normal viewing.
 * - If that doesn't help either, the break is filled from the broadcast's live archive (its VOD,
 *   which Twitch records while the stream is live and which has no stitched ads), when there is
 *   one. The archive runs behind live, so the picture waits until the archive has recorded what
 *   comes after what was already played, then plays the stream as recorded; once the break is
 *   over, the stream jumps back to live. Archive segments are lined up with the live stream by
 *   their offset in the broadcast (Twitch's EXT-X-TWITCH-ELAPSED-SECS).
 * - Otherwise the ad segments are cut out of Twitch's playlist.
 * - During a pre-roll, one ad segment per refresh is requested in the background (and thrown
 *   away), like vaft does, so Twitch counts the pre-roll as played and ends it sooner.
 *
 * Every ad break is written to [log]: what each refresh played, which backups had ads, how far
 * behind the archive was, and how many refreshes gave the player nothing new.
 *
 * [PlaylistStitcher] turns all of this into one continuous playlist, so the player doesn't
 * stall or replay when switching between Twitch's stream, a backup and the archive.
 *
 * Called from the player's loader threads; network calls are blocking.
 *
 * @param fetchText loads a URL and returns its text, or null on failure
 * @param loadBackupMasterUrl returns the multivariant playlist URL of this stream for a
 * platform and player type (with a new access token), or null on failure
 * @param onAdBreak called when an ad break starts (true) or ends (false)
 * @param config tunable values; see [AdFilterConfig]
 * @param loadArchiveMasterUrl returns the multivariant playlist URL of this broadcast's live
 * archive (VOD), or null if there is none
 * @param loadProxyMasterUrl returns the ad break proxy's multivariant playlist URL for this
 * channel, or null if none is set
 * @param log receives one line per event during ad breaks
 * @param clock milliseconds, for tests
 */
class TwitchAdFilter(
    private val fetchText: (url: String) -> String?,
    private val loadBackupMasterUrl: (platform: String, playerType: String) -> String?,
    private val onAdBreak: (Boolean) -> Unit,
    private val config: AdFilterConfig = AdFilterConfig.DEFAULT,
    private val loadArchiveMasterUrl: () -> String? = { null },
    private val log: (String) -> Unit = {},
    private val loadProxyMasterUrl: () -> String? = { null },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : PlaylistFilter {

    /** For tests: the defaults with another search budget. */
    constructor(
        fetchText: (url: String) -> String?,
        loadBackupMasterUrl: (platform: String, playerType: String) -> String?,
        onAdBreak: (Boolean) -> Unit,
        searchBudgetMs: Long,
        clock: () -> Long = { System.nanoTime() / 1_000_000 },
    ) : this(fetchText, loadBackupMasterUrl, onAdBreak, AdFilterConfig.DEFAULT.copy(searchBudgetMs = searchBudgetMs), clock = clock)

    /** What a media playlist holds: whether it has ads, how many ad segments, and how many live segments end it. */
    class PlaylistInfo(val ads: Boolean, val adSegments: Int, val liveTail: Int, private val minLiveTail: Int = AdFilterConfig.DEFAULT.minLiveTail) {
        /** No ads, or the ads are behind at least [AdFilterConfig.minLiveTail] live segments at the end. */
        val playable get() = !ads || liveTail >= minLiveTail
    }

    private class Clean(val text: String, val url: String, val source: String, val exact: Boolean, val adsPresent: Boolean, val label: String)

    /** A backup player type's multivariant playlist, i.e. its access token (viewer session). */
    private class Session(val variants: List<StreamVariant>, val createdAt: Long) {
        /** Since when its stream has had ads, or null while it's ad-free. */
        @Volatile
        var adSince: Long? = null
    }

    /** What happened during the current ad break, for the log. */
    private class BreakStats(val startedAt: Long) {
        var polls = 0
        var waiting = 0
        val sources = HashMap<String, Int>()
        var preroll = false
    }

    private val lock = Any()
    private val createdAt = clock()

    @Volatile
    private var primary: List<StreamVariant> = emptyList()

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
    private var stats: BreakStats? = null

    /** Pre-roll ad segments already requested. */
    private val requestedAds = ConcurrentHashMap.newKeySet<String>()

    /** The backup search running for each quality, at most one at a time. */
    private val searches = ConcurrentHashMap<String, Future<Clean?>>()

    /** The live archive's variants, once found. */
    @Volatile
    private var archive: List<StreamVariant>? = null

    @Volatile
    private var archiveRetryAt = 0L
    private val archiveLoading = AtomicBoolean(false)

    /** The ad break proxy's variants and when they were loaded. */
    @Volatile
    private var proxyVariants: Pair<Long, List<StreamVariant>>? = null

    @Volatile
    private var proxyRetryAt = 0L

    /** Wall-clock time of the broadcast's start, from the live playlists (PROGRAM-DATE-TIME minus ELAPSED-SECS). */
    @Volatile
    private var broadcastStartMs: Long? = null

    override fun onMultivariantPlaylist(text: String, url: String) {
        primary = StreamVariant.parse(text, url)
    }

    override fun onMediaPlaylist(text: String, url: String): String {
        val target = primary.find { it.url == url }
        val key = target?.name?.takeIf { it.isNotEmpty() } ?: url.substringBefore('?')
        val info = analyze(text, config)
        updateBroadcastStart(text)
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
        if (config.archiveFill) {
            warmArchive()
        }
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
            } ?: try {
                proxyPlaylist(target)
            } catch (e: Exception) {
                null
            } ?: if (config.archiveFill) {
                try {
                    archivePlaylist(target, text)
                } catch (e: Exception) {
                    null
                }
            } else null
        }
        synchronized(lock) {
            val stitcher = stitchers.getOrPut(key) {
                PlaylistStitcher().also { stitcher ->
                    lastPlaylists.remove(key)?.let { (lastText, lastUrl) ->
                        stitcher.update(lastText, lastUrl, SOURCE_PRIMARY, false)
                    }
                }
            }
            val output = if (clean != null) {
                stitcher.update(clean.text, clean.url, clean.source, clean.adsPresent)
            } else {
                // Twitch's stream with the ad segments cut out.
                stitcher.update(text, url, SOURCE_PRIMARY, true)
            }
            val label = clean?.label ?: if (info.playable) "twitch (ads cut out, live after them)" else "nothing ad-free: waiting"
            stats?.let { stats ->
                stats.polls++
                stats.preroll = stats.preroll || preroll
                if (stitcher.appended == 0) stats.waiting++
                val source = clean?.source ?: if (info.playable) SOURCE_PRIMARY else "none"
                stats.sources[source] = (stats.sources[source] ?: 0) + 1
            }
            log("[$key] ads=${info.adSegments} liveTail=${info.liveTail} -> $label, +${stitcher.appended} segment(s)")
            return output
        }
    }

    private fun reportAdBreak(ads: Boolean) {
        val (changed, ended) = synchronized(lock) {
            val changed = inAdBreak != ads
            inAdBreak = ads
            val ended = if (changed && !ads) stats.also { stats = null } else null
            if (changed && ads) stats = BreakStats(now())
            changed to ended
        }
        if (changed) {
            if (!ads) {
                requestedAds.clear()
                retryAt.clear()
                searches.clear()
                // Sessions that had ads in this break aren't kept for the next one.
                sessions.values.removeIf { it.adSince != null }
                ended?.let { stats ->
                    log("ad break over after ${(now() - stats.startedAt) / 1000}s" +
                            (if (stats.preroll) " (pre-roll)" else "") +
                            ": ${stats.polls} refreshes, ${stats.waiting} gave the player nothing new; played from " +
                            stats.sources.entries.joinToString { "${it.key} ×${it.value}" })
                }
            } else {
                log("ad break started")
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
    private fun startSearch(key: String, target: StreamVariant?, preroll: Boolean): Future<Clean?>? {
        return searches.compute(key) { _, running ->
            running?.takeUnless { it.isDone } ?: searchPool.submit(Callable { searchBackups(target, preroll) })
        }
    }

    /**
     * A playable playlist from a backup player type, or null if none was found within the search
     * budget. A search that runs longer keeps going in the background; the next refresh starts a
     * new one, which is quick because the sessions and the working backup are known by then.
     */
    private fun cleanPlaylist(key: String, target: StreamVariant?, preroll: Boolean): Clean? {
        val search = startSearch(key, target, preroll) ?: return null
        return try {
            search.get(config.searchBudgetMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            log("backup search still running after ${config.searchBudgetMs} ms")
            null
        }
    }

    /**
     * Tries the backup that worked last time first, then the others at the same time. Returns an
     * ad-free one with the same quality as soon as it's found; otherwise, once all are done, the
     * best playable one: same quality first, then without ads at all, then the order of the types
     * (a lower quality beats cutting out ads, which leaves the player waiting with nothing to play).
     */
    private fun searchBackups(target: StreamVariant?, preroll: Boolean): Clean? {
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
    private fun tryBackup(entry: Pair<String, String>, target: StreamVariant?): Clean? {
        val id = id(entry)
        val session = sessions[id]?.takeIf { now() - it.createdAt < SESSION_MAX_AGE_MS }
            ?: newSession(entry)
            ?: return null
        val pick = pickVariant(session.variants, target)
        val text = pick?.let { fetchText(it.url) }
        if (pick == null || text == null) {
            sessions.remove(id, session)
            retryAt[id] = now() + FRESH_RETRY_MS
            log("backup $id: playlist failed")
            return null
        }
        val info = analyze(text, config)
        if (info.playable) {
            if (session.adSince != null) {
                log("backup $id: its ad is over after ${(now() - session.adSince!!) / 1000}s")
            }
            session.adSince = null
            return Clean(text, pick.url, id, isSameQuality(pick, target), info.ads, "backup $id ${pick.name.ifEmpty { pick.resolution ?: "" }}".trim())
        }
        val since = session.adSince ?: now().also {
            session.adSince = it
            log("backup $id: has ads, keeping its session")
        }
        if (now() - since >= holdTime(entry.first)) {
            sessions.remove(id, session)
            log("backup $id: ads for ${(now() - since) / 1000}s, getting a new session")
        }
        return null
    }

    private fun newSession(entry: Pair<String, String>): Session? {
        val id = id(entry)
        if (now() < (retryAt[id] ?: 0L)) return null
        val (playerType, platform) = entry
        val variants = loadBackupMasterUrl(platform, playerType)?.let { masterUrl ->
            fetchText(masterUrl)?.let { StreamVariant.parse(it, masterUrl) }
        }?.takeIf { it.isNotEmpty() }
        if (variants == null) {
            retryAt[id] = now() + FRESH_RETRY_MS
            log("backup $id: no access token")
            return null
        }
        log("backup $id: new session")
        return Session(variants, now()).also { sessions[id] = it }
    }

    private fun holdTime(playerType: String): Long {
        return if (playerType in config.wholeBreakTypes) Long.MAX_VALUE else config.sessionHoldMs
    }

    private fun backupTypes(preroll: Boolean): List<Pair<String, String>> {
        return if (preroll) (config.prerollTypes + config.backupTypes).distinct() else config.backupTypes
    }

    /**
     * The stream through the ad break proxy, if one is set and its newest segments are live.
     * Waits at most the search budget; a proxy that fails is asked again after [PROXY_RETRY_MS].
     */
    private fun proxyPlaylist(target: StreamVariant?): Clean? {
        if (now() < proxyRetryAt) return null
        val masterUrl = loadProxyMasterUrl() ?: return null
        val result = try {
            searchPool.submit(Callable {
                val variants = proxyVariants?.takeIf { now() - it.first < SESSION_MAX_AGE_MS / 2 }?.second
                    ?: fetchText(masterUrl)?.let { StreamVariant.parse(it, masterUrl) }?.takeIf { it.isNotEmpty() }?.also { proxyVariants = now() to it }
                    ?: return@Callable null
                val pick = pickVariant(variants, target) ?: return@Callable null
                val text = fetchText(pick.url) ?: return@Callable null
                Triple(pick, text, analyze(text, config))
            }).get(config.searchBudgetMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            null
        }
        if (result == null) {
            proxyVariants = null
            proxyRetryAt = now() + PROXY_RETRY_MS
            log("proxy: no answer, trying again in ${PROXY_RETRY_MS / 1000}s")
            return null
        }
        val (pick, text, info) = result
        if (!info.playable) {
            proxyVariants = null
            log("proxy: has ads too")
            return null
        }
        return Clean(text, pick.url, SOURCE_PROXY, isSameQuality(pick, target), info.ads, "proxy ${pick.name.ifEmpty { pick.resolution ?: "" }}".trim())
    }

    /** Remembers when the broadcast started, from a live playlist's first segment. */
    private fun updateBroadcastStart(text: String) {
        var elapsed: Double? = null
        var firstPdt: Long? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("#EXT-X-TWITCH-ELAPSED-SECS:") -> elapsed = line.substringAfter(':').trim().toDoubleOrNull()
                line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> {
                    firstPdt = PlaylistStitcher.parseDate(line.substringAfter(':'))
                    break
                }
                line.startsWith("#EXTINF:") -> break
            }
        }
        if (elapsed != null && firstPdt != null) {
            broadcastStartMs = firstPdt!! - (elapsed!! * 1000).roundToLong()
        }
    }

    /** Looks up the live archive in the background, once (again after a minute if there was none). */
    private fun warmArchive() {
        if (archive != null || now() < archiveRetryAt || !archiveLoading.compareAndSet(false, true)) return
        searchPool.execute {
            try {
                val masterUrl = loadArchiveMasterUrl()
                val variants = masterUrl?.let { url -> fetchText(url)?.let { StreamVariant.parse(it, url) } }?.takeIf { it.isNotEmpty() }
                if (variants != null) {
                    archive = variants
                    log("archive: found (${variants.joinToString(" ") { it.name.ifEmpty { it.resolution ?: "?" } }})")
                } else {
                    archiveRetryAt = now() + ARCHIVE_RETRY_MS
                    log("archive: none for this broadcast" + if (masterUrl != null) " (playlist failed)" else "")
                }
            } catch (e: Exception) {
                archiveRetryAt = now() + ARCHIVE_RETRY_MS
            } finally {
                archiveLoading.set(false)
            }
        }
    }

    /**
     * The newest segments of the live archive, as a media playlist whose segments carry the times
     * they were live (broadcast start + their offset in the archive), so [PlaylistStitcher] adds
     * only what comes after what was already played. Waits for the archive playlist at most the
     * search budget.
     */
    private fun archivePlaylist(target: StreamVariant?, liveText: String): Clean? {
        val variants = archive ?: return null
        val start = broadcastStartMs ?: return null
        val pick = pickVariant(variants, target) ?: return null
        val text = try {
            searchPool.submit(Callable { fetchText(pick.url) }).get(config.searchBudgetMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            null
        } ?: return null
        val segments = mutableListOf<Triple<String, Double, Double>>()
        var elapsed = 0.0
        var duration: Double? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.isEmpty() -> {}
                line.startsWith("#EXT-X-TWITCH-ELAPSED-SECS:") -> elapsed = line.substringAfter(':').trim().toDoubleOrNull() ?: elapsed
                line.startsWith("#EXTINF:") -> duration = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull()
                !line.startsWith("#") -> {
                    val d = duration ?: continue
                    segments.add(Triple(PlaylistStitcher.resolve(pick.url, line), d, elapsed))
                    elapsed += d
                    duration = null
                }
            }
        }
        if (segments.isEmpty()) return null
        val firstIndex = (segments.size - config.archiveSegments).coerceAtLeast(0)
        val tail = segments.subList(firstIndex, segments.size)
        val out = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
        out.append("#EXT-X-TARGETDURATION:").append(ceil(tail.maxOf { it.second }).toInt()).append('\n')
        out.append("#EXT-X-MEDIA-SEQUENCE:").append(firstIndex).append('\n')
        for ((uri, d, offset) in tail) {
            out.append("#EXT-X-PROGRAM-DATE-TIME:").append(Instant.fromEpochMilliseconds(start + (offset * 1000).roundToLong())).append('\n')
            out.append("#EXTINF:").append(String.format(java.util.Locale.US, "%.3f", d)).append(",live\n")
            out.append(uri).append('\n')
        }
        val archiveEnd = start + (elapsed * 1000).roundToLong()
        val lag = lastLivePdtEnd(liveText)?.let { (it - archiveEnd) / 1000.0 }
        val label = "archive ${pick.name.ifEmpty { pick.resolution ?: "" }}".trim() + (lag?.let { ", ${String.format(java.util.Locale.US, "%.1f", it)}s behind live" } ?: "")
        return Clean(out.toString(), pick.url, SOURCE_ARCHIVE, isSameQuality(pick, target), false, label)
    }

    /** End time of a live playlist's newest listed segment. */
    private fun lastLivePdtEnd(text: String): Long? {
        var pdt: Long? = null
        var end: Long? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> pdt = PlaylistStitcher.parseDate(line.substringAfter(':'))
                line.startsWith("#EXTINF:") -> {
                    val d = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 2.0
                    pdt?.let { end = it + (d * 1000).roundToLong() }
                }
            }
        }
        return end
    }

    private fun isSameQuality(pick: StreamVariant, target: StreamVariant?): Boolean {
        if (target == null) return true
        return (target.name.isNotEmpty() && pick.name == target.name) ||
                (target.resolution != null && pick.resolution == target.resolution)
    }

    private fun now() = clock()

    companion object {
        const val AD_SIGNIFIER = "stitched"
        private const val SOURCE_PRIMARY = "primary"
        private const val SOURCE_ARCHIVE = "archive"
        private const val SOURCE_PROXY = "proxy"

        /** Wait before asking the ad break proxy again after it failed. */
        private const val PROXY_RETRY_MS = 30_000L

        /** Live segments that must end a playlist with ads for it to be played (with the ads cut out). */
        val MIN_LIVE_TAIL = AdFilterConfig.DEFAULT.minLiveTail

        /** A backup session older than this gets a new access token. */
        private const val SESSION_MAX_AGE_MS = 10 * 60 * 1000L

        /** How long a full quality backup session with ads is kept before it gets a new access token. */
        val SESSION_HOLD_MS = AdFilterConfig.DEFAULT.sessionHoldMs

        /** Wait after a failed access token or playlist request before asking again. */
        private const val FRESH_RETRY_MS = 6_000L

        /** An ad this soon after the stream was opened is treated as a pre-roll. */
        private const val COLD_START_MS = 90_000L

        /** Wait before looking for the live archive again when there was none. */
        private const val ARCHIVE_RETRY_MS = 60_000L

        /** One background thread, shared by every stream, for pre-roll ad segment requests. */
        private val adRequester = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TwitchAdFilter").apply { isDaemon = true }
        }

        /** Threads for backup searches, shared by every stream; idle threads stop after a minute. */
        private val searchPool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "TwitchAdFilter-search").apply { isDaemon = true }
        }

        private fun id(entry: Pair<String, String>) = entry.first + "-" + entry.second

        fun isAdTitle(title: String, config: AdFilterConfig = AdFilterConfig.DEFAULT): Boolean {
            return !title.startsWith("live", true) && config.adTitleRegex.containsMatchIn(title)
        }

        fun analyze(text: String, config: AdFilterConfig = AdFilterConfig.DEFAULT): PlaylistInfo {
            val marker = config.adSignifiers.any { text.contains(it) } || AdMarkers.hasAdCue(text)
            var adSegments = 0
            var liveTail = 0
            var title: String? = null
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.startsWith("#EXTINF:")) {
                    title = line.substringAfter(',', "").trim()
                    continue
                }
                if (line.isEmpty() || line.startsWith("#")) continue
                val segmentTitle = title ?: continue
                title = null
                val isAd = (if (marker) segmentTitle != "live" else isAdTitle(segmentTitle, config)) || AdMarkers.isAdUri(line)
                if (isAd) {
                    adSegments++
                    liveTail = 0
                } else {
                    liveTail++
                }
            }
            return PlaylistInfo(marker || adSegments > 0, adSegments, liveTail, config.minLiveTail)
        }

        /**
         * Same name, else same resolution (and frame rate if possible), else the closest resolution;
         * only among variants in the codec being played (the device is decoding it already), or if
         * there are none, in H.264, which every device decodes. So a 1440p HEVC stream falls back to
         * a 1080p H.264 backup rather than a codec the TV may not have, and an H.264 stream never
         * switches to HEVC or AV1 mid-stream.
         */
        fun pickVariant(variants: List<StreamVariant>, target: StreamVariant?): StreamVariant? {
            val video = variants.filter { !it.name.startsWith("audio", true) }.ifEmpty { variants }
            if (target == null) return video.firstOrNull()
            val family = target.codecFamily
            val list = if (family == null) video else {
                video.filter { it.codecFamily == null || it.codecFamily == family }
                    .ifEmpty { video.filter { it.codecFamily == null || it.codecFamily == "avc" } }
                    .ifEmpty { video }
            }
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

    }
}

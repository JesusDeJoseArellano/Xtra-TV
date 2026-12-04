package com.github.andreyasadchy.xtra.player.adblock

import com.github.andreyasadchy.xtra.player.adfilter.PlaylistFilter
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Blocks Twitch's stitched ads by consensus between viewer sessions.
 *
 * Twitch picks ads per viewer session (playback access token), and a session's ad replaces the live
 * video for that session only. So besides the session the player opened, this keeps a few
 * standby sessions of the same stream: by default signed out, with the embed player type and the
 * PlayStation player. Measured live on 4 channels in December 2026, signed-out embed sessions
 * had no ad where the normal and popout sessions had a 30 s pre-roll (popout's ads came at
 * exactly the same moments as the normal player's, so it's only a spare). Their
 * playlists are refreshed with the player's, so they're always warm, and [ConsensusTimeline] builds
 * the player's playlist from whichever session has live video at each moment.
 *
 * No ad segment is ever handed to the player. When every session has an ad at the same moment,
 * the picture waits and continues with the live video after it. If that goes on for a few
 * seconds, more standby sessions with other player types are started.
 *
 * Standby sessions are never replaced just because they have an ad: a new session gets an ad of
 * its own. They're replaced only when they stop working (after a back-off).
 *
 * The classic method's ways out are kept for when every session has an ad at once: spare sessions
 * (by default popout, mobile web and Android autoplay), the ad break proxy if one is set (it comes first, since the user chose it), and
 * then the broadcast's live recording, played behind live until a session is live again (see
 * [ConsensusTimeline]). Spares and the proxy are dropped again a while after the break. During a
 * pre-roll, one ad segment per session and refresh is requested and thrown away, as Twitch's
 * own player would, so Twitch counts the pre-roll as played and ends it sooner.
 *
 * Called from the player's loader threads. Network calls are blocking and run on a shared pool; a
 * playlist refresh waits at most [Settings.fetchBudgetMs] for the standby playlists, and a slower
 * one is used at the next refresh.
 *
 * @param fetchText loads a URL and returns its text, or null on failure
 * @param loadStandbyMasterUrl a new multivariant playlist URL of this stream for a player type and
 * platform (a new session), or null on failure
 * @param onAdBreak called when the player's own session starts (true) or ends (false) an ad break
 * @param loadArchiveMasterUrl the multivariant playlist URL of the broadcast's live recording
 * (its archive video), or null if there is none; null to never use it
 * @param loadProxyMasterUrl the ad break proxy's multivariant playlist URL for this stream, or
 * null if none is set. Only used while every session has an ad, so the proxy doesn't see normal
 * viewing.
 */
class ConsensusAdBlocker(
    private val fetchText: (url: String) -> String?,
    private val loadStandbyMasterUrl: (playerType: String, platform: String) -> String?,
    private val onAdBreak: (Boolean) -> Unit = {},
    private val settings: Settings = Settings(),
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val loadArchiveMasterUrl: (() -> String?)? = null,
    private val loadProxyMasterUrl: (() -> String?)? = null,
) : PlaylistFilter {

    /**
     * @param standbyTypes (player type, platform) of the sessions kept from the start
     * @param spareTypes (player type, platform) of sessions added one at a time while every session has an ad
     * @param fetchBudgetMs how long a refresh waits for the standby playlists
     * @param maxWaitMs how long to wait for a session that's behind before leaving a segment out
     * @param extraSignifiers more text that marks an ad break in a playlist
     */
    data class Settings(
        val standbyTypes: List<Pair<String, String>> = listOf("embed" to "web", "site" to "ps4"),
        val spareTypes: List<Pair<String, String>> = listOf("popout" to "web", "mobile_web" to "web", "autoplay" to "android"),
        val fetchBudgetMs: Long = 1_500L,
        val maxWaitMs: Long = 8_000L,
        val extraSignifiers: List<String> = emptyList(),
    )

    class Variant(
        val name: String,
        val bandwidth: Long,
        val resolution: String?,
        val frameRate: String?,
        val codecs: String?,
        val url: String,
    ) {
        val pixels: Int = resolution?.split('x')?.takeIf { it.size == 2 }?.let { (w, h) -> (w.toIntOrNull() ?: 0) * (h.toIntOrNull() ?: 0) } ?: 0
        val codecFamily: String? = codecFamily(codecs)
        /** Identifies the quality across sessions: name and codec (an H.264 and an HEVC variant can share a name). */
        val key: String get() = name.ifEmpty { resolution ?: url.substringBefore('?') } + "/" + (codecFamily ?: "")
    }

    /** One quality of one session: its numbering, latest playlist and refresh in flight. */
    private class Track {
        val sequencer = LiveSequencer()
        var snapshot: LiveSequencer.Snapshot? = null
        var exact = true
        var inFlight: Future<*>? = null
    }

    private inner class Standby(
        val playerType: String,
        val platform: String,
        /** Added while every session had an ad; dropped again a while after. */
        val temporary: Boolean = false,
        val id: String = "$playerType-$platform",
        val loadMasterUrl: () -> String? = { loadStandbyMasterUrl(playerType, platform) },
    ) {
        @Volatile var variants: List<Variant>? = null
        @Volatile var loading: Future<*>? = null
        var retryAtMs = 0L
        var attempts = 0
        var failures = 0
        val tracks = HashMap<String, Track>()

        fun reset(nowMs: Long, reason: String) {
            variants = null
            tracks.clear()
            failures = 0
            attempts++
            retryAtMs = nowMs + backoff(attempts)
            log("standby $id: $reason, trying again in ${backoff(attempts) / 1000}s")
        }
    }

    private val lock = Any()
    private val timeline = ConsensusTimeline(settings.maxWaitMs, log = log)
    private val archiveEnabled = loadArchiveMasterUrl != null

    @Volatile
    private var primaryVariants: List<Variant> = emptyList()
    private val primaryTracks = HashMap<String, Track>()
    private val standbys = ArrayList<Standby>()
    /** Spares to add, in order, while every session has an ad. */
    private val spares: List<() -> Standby> = buildList {
        loadProxyMasterUrl?.let { load -> add { Standby("proxy", "", temporary = true, id = PROXY, loadMasterUrl = load) } }
        settings.spareTypes.distinct().forEach { (playerType, platform) -> add { Standby(playerType, platform, temporary = true) } }
    }
    private var sparesUsed = 0
    private var allAdsSinceMs: Long? = null
    private var lastAllAdsMs: Long? = null
    /** The broadcast's recording: its variants, and its playlist by quality. */
    @Volatile private var archiveVariants: List<Variant>? = null
    private var archiveLoading: Future<*>? = null
    private var archiveRetryAtMs = 0L
    private val archiveTracks = HashMap<String, Pair<List<ConsensusTimeline.ArchiveSegment>?, Future<*>?>>()
    /** Pre-roll ad segments already requested. */
    private val requestedAds = object : LinkedHashMap<String, Boolean>(64, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 200
    }
    private val createdAtMs = clock()
    /** The last playlist given to the player for each quality, used if building the next one fails. */
    private val lastOutput = HashMap<String, String>()
    /** Whether the player's own session had an ad, by quality, and when that was seen. */
    private val adsByQuality = HashMap<String, Pair<Boolean, Long>>()
    private var inAdBreak = false
    private var breakStartedMs = 0L
    private var breakStats = Triple(0L, 0L, 0L)

    /** Segments no session had (left out), for tests. */
    internal val leftOutForTest: Long get() = synchronized(lock) { timeline.leftOut }

    /** Segments played from the recording, and the numbering check's results, for tests. */
    internal val fromArchiveForTest: Long get() = synchronized(lock) { timeline.fromArchive }
    internal val alignmentForTest: Map<String, Boolean?> get() = synchronized(lock) { timeline.alignmentReport }

    init {
        settings.standbyTypes.distinct().forEach { (playerType, platform) -> standbys.add(Standby(playerType, platform)) }
    }

    override fun onMultivariantPlaylist(text: String, url: String) {
        primaryVariants = parseVariants(text, url)
        synchronized(lock) {
            startStandbys(clock())
        }
    }

    override fun onMediaPlaylist(text: String, url: String): String {
        return try {
            filter(text, url)
        } catch (e: Exception) {
            // Never Twitch's own playlist once the player has had one of ours: its numbering is
            // different, so the player would fail. The previous playlist again makes it wait.
            val previous = synchronized(lock) { lastOutput[keyFor(url)] }
            log("consensus: ${e.javaClass.simpleName} ${e.message?.take(120) ?: ""}; " + if (previous != null) "previous playlist given again" else "playlist passed through")
            previous ?: text
        }
    }

    private fun keyFor(url: String): String = primaryVariants.find { it.url == url }?.key ?: url.substringBefore('?')

    private fun filter(text: String, url: String): String {
        val now = clock()
        val target = primaryVariants.find { it.url == url }
        val key = keyFor(url)
        val playlist = TwitchPlaylist.parse(text, url, settings.extraSignifiers)
        // Refresh every standby's playlist for this quality, then wait for them (within the budget).
        // If the player's own session has an ad (a pre-roll when the stream opens), standbys still
        // starting are waited for too, then refreshed.
        val (pending, starting) = synchronized(lock) {
            startStandbys(now)
            val pending = standbys.mapNotNull { standby -> refresh(standby, key, target) }.toMutableList()
            if (archiveEnabled && timeline.wantsArchive) {
                startArchive(now)
                refreshArchive(key, target)?.let { pending.add(it) }
            }
            val starting = if (playlist.hasAds) standbys.mapNotNull { standby -> standby.loading?.takeIf { standby.variants == null && !it.isDone } } else emptyList()
            pending to starting
        }
        val deadline = clock() + settings.fetchBudgetMs
        awaitAll(pending + starting, deadline)
        if (starting.isNotEmpty()) {
            val more = synchronized(lock) {
                standbys.filter { it.variants != null && it.tracks[key]?.snapshot == null }.mapNotNull { standby -> refresh(standby, key, target) }
            }
            awaitAll(more, deadline)
        }
        synchronized(lock) {
            val track = primaryTracks.getOrPut(key) { Track() }
            val primary = track.sequencer.number(playlist, now)
            track.snapshot = primary
            requestPrerollAd(primary, now)
            for (standby in standbys) standby.tracks[key]?.snapshot?.let { requestPrerollAd(it, now) }
            reportAdBreak(key, primary.hasAds, now)
            val sources = ArrayList<ConsensusTimeline.Source>()
            sources.add(ConsensusTimeline.Source(PRIMARY, primary, true))
            for (standby in standbys) {
                val t = standby.tracks[key] ?: continue
                sources.add(ConsensusTimeline.Source(standby.id, t.snapshot, t.exact))
            }
            checkSpares(sources, now)
            val archive = if (archiveEnabled) archiveTracks[key]?.first else null
            return timeline.build(key, sources, now, playlist.endList, archive).also { lastOutput[key] = it }
        }
    }

    private fun awaitAll(futures: List<Future<*>>, deadline: Long) {
        for (future in futures) {
            val left = deadline - clock()
            if (left <= 0) break
            try {
                future.get(left, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
            }
        }
    }

    /** Starts (or restarts, after its back-off) the standby sessions that aren't running. */
    private fun startStandbys(nowMs: Long) {
        for (standby in standbys) {
            if (standby.variants != null || standby.loading?.isDone == false || nowMs < standby.retryAtMs) continue
            standby.loading = pool.submit {
                val masterUrl = try {
                    standby.loadMasterUrl()
                } catch (e: Exception) {
                    null
                }
                val variants = masterUrl?.let { fetchText(it) }?.let { parseVariants(it, masterUrl) }?.takeIf { it.isNotEmpty() }
                synchronized(lock) {
                    if (variants == null) {
                        standby.reset(clock(), if (masterUrl == null) "no access token" else "playlist failed")
                    } else {
                        standby.variants = variants
                        standby.attempts = 0
                        log("standby ${standby.id}: ready (${variants.joinToString(" ") { it.key }})")
                    }
                }
            }
        }
    }

    /** Starts loading a standby's playlist for this quality; the future to wait for, if one was started or is running. */
    private fun refresh(standby: Standby, key: String, target: Variant?): Future<*>? {
        val variants = standby.variants ?: return null
        val track = standby.tracks.getOrPut(key) { Track() }
        track.inFlight?.takeIf { !it.isDone }?.let { return it }
        val pick = pickVariant(variants, target) ?: return null
        track.exact = isSameQuality(pick, target)
        val future = pool.submit {
            val body = fetchText(pick.url)
            synchronized(lock) {
                if (standby.tracks[key] !== track) return@synchronized
                if (body == null) {
                    standby.failures++
                    if (standby.failures >= MAX_FAILURES) standby.reset(clock(), "$MAX_FAILURES playlist refreshes failed")
                } else {
                    standby.failures = 0
                    track.snapshot = track.sequencer.number(TwitchPlaylist.parse(body, pick.url, settings.extraSignifiers), clock())
                }
            }
        }
        track.inFlight = future
        return future
    }

    /**
     * While every session has an ad for a few seconds, adds one more session (the proxy first if
     * one is set, then the spare types). Two minutes after the last moment every session had an
     * ad, the added sessions are dropped, so the next break can add them again.
     */
    private fun checkSpares(sources: List<ConsensusTimeline.Source>, nowMs: Long) {
        val allAds = sources.all { it.snapshot == null || it.snapshot.tailIsAd }
        if (!allAds) {
            allAdsSinceMs = null
            val last = lastAllAdsMs
            if (last != null && nowMs - last >= SPARES_KEPT_MS && standbys.any { it.temporary }) {
                standbys.removeAll { it.temporary }
                sparesUsed = 0
                lastAllAdsMs = null
                log("ad break over: dropped the extra sessions")
            }
            return
        }
        lastAllAdsMs = nowMs
        val since = allAdsSinceMs ?: nowMs.also { allAdsSinceMs = it }
        if (nowMs - since >= SPARE_AFTER_MS && sparesUsed < spares.size) {
            val spare = spares[sparesUsed++]()
            if (standbys.none { it.id == spare.id }) {
                log("every session has an ad: adding ${if (spare.id == PROXY) "the ad break proxy" else "standby ${spare.id}"}")
                standbys.add(spare)
                startStandbys(nowMs)
            }
            allAdsSinceMs = nowMs
        }
    }

    /** Loads the recording's variants (again a minute after failing). */
    private fun startArchive(nowMs: Long) {
        val load = loadArchiveMasterUrl ?: return
        if (archiveVariants != null || archiveLoading?.isDone == false || nowMs < archiveRetryAtMs) return
        archiveLoading = pool.submit {
            val masterUrl = try {
                load()
            } catch (e: Exception) {
                null
            }
            val variants = masterUrl?.let { fetchText(it) }?.let { parseVariants(it, masterUrl) }?.takeIf { it.isNotEmpty() }
            synchronized(lock) {
                if (variants == null) {
                    archiveRetryAtMs = clock() + ARCHIVE_RETRY_MS
                    log("recording: none for this broadcast" + if (masterUrl != null) " (playlist failed)" else "")
                } else {
                    archiveVariants = variants
                    log("recording: found (${variants.joinToString(" ") { it.key }})")
                }
            }
        }
    }

    /** Starts loading the recording's playlist for this quality; the future to wait for. */
    private fun refreshArchive(key: String, target: Variant?): Future<*>? {
        val variants = archiveVariants ?: return archiveLoading?.takeIf { !it.isDone }
        val (segments, inFlight) = archiveTracks[key] ?: (null to null)
        inFlight?.takeIf { !it.isDone }?.let { return it }
        val pick = pickVariant(variants, target) ?: return null
        val future = pool.submit {
            val body = fetchText(pick.url)
            val parsed = body?.let { parseArchive(it, pick.url) }
            synchronized(lock) {
                archiveTracks[key] = (parsed ?: archiveTracks[key]?.first) to null
            }
        }
        archiveTracks[key] = segments to future
        return future
    }

    /** During a pre-roll, requests one of a session's ad segments (and throws it away) per refresh. */
    private fun requestPrerollAd(snapshot: LiveSequencer.Snapshot, nowMs: Long) {
        if (snapshot.adUris.isEmpty() || !(snapshot.preroll || nowMs - createdAtMs < COLD_START_MS)) return
        val uri = snapshot.adUris.firstOrNull { !requestedAds.containsKey(it) } ?: return
        requestedAds[uri] = true
        pool.execute {
            try {
                fetchText(uri)
            } catch (e: Exception) {
            }
        }
    }

    /** An ad break is on while any quality the player loaded lately has an ad in its own session. */
    private fun reportAdBreak(key: String, hasAds: Boolean, nowMs: Long) {
        adsByQuality[key] = hasAds to nowMs
        val ads = adsByQuality.values.any { (a, at) -> a && nowMs - at <= QUALITY_RECENT_MS }
        if (ads == inAdBreak) return
        inAdBreak = ads
        if (ads) {
            breakStartedMs = nowMs
            breakStats = Triple(timeline.played, timeline.leftOut, timeline.switches)
            log("ad break started in the player's own session")
        } else {
            val (played, leftOut, switches) = breakStats
            log("ad break over after ${(nowMs - breakStartedMs) / 1000}s: ${timeline.played - played} segment(s) played, " +
                    "${timeline.leftOut - leftOut} left out (no session had them), ${timeline.switches - switches} session switch(es)")
        }
        onAdBreak(ads)
    }

    companion object {
        const val PRIMARY = "twitch"
        const val PROXY = "proxy"
        private const val MAX_FAILURES = 3
        private const val SPARE_AFTER_MS = 4_000L
        private const val SPARES_KEPT_MS = 120_000L
        private const val ARCHIVE_RETRY_MS = 60_000L
        /** An ad this soon after the stream was opened is treated as a pre-roll. */
        private const val COLD_START_MS = 90_000L
        private const val QUALITY_RECENT_MS = 20_000L

        private fun backoff(attempts: Int): Long = (15_000L shl (attempts - 1).coerceIn(0, 5)).coerceAtMost(300_000L)

        /** Threads for the standby sessions, shared by every stream; idle threads stop after a minute. */
        private val pool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "ConsensusAdBlocker").apply { isDaemon = true }
        }

        fun codecFamily(codecs: String?): String? {
            codecs ?: return null
            for (codec in codecs.split(',')) {
                val c = codec.trim().lowercase()
                when {
                    c.startsWith("avc1") || c.startsWith("avc3") -> return "avc"
                    c.startsWith("hvc1") || c.startsWith("hev1") -> return "hevc"
                    c.startsWith("av01") -> return "av1"
                }
            }
            return null
        }

        /**
         * A recording's media playlist: each segment with its start in seconds since the broadcast
         * started (Twitch's `ELAPSED-SECS` for the first, if given, then the durations).
         */
        fun parseArchive(text: String, baseUrl: String): List<ConsensusTimeline.ArchiveSegment> {
            val playlist = TwitchPlaylist.parse(text, baseUrl)
            var offset = playlist.elapsedSecs ?: 0.0
            return playlist.segments.map { segment ->
                ConsensusTimeline.ArchiveSegment(offset, segment.durationSec, segment.uri, segment.mapTag).also { offset += segment.durationSec }
            }
        }

        fun parseVariants(text: String, baseUrl: String): List<Variant> {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val result = ArrayList<Variant>()
            lines.forEachIndexed { index, line ->
                if (!line.startsWith("#EXT-X-STREAM-INF:")) return@forEachIndexed
                val uri = lines.getOrNull(index + 1)?.takeUnless { it.startsWith("#") } ?: return@forEachIndexed
                result.add(
                    Variant(
                        name = TwitchPlaylist.attribute(line, "VIDEO").orEmpty(),
                        bandwidth = TwitchPlaylist.attribute(line, "BANDWIDTH")?.toLongOrNull() ?: 0L,
                        resolution = TwitchPlaylist.attribute(line, "RESOLUTION"),
                        frameRate = TwitchPlaylist.attribute(line, "FRAME-RATE"),
                        codecs = TwitchPlaylist.attribute(line, "CODECS"),
                        url = TwitchPlaylist.resolve(baseUrl, uri),
                    )
                )
            }
            return result
        }

        /** Same quality: same name, or same resolution and frame rate. */
        fun isSameQuality(pick: Variant, target: Variant?): Boolean {
            if (target == null) return true
            return (target.name.isNotEmpty() && pick.name == target.name) ||
                    (target.resolution != null && pick.resolution == target.resolution && pick.frameRate == target.frameRate)
        }

        /**
         * The standby's quality for the one the player plays: same name, else same resolution (and
         * frame rate), else the closest resolution, only among variants in the codec being played
         * (or H.264, which every device decodes), so the TV is never switched to a codec it may not
         * have. Audio only is matched only with audio only.
         */
        fun pickVariant(variants: List<Variant>, target: Variant?): Variant? {
            if (variants.isEmpty()) return null
            if (target == null) return variants.firstOrNull { !it.name.startsWith("audio", true) } ?: variants.first()
            if (target.name.startsWith("audio", true)) return variants.find { it.name == target.name }
            val video = variants.filter { !it.name.startsWith("audio", true) }.ifEmpty { return null }
            video.find { target.name.isNotEmpty() && it.name == target.name }?.let { return it }
            val family = target.codecFamily
            val list = if (family == null) video else {
                video.filter { it.codecFamily == null || it.codecFamily == family }
                    .ifEmpty { video.filter { it.codecFamily == null || it.codecFamily == "avc" } }
                    .ifEmpty { video }
            }
            if (target.resolution != null) {
                val same = list.filter { it.resolution == target.resolution }
                (same.find { it.frameRate == target.frameRate } ?: same.firstOrNull())?.let { return it }
            }
            return if (target.pixels > 0) {
                list.filter { it.pixels > 0 }.minByOrNull { abs(it.pixels - target.pixels) } ?: list.first()
            } else {
                list.minByOrNull { abs(it.bandwidth - target.bandwidth) }
            }
        }
    }
}

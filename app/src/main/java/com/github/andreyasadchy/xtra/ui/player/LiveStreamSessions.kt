package com.github.andreyasadchy.xtra.ui.player

import com.github.andreyasadchy.xtra.player.adblock.StreamVariant
import android.content.Context
import androidx.core.net.toUri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.github.andreyasadchy.xtra.XtraModule
import com.github.andreyasadchy.xtra.graphql.type.BroadcastType
import com.github.andreyasadchy.xtra.graphql.type.VideoSort
import com.github.andreyasadchy.xtra.player.adblock.AdBlockMethod
import com.github.andreyasadchy.xtra.player.adblock.AdBlockerHost
import com.github.andreyasadchy.xtra.player.adblock.AdBlockerOptions
import com.github.andreyasadchy.xtra.player.adblock.AdBlockers
import com.github.andreyasadchy.xtra.player.adblock.ConsensusAdBlocker
import com.github.andreyasadchy.xtra.player.adblock.ReplayPlaylists
import com.github.andreyasadchy.xtra.player.adblock.TwitchPlaylist
import com.github.andreyasadchy.xtra.player.adfilter.AdFilterConfigStore
import com.github.andreyasadchy.xtra.player.adfilter.AdFilterLog
import com.github.andreyasadchy.xtra.player.adfilter.PlaylistFilter
import com.github.andreyasadchy.xtra.player.adfilter.PlaylistStitcher
import com.github.andreyasadchy.xtra.player.adfilter.ReplayDataSource
import com.github.andreyasadchy.xtra.player.adfilter.TwitchAdFilter
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.prefs
import com.github.andreyasadchy.xtra.util.tokenPrefs
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request

/**
 * Xtra TV's handling of live stream sessions, kept out of [ExoPlayerService] so that file stays
 * close to upstream Xtra:
 * - opening a stream with a player type that has no ads right now ([getAdFreeStreamPlaylistUrl])
 * - the extra sessions the ad blockers use ([createAdFilter])
 * - "Smoother ad breaks" ([smootherBreaksCushionMs])
 * - access tokens fetched ahead for Channel up / down ([prefetchStream])
 *
 * @param loadDefaultPlaylistUrl the stream's playlist URL with the app's own token settings (the player's usual request)
 */
class LiveStreamSessions(
    private val context: Context,
    private val xtraModule: XtraModule,
    private val scope: CoroutineScope,
    private val loadDefaultPlaylistUrl: suspend (channelLogin: String) -> String?,
) {

    /** Preview images of the live recordings looked up so far, by video ID: they're in the recording's folder. */
    private val archivePreviews = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The app's HTTP client, but never loading a live recording with ads in its video (see [ReplayPlaylists]). */
    private val playlistClient by lazy {
        val client = xtraModule.okHttpClient.value
        client.newBuilder().addInterceptor(ReplayPlaylists.ArchiveInterceptor(client) { archivePreviews[it] }).build()
    }

    /**
     * [upstream], but playing a replay's plain recording when Twitch put ads into its video (see
     * [ReplayPlaylists]). Just [upstream] when ad blocking is off.
     *
     * @param previewUrl the replay's preview image, if known; looked up otherwise
     */
    @OptIn(UnstableApi::class)
    fun replayDataSource(videoId: String, previewUrl: () -> String?, videoType: () -> String?, upstream: DataSource.Factory): DataSource.Factory {
        if (!isAdFilterEnabled()) return upstream
        return ReplayDataSource.Factory(upstream) { master ->
            var preview = previewUrl()
            var type = videoType()
            if (preview.isNullOrBlank()) {
                val video = runBlocking {
                    withTimeoutOrNull(REPLAY_LOOKUP_TIMEOUT_MS) {
                        xtraModule.graphQLRepository.loadQueryVideo(
                            context.prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                            TwitchApiHelper.getGQLHeaders(context),
                            videoId,
                        ).data?.video
                    }
                }
                preview = video?.animatedPreviewURL?.toString()
                type = video?.broadcastType?.toString() ?: type
            }
            ReplayPlaylists.withoutAds(master, preview, type, ReplayPlaylists.checker(xtraModule.okHttpClient.value))
                .also { if (it == null) AdFilterLog.log("replay with ads in the video: no plain recording found, ads may play") }
        }
    }

    /**
     * How much further behind live to play with "Smoother ad breaks" on. With the combined method
     * and the live archive on, it's how far Twitch's recording of the broadcast runs behind live
     * (measured now, plus 2 s), so the recording is ready when an ad starts and the break is filled
     * without waiting. At least the settings file's cushion, at most [MAX_CUSHION_MS].
     */
    suspend fun smootherBreaksCushionMs(channelLogin: String, adFilter: PlaylistFilter, masterUrl: String): Long {
        val minimum = AdFilterConfigStore.current.cushionMs
        if (adFilter !is ConsensusAdBlocker || !context.prefs().getBoolean(C.PLAYER_AD_FILTER_ARCHIVE, true)) return minimum
        val delay = measureRecordingDelayMs(channelLogin, masterUrl)
        val cushion = delay?.let { (it + 2_000L).coerceIn(minimum, MAX_CUSHION_MS) } ?: minimum
        AdFilterLog.log(if (delay != null) "recording runs ${delay / 1000}s behind live: playing ${cushion / 1000}s further behind live" else "recording delay unknown (no recording?): playing ${cushion / 1000}s further behind live")
        return cushion
    }

    /** How far the broadcast's recording (archive video) runs behind the live stream, or null if unknown. */
    private suspend fun measureRecordingDelayMs(channelLogin: String, masterUrl: String): Long? = withContext(Dispatchers.IO) {
        val client = playlistClient.newBuilder().callTimeout(2, TimeUnit.SECONDS).build()
        fun fetch(url: String): String? = try {
            client.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body.string() else null }
        } catch (e: Exception) {
            null
        }
        withTimeoutOrNull(6_000L) {
            val liveVariant = fetch(masterUrl)?.let { StreamVariant.parse(it, masterUrl) }
                ?.firstOrNull { !it.name.startsWith("audio", true) } ?: return@withTimeoutOrNull null
            val live = fetch(liveVariant.url)?.let { TwitchPlaylist.parse(it, liveVariant.url) } ?: return@withTimeoutOrNull null
            val liveEnd = (live.elapsedSecs ?: return@withTimeoutOrNull null) + live.segments.sumOf { it.durationSec }
            val archiveUrl = loadArchiveMasterUrl(channelLogin) ?: return@withTimeoutOrNull null
            val archiveVariant = fetch(archiveUrl)?.let { StreamVariant.parse(it, archiveUrl) }
                ?.firstOrNull { !it.name.startsWith("audio", true) } ?: return@withTimeoutOrNull null
            val recorded = fetch(archiveVariant.url)?.let { ConsensusAdBlocker.parseArchive(it, archiveVariant.url) }?.lastOrNull()
                ?: return@withTimeoutOrNull null
            (((liveEnd - (recorded.offsetSec + recorded.durationSec)) * 1000).toLong()).coerceAtLeast(0L)
        }
    }

    /** Blocks Twitch ads (see [createAdFilter]). */
    fun isAdFilterEnabled(): Boolean {
        return context.prefs().getBoolean(C.PLAYER_AD_FILTER, true)
    }

    /**
     * Points the ad filter's log at `Android/data/<app>/files/adfilter-log.txt` and, in the
     * background, updates its settings from the config URL (at most every 6 hours).
     */
    fun prepareAdFilter() {
        if (AdFilterLog.file == null) {
            AdFilterLog.file = File(context.getExternalFilesDir(null) ?: context.filesDir, "adfilter-log.txt")
        }
        val url = context.prefs().getString(C.PLAYER_AD_FILTER_CONFIG_URL, AdFilterConfigStore.DEFAULT_URL)
        val cacheFile = File(context.filesDir, "adfilter-config.json")
        val client = xtraModule.okHttpClient.value.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
        scope.launch(Dispatchers.IO) {
            AdFilterConfigStore.refresh(url, cacheFile, { configUrl ->
                client.newCall(Request.Builder().url(configUrl).build()).execute().use { response ->
                    if (response.isSuccessful) response.body.string() else null
                }
            })
        }
    }

    /**
     * The multivariant playlist URL of the live archive (VOD) of the broadcast now live on this
     * channel, or null if there is none: the channel's newest archive video, if it started with
     * the stream. The access token comes from Twitch like for any video, so archives the user
     * can't watch (subscriber-only) aren't used.
     */
    private suspend fun loadArchiveMasterUrl(channelLogin: String): String? {
        return try {
            val networkLibrary = context.prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
            val headers = TwitchApiHelper.getGQLHeaders(context, context.prefs().getBoolean(C.TOKEN_INCLUDE_TOKEN_VIDEO, true))
            val stream = xtraModule.graphQLRepository.loadQueryUsersStream(networkLibrary, headers, logins = listOf(channelLogin))
                .data?.users?.firstOrNull()?.stream
            val streamStart = stream?.createdAt?.toString()?.let { PlaylistStitcher.parseDate(it) } ?: return null
            val video = xtraModule.graphQLRepository.loadQueryUserVideos(networkLibrary, headers, null, channelLogin, VideoSort.TIME, listOf(BroadcastType.ARCHIVE), 1, null)
                .data?.user?.videos?.edges?.firstOrNull()?.node ?: return null
            val videoStart = video.createdAt?.toString()?.let { PlaylistStitcher.parseDate(it) } ?: return null
            if (kotlin.math.abs(videoStart - streamStart) > 10 * 60 * 1000L) return null
            video.id?.let { id -> video.animatedPreviewURL?.toString()?.let { archivePreviews[id] = it } }
            xtraModule.playerRepository.loadVideoPlaylistUrl(
                networkLibrary = networkLibrary,
                gqlHeaders = headers,
                videoId = video.id,
                supportedCodecs = context.prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                enableIntegrity = false,
            ).first
        } catch (e: Exception) {
            null
        }
    }

    /** The ad blocker for a live stream, with the method chosen in the settings; [onAdBreak] is called when a break starts (true) or ends (false). */
    fun createAdFilter(channelLogin: String, onAdBreak: (Boolean) -> Unit): PlaylistFilter {
        return AdBlockers.create(
            channelLogin = channelLogin,
            options = AdBlockerOptions(
                method = AdBlockMethod.fromPref(context.prefs().getString(C.PLAYER_AD_FILTER_METHOD, null)),
                archiveFill = context.prefs().getBoolean(C.PLAYER_AD_FILTER_ARCHIVE, true),
                proxyTemplate = context.prefs().getString(C.PLAYER_AD_FILTER_PROXY, null),
            ),
            config = AdFilterConfigStore.current,
            host = AdBlockerHost(
                httpClient = playlistClient,
                loadSignedOutMasterUrl = { playerType, platform ->
                    runBlocking { loadSignedOutStreamPlaylistUrl(channelLogin, platform, playerType) }
                },
                loadMasterUrl = { playerType, platform ->
                    runBlocking { loadStreamPlaylistUrlFor(channelLogin, platform, playerType) }
                },
                loadArchiveMasterUrl = { runBlocking { loadArchiveMasterUrl(channelLogin) } },
                onAdBreak = onAdBreak,
                log = AdFilterLog::log,
            ),
        )
    }

    /**
     * The stream's playlist URL for a player type, from an access token requested signed out (only
     * the web client ID): Twitch gave signed-out popout sessions far fewer ads than signed-in ones
     * when measured (December 2026). Null on failure, e.g. for subscriber-only streams.
     */
    private suspend fun loadSignedOutStreamPlaylistUrl(channelLogin: String, platform: String, playerType: String): String? {
        val headers = mapOf(C.HEADER_CLIENT_ID to (context.prefs().getString(C.GQL_CLIENT_ID_WEB, null)?.takeIf { it.isNotBlank() } ?: WEB_CLIENT_ID))
        return loadStreamPlaylistUrlWith(headers, channelLogin, platform, playerType)
    }

    /**
     * The stream's playlist URL for another platform and player type, or null on failure.
     * Like vaft, the access token is requested the way Twitch's website does: with the web
     * client ID (and the web login, if there is one) and a new random device ID. If that fails,
     * the app's own GQL headers are used.
     */
    private suspend fun loadStreamPlaylistUrlFor(channelLogin: String, platform: String, playerType: String): String? {
        val includeToken = context.prefs().getBoolean(C.TOKEN_INCLUDE_TOKEN_STREAM, true)
        val webHeaders = buildMap {
            put(C.HEADER_CLIENT_ID, context.prefs().getString(C.GQL_CLIENT_ID_WEB, null)?.takeIf { it.isNotBlank() } ?: WEB_CLIENT_ID)
            if (includeToken) {
                context.tokenPrefs().getString(C.GQL_TOKEN_WEB, null)?.takeIf { it.isNotBlank() }?.let {
                    put(C.HEADER_TOKEN, TwitchApiHelper.addTokenPrefixGQL(it))
                }
            }
        }
        return loadStreamPlaylistUrlWith(webHeaders, channelLogin, platform, playerType)
            ?: loadStreamPlaylistUrlWith(TwitchApiHelper.getGQLHeaders(context, includeToken), channelLogin, platform, playerType)
    }

    private suspend fun loadStreamPlaylistUrlWith(gqlHeaders: Map<String, String>, channelLogin: String, platform: String, playerType: String): String? {
        return try {
            xtraModule.playerRepository.loadStreamPlaylistUrl(
                networkLibrary = context.prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                gqlHeaders = gqlHeaders,
                channelLogin = channelLogin,
                platform = platform,
                playerType = playerType,
                supportedCodecs = context.prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                enableIntegrity = false
            ).takeIf { it.toUri().getQueryParameter("token") != null } // no token: the request failed
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Starts the stream with a player type that has no ads right now (which skips most
     * pre-roll ads). Like vaft, "popout" is used instead of the default "site" player type,
     * since it gets fewer ads; also the PlayStation player, the configured one and embed (the
     * list can be changed by the ad filter's config file). All are tried at the same time and the
     * first one found without ads is used, so opening a channel takes about as long as one try
     * instead of up to all of them in a row. If every one has ads, the first one in that order
     * whose playlist loaded is used (ads are then filtered while playing); see [fallbackStartUrl].
     */
    suspend fun getAdFreeStreamPlaylistUrl(channelLogin: String): String? = withContext(Dispatchers.IO) {
        val client = xtraModule.okHttpClient.value.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
        fun fetch(url: String): String? {
            return try {
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (response.isSuccessful) response.body.string() else null
                }
            } catch (e: Exception) {
                null
            }
        }
        val attempts = startAttempts()
        val prefetchedUrls = takePrefetched(channelLogin)
        // Written by the attempts' threads, read here: atomic arrays so every write is seen
        val working = java.util.concurrent.atomic.AtomicReferenceArray<String?>(attempts.size)
        val loaded = java.util.concurrent.atomic.AtomicIntegerArray(attempts.size)
        val done = Channel<Pair<Int, Boolean>>(attempts.size)
        // Not children of this call: once one is found, the others finish (or time out) in the background.
        attempts.forEachIndexed { index, attempt ->
            scope.launch(Dispatchers.IO) {
                var adFree = false
                try {
                    val url = prefetchedUrls?.get(attempt) ?: startUrl(channelLogin, attempt)
                    if (url != null) {
                        working.set(index, url)
                        val media = fetch(url)?.let { master -> StreamVariant.parse(master, url).firstOrNull()?.url }?.let { fetch(it) }
                        if (media != null) loaded.set(index, 1)
                        adFree = media != null && !TwitchAdFilter.analyze(media, AdFilterConfigStore.current).ads
                    }
                } catch (e: Exception) {
                } finally {
                    done.trySend(index to adFree)
                }
            }
        }
        val adFree = withTimeoutOrNull(START_SEARCH_TIMEOUT_MS) {
            repeat(attempts.size) {
                val (index, clean) = done.receive()
                if (clean) {
                    return@withTimeoutOrNull working.get(index)
                }
            }
            null
        }
        adFree ?: fallbackStartUrl(List(attempts.size) { working.get(it) }, List(attempts.size) { loaded.get(it) == 1 })
    }

    /** The configured player type (platform, player type), from the token settings. */
    fun configuredStartType(): Pair<String, String> {
        return (context.prefs().getString(C.TOKEN_PLATFORM, "web")?.takeIf { it.isNotBlank() } ?: "web") to
                (context.prefs().getString(C.TOKEN_PLAYER_TYPE, "site")?.takeIf { it.isNotBlank() } ?: "site")
    }

    /**
     * Player types (platform, player type) tried when a stream starts: by default popout, then
     * Twitch's PlayStation player (measured without pre-rolls at full quality on 41 of 41 channels,
     * 2026-11-26, when every web player type got one), the configured one, then embed.
     */
    private fun startAttempts(): List<Pair<String, String>> {
        val configured = configuredStartType()
        val startTypes = AdFilterConfigStore.current.startTypes
        return if (configured == ("web" to "site")) {
            startTypes.take(2) + configured + startTypes.drop(2)
        } else {
            listOf(configured) + startTypes
        }.distinct()
    }

    private suspend fun startUrl(channelLogin: String, attempt: Pair<String, String>): String? {
        return if (attempt == configuredStartType()) {
            loadDefaultPlaylistUrl(channelLogin)
        } else {
            loadStreamPlaylistUrlFor(channelLogin, attempt.first, attempt.second)
        }
    }

    /**
     * Gets a channel's stream access tokens (playlist URLs) ahead of time, for Channel up / down:
     * the next/previous followed channel then starts without waiting for them. Only tokens: no
     * playlist is loaded, so the channel doesn't count you as watching it.
     */
    fun prefetchStream(channelLogin: String) {
        val login = channelLogin.lowercase()
        if (prefetched[login]?.let { android.os.SystemClock.elapsedRealtime() - it.first < PREFETCH_MAX_AGE_MS / 2 } == true) return
        scope.launch(Dispatchers.IO) {
            val attempts = if (isAdFilterEnabled()) startAttempts() else listOf(configuredStartType())
            // Never through getStreamPlaylistUrl: its integrity check failing would restart the stream being watched
            val urls = attempts.map { attempt -> async { loadStreamPlaylistUrlFor(login, attempt.first, attempt.second)?.let { attempt to it } } }.awaitAll().filterNotNull().toMap()
            if (urls.isNotEmpty()) {
                prefetched[login] = android.os.SystemClock.elapsedRealtime() to urls
            }
        }
    }

    fun takePrefetched(channelLogin: String): Map<Pair<String, String>, String>? {
        return prefetched.remove(channelLogin.lowercase())?.takeIf { android.os.SystemClock.elapsedRealtime() - it.first < PREFETCH_MAX_AGE_MS }?.second
    }

    companion object {
        /**
         * When no attempt was ad-free: the first (in the order tried) whose playlist loaded, so a
         * player type Twitch gave a token for but no stream (blocked in some regions, sub-only)
         * isn't picked over one that works; else the first with a token at all (still loading).
         * Null if none got a token; the player then asks for the stream the usual way.
         */
        internal fun fallbackStartUrl(urls: List<String?>, loaded: List<Boolean>): String? {
            return urls.indices.firstOrNull { urls[it] != null && loaded[it] }?.let { urls[it] }
                ?: urls.firstOrNull { it != null }
        }

        private const val WEB_CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
        /** "Smoother ad breaks" plays at most this much further behind live. */
        private const val MAX_CUSHION_MS = 30_000L

        /** How long starting a replay waits for its preview image's address. */
        private const val REPLAY_LOOKUP_TIMEOUT_MS = 4_000L

        /** Tokens fetched ahead for Channel up / down are used for this long. */
        private const val PREFETCH_MAX_AGE_MS = 5 * 60 * 1000L

        /** Followed channels' stream access tokens fetched ahead (login to time and URLs by player type). */
        private val prefetched = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Map<Pair<String, String>, String>>>()

        /** How long opening a channel waits for an ad-free stream before taking one with ads. */
        private const val START_SEARCH_TIMEOUT_MS = 8_000L
    }
}

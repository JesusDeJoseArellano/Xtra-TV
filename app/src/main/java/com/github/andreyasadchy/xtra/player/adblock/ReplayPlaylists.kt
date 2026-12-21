package com.github.andreyasadchy.xtra.player.adblock

import com.github.andreyasadchy.xtra.player.adfilter.AdFilterLog
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps ads that are part of the video out of replays (VODs). Since December 2026 Twitch gives some
 * viewers replays from a playlist server that stitches ads into the video (`…/v1/vod/…`), while
 * others get the plain recording files (`…/<quality>/index-dvr.m3u8`), which have no ads. When a
 * replay's multivariant playlist lists the stitched ones, they're replaced with the plain files of
 * the same replay; any other playlist is left alone. Found by and adapted from Helli24's
 * TwitchAdSolutions 68.23.0 and 68.23.1 (https://github.com/Helli24/TwitchAdSolutions).
 */
object ReplayPlaylists {
    private const val STITCHED_PATH = "/v1/vod/"
    private const val STORYBOARDS = "/storyboards/"
    private const val CHECK_TIMEOUT_SECONDS = 3L
    /** How much of a recording's playlist is read to see that it has segments. */
    private const val CHECK_BYTES = 64L * 1024

    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "ReplayPlaylists").apply { isDaemon = true }
    }

    /** This multivariant playlist lists qualities with ads stitched into the video. */
    fun hasStitchedAds(master: String): Boolean {
        return master.lineSequence().any { !it.startsWith("#") && it.contains(STITCHED_PATH) }
    }

    /** The URL is a replay's multivariant playlist. */
    fun isReplayMaster(host: String?, path: String?): Boolean {
        return host == "usher.ttvnw.net" && path?.startsWith("/vod/") == true
    }

    /**
     * [master] with the plain recording files instead of the stitched playlists, or null if none of
     * them was found. A quality without a plain file is left out, so the player can't switch to one
     * with ads.
     *
     * @param previewUrl the replay's preview (storyboard) image, which is in the recording's folder
     * @param videoType Twitch's type of the video; highlights have another file name
     * @param exists whether a plain file is there and has segments
     */
    fun withoutAds(master: String, previewUrl: String?, videoType: String?, exists: (url: String) -> Boolean): String? {
        if (previewUrl == null || !previewUrl.startsWith("https://") || !previewUrl.contains(STORYBOARDS)) return null
        val folder = previewUrl.substringBefore(STORYBOARDS)
        val file = if (videoType.equals("highlight", true)) {
            "highlight-${previewUrl.substringAfterLast('/').substringBefore('-')}.m3u8"
        } else {
            "index-dvr.m3u8"
        }
        val lines = master.lines().map { it.trim() }
        // By line number of the quality's #EXT-X-STREAM-INF
        val searches = lines.indices.filter { index ->
            lines[index].startsWith("#EXT-X-STREAM-INF:") && lines.getOrNull(index + 1)?.contains(STITCHED_PATH) == true
        }.associateWith { index ->
            val line = lines[index]
            val name = TwitchPlaylist.attribute(line, "STABLE-VARIANT-ID") ?: TwitchPlaylist.attribute(line, "VIDEO")
            // The original quality is stored as "chunked" on most replays, under its own name on others
            val source = TwitchPlaylist.attribute(line, "IVS-VARIANT-SOURCE") == "source"
            listOfNotNull(name?.takeIf { it.isNotEmpty() }, "chunked".takeIf { source }).distinct().map { quality ->
                val url = "$folder/$quality/$file"
                url to pool.submit(Callable { exists(url) })
            }
        }
        val plain = searches.mapValues { (_, candidates) ->
            candidates.firstOrNull { (_, found) ->
                try {
                    found.get(CHECK_TIMEOUT_SECONDS + 1, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    false
                }
            }?.first
        }
        if (plain.values.all { it == null }) return null
        val out = ArrayList<String>()
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            when {
                index in plain -> {
                    plain[index]?.let {
                        out.add(line)
                        out.add(it)
                    }
                    index++ // the stitched playlist's URL
                }
                // The parsers make up URLs for these qualities from the first one's, which only fits Twitch's own lists
                line.startsWith("#EXT-X-SESSION-DATA") && line.contains("com.amazon.ivs.unavailable-media") -> {}
                else -> out.add(line)
            }
            index++
        }
        AdFilterLog.log("replay with ads in the video: playing the recording instead (${plain.values.count { it != null }} of ${plain.size} qualities)")
        return out.joinToString("\n")
    }

    /** Checks for plain files with [client]; see [withoutAds]. */
    fun checker(client: OkHttpClient): (String) -> Boolean {
        val timed = client.newBuilder().callTimeout(CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
        return { url ->
            try {
                timed.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (response.isSuccessful) {
                        val source = response.body.source()
                        source.request(CHECK_BYTES)
                        source.buffer.snapshot().utf8().contains("#EXTINF")
                    } else false
                }
            } catch (e: Exception) {
                false
            }
        }
    }

    /**
     * For the live recording that fills ad breaks: replaces stitched playlists like [withoutAds].
     * If that fails the playlist is emptied, so a break is never filled with another ad.
     *
     * @param previewUrl the recording's preview image, by video ID
     */
    class ArchiveInterceptor(client: OkHttpClient, private val previewUrl: (videoId: String) -> String?) : Interceptor {
        private val exists = checker(client)

        override fun intercept(chain: Interceptor.Chain): Response {
            val url = chain.request().url
            val response = chain.proceed(chain.request())
            if (!isReplayMaster(url.host, url.encodedPath) || !response.isSuccessful) return response
            val contentType = response.body.contentType()
            val text = response.body.string()
            val output = if (hasStitchedAds(text)) {
                withoutAds(text, previewUrl(url.pathSegments.last().removeSuffix(".m3u8")), null, exists).also {
                    if (it == null) AdFilterLog.log("recording has ads in the video and no plain files: not used")
                }.orEmpty()
            } else text
            return response.newBuilder().body(output.toResponseBody(contentType)).build()
        }
    }
}

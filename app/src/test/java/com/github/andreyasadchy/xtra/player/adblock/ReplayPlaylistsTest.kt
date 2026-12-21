package com.github.andreyasadchy.xtra.player.adblock

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayPlaylistsTest {
    private val folder = "https://d1.cloudfront.net/abc_streamer_123_456"
    private val preview = "$folder/storyboards/2650000000-strip-0.jpg"

    private fun variant(name: String, url: String, source: Boolean = false) =
        "#EXT-X-STREAM-INF:BANDWIDTH=1000,CODECS=\"avc1.4D401F,mp4a.40.2\",RESOLUTION=1280x720,STABLE-VARIANT-ID=\"$name\"" +
                ",IVS-VARIANT-SOURCE=\"${if (source) "source" else "transcode"}\"\n$url"

    private fun stitched(name: String, source: Boolean = false) = variant(name, "https://use12.playlist.ttvnw.net/v1/vod/token-$name.m3u8", source)

    private fun master(vararg variants: String) = "#EXTM3U\n" +
            "#EXT-X-SESSION-DATA:DATA-ID=\"com.amazon.ivs.unavailable-media\",VALUE=\"W10=\"\n" + variants.joinToString("\n")

    private fun urls(text: String?) = text!!.lines().filter { it.isNotEmpty() && !it.startsWith("#") }

    @Test
    fun `only playlists with stitched qualities are changed`() {
        assertTrue(ReplayPlaylists.hasStitchedAds(master(stitched("720p60"))))
        assertFalse(ReplayPlaylists.hasStitchedAds(master(variant("720p60", "$folder/720p60/index-dvr.m3u8"))))
        assertTrue(ReplayPlaylists.isReplayMaster("usher.ttvnw.net", "/vod/v2/123.m3u8"))
        assertFalse(ReplayPlaylists.isReplayMaster("usher.ttvnw.net", "/api/v2/channel/hls/vod.m3u8"))
        assertFalse(ReplayPlaylists.isReplayMaster("d1.cloudfront.net", "/vod/index-dvr.m3u8"))
    }

    @Test
    fun `stitched qualities become the plain recording files`() {
        val output = ReplayPlaylists.withoutAds(master(stitched("1080p60", true), stitched("720p60")), preview, "ARCHIVE") { true }
        assertEquals(listOf("$folder/1080p60/index-dvr.m3u8", "$folder/720p60/index-dvr.m3u8"), urls(output))
        assertEquals(2, StreamVariant.parse(output!!, "https://usher.ttvnw.net/vod/v2/1.m3u8").size)
        assertFalse(output.contains("unavailable-media"))
    }

    @Test
    fun `the original quality is also looked up as chunked, others aren't`() {
        val output = ReplayPlaylists.withoutAds(master(stitched("1080p60", true), stitched("720p60"), stitched("480p30")), preview, null) {
            it == "$folder/chunked/index-dvr.m3u8" || it == "$folder/480p30/index-dvr.m3u8"
        }
        // 720p60 has no plain file: left out with its description, so the player can't switch to it
        assertEquals(listOf("$folder/chunked/index-dvr.m3u8", "$folder/480p30/index-dvr.m3u8"), urls(output))
        assertFalse(output!!.contains("STABLE-VARIANT-ID=\"720p60\""))
        assertFalse(ReplayPlaylists.hasStitchedAds(output))
    }

    @Test
    fun `highlights have their own file name`() {
        val output = ReplayPlaylists.withoutAds(master(stitched("720p60")), preview, "HIGHLIGHT") { true }
        assertEquals(listOf("$folder/720p60/highlight-2650000000.m3u8"), urls(output))
    }

    @Test
    fun `null when no plain file can be found`() {
        val master = master(stitched("720p60"))
        assertNull(ReplayPlaylists.withoutAds(master, preview, null) { false })
        assertNull(ReplayPlaylists.withoutAds(master, preview, null) { throw IllegalStateException() })
        assertNull(ReplayPlaylists.withoutAds(master, null, null) { true })
        assertNull(ReplayPlaylists.withoutAds(master, "https://vod-secure.twitch.tv/_404/404_processing_320x180.png", null) { true })
    }

    /** What a break's recording lookup gets, with [plainFiles] on the server. */
    private fun recording(master: String, plainFiles: Set<String>): String {
        val server = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            val body = if (url.startsWith("https://usher.ttvnw.net/")) master else "#EXTM3U\n#EXTINF:10.000,\n0.ts"
            val found = url.startsWith("https://usher.ttvnw.net/") || url in plainFiles
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (found) 200 else 403).message("")
                .body((if (found) body else "").toResponseBody()).build()
        }.build()
        // The player's client answers through the interceptor first, then the fake server
        val client = OkHttpClient.Builder()
            .addInterceptor(ReplayPlaylists.ArchiveInterceptor(server) { id -> preview.takeIf { id == "2650000000" } })
            .addInterceptor(server.interceptors.single()).build()
        return client.newCall(Request.Builder().url("https://usher.ttvnw.net/vod/v2/2650000000.m3u8?sig=a").build()).execute().use { it.body.string() }
    }

    @Test
    fun `ad breaks are never filled from a recording with ads in it`() {
        val stitched = master(stitched("720p60"))
        assertEquals(listOf("$folder/720p60/index-dvr.m3u8"), urls(recording(stitched, setOf("$folder/720p60/index-dvr.m3u8"))))
        assertEquals("", recording(stitched, emptySet()))
        val plain = master(variant("720p60", "$folder/720p60/index-dvr.m3u8"))
        assertEquals(plain, recording(plain, emptySet()))
    }
}

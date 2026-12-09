package com.github.andreyasadchy.xtra.player.adblock

import com.github.andreyasadchy.xtra.player.adfilter.AdFilterConfig
import com.github.andreyasadchy.xtra.player.adfilter.PlaylistFilter
import com.github.andreyasadchy.xtra.player.adfilter.TwitchAdFilter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks what every ad blocking method must do, through [AdBlockers] the way the player builds
 * them: replays each recorded Twitch ad break (test resources `twitch-ad-breaks/`) in the worst
 * case, with no backup session, recording or proxy to fall back on, and checks that no ad
 * segment ever reaches the player.
 */
class AdBlockersTest {

    private val fixtures = listOf(
        "midroll-2adpod-2026-12-03",
        "midroll-rotation-2026-12-03",
        "midroll-complete30-2026-12-02",
        "midroll-fulltail-2026-12-02",
        "preroll-stitched-ad-2026-11-08",
    )

    private val masterUrl = "https://usher.example/master.m3u8"
    private val mediaUrl = "https://weaver.example/1080p60.m3u8"
    private val master = "#EXTM3U\n" +
            "#EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID=\"1080p60\",NAME=\"1080p60\",AUTOSELECT=YES,DEFAULT=YES\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS=\"avc1.64002A,mp4a.40.2\",VIDEO=\"1080p60\",FRAME-RATE=60.000\n" +
            "$mediaUrl\n"

    private fun polls(name: String): List<String> {
        val text = javaClass.classLoader!!.getResource("twitch-ad-breaks/$name.json")!!.readText()
        return (Json.parseToJsonElement(text) as JsonObject)["mediaPolls"]!!.jsonArray.map { it.jsonPrimitive.content }
    }

    /** Segment URIs titled as ads (anything but "live"), read without the code under test. */
    private fun adUris(polls: List<String>): Set<String> {
        val ads = HashSet<String>()
        for (poll in polls) {
            val lines = poll.lines()
            for ((i, line) in lines.withIndex()) {
                if (line.startsWith("#EXTINF:") && line.substringAfter(',') != "live") ads.add(lines[i + 1])
            }
        }
        return ads
    }

    private fun segmentUris(playlist: String): List<String> {
        val lines = playlist.lines()
        return lines.filter { it.isNotBlank() && !it.startsWith("#") } +
                lines.filter { it.startsWith("#EXT-X-TWITCH-PREFETCH:") }.map { it.substringAfter(':') }
    }

    /** Built like the player does, with nothing to fall back on. */
    private fun create(method: AdBlockMethod, breaks: MutableList<Boolean>): PlaylistFilter {
        return AdBlockers.create(
            channelLogin = "test",
            options = AdBlockerOptions(method = method, archiveFill = true, proxyTemplate = null),
            config = AdFilterConfig.DEFAULT.copy(consensusFetchBudgetMs = 50, searchBudgetMs = 50),
            host = AdBlockerHost(
                httpClient = OkHttpClient(),
                loadSignedOutMasterUrl = { _, _ -> null },
                loadMasterUrl = { _, _ -> null },
                loadArchiveMasterUrl = { null },
                onAdBreak = { breaks.add(it) },
                log = {},
            ),
        )
    }

    @Test
    fun noMethodEverPlaysAnAdSegment() {
        for (method in AdBlockMethod.entries) for (name in fixtures) {
            val polls = polls(name)
            val ads = adUris(polls)
            assertTrue("$name: the recording has ads", ads.isNotEmpty())
            val breaks = ArrayList<Boolean>()
            val blocker = create(method, breaks)
            blocker.onMultivariantPlaylist(master, masterUrl)
            for ((index, poll) in polls.withIndex()) {
                val out = blocker.onMediaPlaylist(poll, mediaUrl)
                assertTrue("$method $name poll $index: valid playlist", out.startsWith("#EXTM3U"))
                val played = segmentUris(out).filter { it in ads }
                assertTrue("$method $name poll $index: ad segments given to the player: $played", played.isEmpty())
            }
            assertTrue("$method $name: the ad break was noticed", breaks.contains(true))
        }
    }

    @Test
    fun eachMethodIsBuiltFromItsSetting() {
        val breaks = ArrayList<Boolean>()
        assertTrue(create(AdBlockMethod.fromPref("consensus"), breaks) is ConsensusAdBlocker)
        assertTrue(create(AdBlockMethod.fromPref("classic"), breaks) is TwitchAdFilter)
    }

    @Test
    fun unknownOrMissingSettingUsesTheCombinedMethod() {
        assertEquals(AdBlockMethod.COMBINED, AdBlockMethod.fromPref(null))
        assertEquals(AdBlockMethod.COMBINED, AdBlockMethod.fromPref("something else"))
    }

    @Test
    fun proxyAddressGetsTheChannelLogin() {
        assertEquals("https://proxy.example/live/somechannel.m3u8", AdBlockers.proxyUrl(" https://proxy.example/live/\$channel.m3u8 ", "SomeChannel"))
        assertNull(AdBlockers.proxyUrl("not a web address", "somechannel"))
        assertNull(AdBlockers.proxyUrl(null, "somechannel"))
    }
}

package com.github.andreyasadchy.xtra.player.adfilter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant

class TwitchAdFilterTest {

    private val t0 = Instant.parse("2026-12-01T18:00:00.000Z").toEpochMilliseconds()

    private fun pdt(index: Int) = "#EXT-X-PROGRAM-DATE-TIME:" + Instant.fromEpochMilliseconds(t0 + index * 2000L)

    /**
     * A Twitch-style media playlist. [segments] are (time index, uri, title); title "live" is
     * content, anything else an ad. [prefetch] URIs are listed as #EXT-X-TWITCH-PREFETCH.
     */
    private fun media(sequence: Long, segments: List<Triple<Int, String, String>>, prefetch: List<String> = emptyList(), ads: Boolean = false): String {
        val out = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:$sequence\n")
        if (ads) out.append("#EXT-X-DATERANGE:ID=\"stitched-ad-1\",CLASS=\"twitch-stitched-ad\",START-DATE=\"2026-12-01T18:00:00Z\"\n")
        for ((index, uri, title) in segments) {
            out.append(pdt(index)).append('\n')
            out.append("#EXTINF:2.000,$title\n")
            out.append(uri).append('\n')
        }
        for (uri in prefetch) out.append("#EXT-X-TWITCH-PREFETCH:$uri\n")
        return out.toString()
    }

    private fun master(vararg variants: Pair<String, String>): String {
        val out = StringBuilder("#EXTM3U\n")
        for ((name, url) in variants) {
            out.append("#EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID=\"$name\",NAME=\"$name\"\n")
            out.append("#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS=\"avc1.4D401F,mp4a.40.2\",VIDEO=\"$name\",FRAME-RATE=60.000\n")
            out.append(url).append('\n')
        }
        return out.toString()
    }

    /** Segment URIs in the order they are listed. */
    private fun uris(playlist: String) = playlist.lines().filter { it.isNotBlank() && !it.startsWith("#") }

    private fun tag(playlist: String, name: String) = playlist.lines().first { it.startsWith("$name:") }.substringAfter(':')

    private val primaryMasterUrl = "https://usher.ttvnw.net/api/v2/channel/hls/test.m3u8"
    private val primary720 = "https://video-weaver.test.hls.ttvnw.net/v1/playlist/primary720.m3u8"
    private val backup720 = "https://video-weaver.test.hls.ttvnw.net/v1/playlist/backup720.m3u8"

    @Test
    fun playlistsWithoutAdsPassThroughUnchanged() {
        val filter = TwitchAdFilter({ null }, { _, _ -> null }, {})
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        val text = media(100, (0..4).map { Triple(it, "https://seg/a$it.ts", "live") }, listOf("https://seg/a5.ts", "https://seg/a6.ts"))
        assertEquals(text, filter.onMediaPlaylist(text, primary720))
    }

    @Test
    fun adBreakSwitchesToAdFreeBackupWithoutReplayingOrRenumbering() {
        val backupMasterUrl = "https://usher.ttvnw.net/api/v2/channel/hls/test.m3u8?embed"
        // The backup is 1 segment behind the primary in time, with its own numbering and URIs.
        val backupText = media(900, (4..9).map { Triple(it, "https://seg/b$it.ts", "live") }, listOf("https://seg/b10.ts"))
        val texts = mapOf(backupMasterUrl to master("720p60" to backup720), backup720 to backupText)
        val adBreaks = mutableListOf<Boolean>()
        val filter = TwitchAdFilter({ texts[it] }, { _, type -> if (type == "embed") backupMasterUrl else null }, { adBreaks.add(it) })
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)

        // Before ads: segments 0-4 plus prefetch 5-6, numbered 100-106 by the player.
        val clean = media(100, (0..4).map { Triple(it, "https://seg/a$it.ts", "live") }, listOf("https://seg/a5.ts", "https://seg/a6.ts"))
        filter.onMediaPlaylist(clean, primary720)

        // Ads start: Twitch replaces content with ad segments.
        val withAds = media(102, (2..6).map { Triple(it, "https://seg/a$it.ts", "live") } + (7..9).map { Triple(it, "https://seg/ad$it.ts", "Amazon|123") }, ads = true)
        val out = filter.onMediaPlaylist(withAds, primary720)

        assertEquals(listOf(true), adBreaks)
        assertEquals("100", tag(out, "#EXT-X-MEDIA-SEQUENCE"))
        // What the player already had keeps its numbers, then the backup continues after time index 6.
        assertEquals(
            listOf("a0", "a1", "a2", "a3", "a4", "a5", "a6", "b7", "b8", "b9", "b10").map { "https://seg/$it.ts" },
            uris(out)
        )
        assertFalse(out.contains("https://seg/ad"))
        // Exactly one discontinuity, right where the source changes.
        val lines = out.lines()
        assertEquals(1, lines.count { it == "#EXT-X-DISCONTINUITY" })
        val disc = lines.indexOf("#EXT-X-DISCONTINUITY")
        assertEquals("https://seg/b7.ts", lines.drop(disc).first { !it.startsWith("#") })

        // Ads end: back to the primary stream, numbering continues without going backwards.
        val after = media(110, (10..14).map { Triple(it, "https://seg/a$it.ts", "live") })
        val out2 = filter.onMediaPlaylist(after, primary720)
        assertEquals(listOf(true, false), adBreaks)
        assertEquals("100", tag(out2, "#EXT-X-MEDIA-SEQUENCE"))
        val uris2 = uris(out2)
        assertEquals(listOf("b10", "a11", "a12", "a13", "a14").map { "https://seg/$it.ts" }, uris2.takeLast(5))
        assertEquals(2, out2.lines().count { it == "#EXT-X-DISCONTINUITY" })
    }

    @Test
    fun withoutAdFreeBackupAdSegmentsAreCutOut() {
        val filter = TwitchAdFilter({ null }, { _, _ -> null }, {})
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(media(100, (0..4).map { Triple(it, "https://seg/a$it.ts", "live") }), primary720)
        val withAds = media(102, (2..4).map { Triple(it, "https://seg/a$it.ts", "live") } + (5..7).map { Triple(it, "https://seg/ad$it.ts", "Amazon") } + listOf(Triple(8, "https://seg/a8.ts", "live")), ads = true)
        val out = filter.onMediaPlaylist(withAds, primary720)
        assertEquals(listOf("a0", "a1", "a2", "a3", "a4", "a8").map { "https://seg/$it.ts" }, uris(out))
        assertEquals("100", tag(out, "#EXT-X-MEDIA-SEQUENCE"))
        // The gap left by the ads is marked.
        val lines = out.lines()
        assertEquals("https://seg/a8.ts", lines.drop(lines.indexOf("#EXT-X-DISCONTINUITY")).first { !it.startsWith("#") })
    }

    private val backupMasterUrl = "https://usher.ttvnw.net/api/v2/channel/hls/test.m3u8?backup"
    private val backup360 = "https://video-weaver.test.hls.ttvnw.net/v1/playlist/backup360.m3u8"

    private fun master360() = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=640x360,VIDEO=\"360p30\",FRAME-RATE=30.000\n$backup360\n"

    private fun cleanStart() = media(100, (0..4).map { Triple(it, "https://seg/a$it.ts", "live") })
    private fun adsAt(seq: Long, from: Int) = media(seq, (from..from + 2).map { Triple(it, "https://seg/a$it.ts", "live") } + (from + 3..from + 5).map { Triple(it, "https://seg/ad$it.ts", "Amazon") }, ads = true)

    @Test
    fun slowBackupSearchDoesNotHoldUpTheRefresh() {
        val release = java.util.concurrent.CountDownLatch(1)
        val texts = mapOf(backupMasterUrl to master("720p60" to backup720), backup720 to media(900, (5..9).map { Triple(it, "https://seg/b$it.ts", "live") }))
        val filter = TwitchAdFilter(
            fetchText = { texts[it] },
            loadBackupMasterUrl = { _, type -> if (type == "embed") { release.await(); backupMasterUrl } else null },
            onAdBreak = {},
            searchBudgetMs = 200,
        )
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(cleanStart(), primary720)

        val started = System.nanoTime()
        val out = filter.onMediaPlaylist(adsAt(102, 2), primary720)
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("refresh waited ${waitedMs}ms", waitedMs < 1_000)
        // No backup yet: the ads are cut out.
        assertFalse(out.contains("https://seg/ad"))
        assertFalse(out.contains("https://seg/b"))

        // The token request finishes in the background; the next refresh uses the backup.
        release.countDown()
        Thread.sleep(300)
        val out2 = filter.onMediaPlaylist(adsAt(103, 3), primary720)
        assertTrue(out2.contains("https://seg/b9.ts"))
        assertFalse(out2.contains("https://seg/ad"))
    }

    @Test
    fun lowerQualityAdFreeBackupIsKeptOnEveryRefresh() {
        // Only the autoplay backup (360p) is ad-free; embed and popout have ads.
        val embedMaster = "https://usher.ttvnw.net/embed.m3u8"
        val embedMedia = "https://video-weaver.test.hls.ttvnw.net/v1/playlist/embed720.m3u8"
        var backupRefresh = 0
        val filter = TwitchAdFilter(
            fetchText = { url ->
                when (url) {
                    backupMasterUrl -> master360()
                    backup360 -> { backupRefresh++; media(900L + backupRefresh, (4 + backupRefresh..8 + backupRefresh).map { Triple(it, "https://seg/b$it.ts", "live") }) }
                    embedMaster -> master("720p60" to embedMedia)
                    embedMedia -> adsAt(500, 0)
                    else -> null
                }
            },
            loadBackupMasterUrl = { _, type -> when (type) { "autoplay" -> backupMasterUrl; "embed" -> embedMaster; else -> null } },
            onAdBreak = {},
        )
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(cleanStart(), primary720)
        val outs = (0..2).map { filter.onMediaPlaylist(adsAt(102L + it, 2 + it), primary720) }
        // Every refresh during the break gets the 360p backup; none falls back to cutting out ads.
        assertEquals(listOf(true, true, true), outs.map { it.contains("https://seg/b") })
        assertEquals((5..11).map { "b$it" }.map { "https://seg/$it.ts" }, uris(outs[2]).filter { it.contains("/b") })
        assertEquals(1, outs[2].lines().count { it == "#EXT-X-DISCONTINUITY" })
    }

    @Test
    fun sameQualityBackupIsUsedWithoutWaitingForSlowerOnes() {
        val popoutGate = java.util.concurrent.CountDownLatch(1)
        val texts = mapOf(backupMasterUrl to master("720p60" to backup720), backup720 to media(900, (5..9).map { Triple(it, "https://seg/b$it.ts", "live") }))
        val filter = TwitchAdFilter(
            fetchText = { texts[it] },
            loadBackupMasterUrl = { _, type ->
                when (type) {
                    "embed" -> backupMasterUrl
                    else -> { popoutGate.await(5, java.util.concurrent.TimeUnit.SECONDS); null }
                }
            },
            onAdBreak = {},
            searchBudgetMs = 1_500,
        )
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(cleanStart(), primary720)
        val started = System.nanoTime()
        val out = filter.onMediaPlaylist(adsAt(102, 2), primary720)
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        popoutGate.countDown()
        assertTrue(out.contains("https://seg/b9.ts"))
        assertTrue("refresh waited ${waitedMs}ms", waitedMs < 1_000)
    }

    @Test
    fun windowSlidesAndCountsDiscontinuities() {
        val stitcher = PlaylistStitcher(maxWindow = 4)
        stitcher.update(media(0, (0..3).map { Triple(it, "https://seg/a$it.ts", "live") }), "https://x/p.m3u8", "primary", false)
        stitcher.update(media(50, (4..5).map { Triple(it, "https://seg/b$it.ts", "live") }), "https://x/b.m3u8", "backup", false)
        val out = stitcher.update(media(8, (6..9).map { Triple(it, "https://seg/a$it.ts", "live") }), "https://x/p.m3u8", "primary", false)
        assertEquals(listOf("a6", "a7", "a8", "a9").map { "https://seg/$it.ts" }, uris(out))
        assertEquals("6", tag(out, "#EXT-X-MEDIA-SEQUENCE"))
        // Both source changes (to b4 and back to a6) happened; b4's left the window, a6's is still there.
        assertEquals("1", tag(out, "#EXT-X-DISCONTINUITY-SEQUENCE"))
        assertTrue(out.lines().first { it == "#EXT-X-DISCONTINUITY" }.isNotEmpty())
    }

    @Test
    fun relativeUrisAreResolvedAgainstTheirPlaylist() {
        val stitcher = PlaylistStitcher()
        val text = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:5\n#EXT-X-MAP:URI=\"init.mp4\"\n" + pdt(0) + "\n#EXTINF:2.000,live\nseg0.mp4\n"
        val out = stitcher.update(text, "https://host/path/playlist.m3u8?token=1", "primary", false)
        assertTrue(out.contains("#EXT-X-MAP:URI=\"https://host/path/init.mp4\""))
        assertEquals(listOf("https://host/path/seg0.mp4"), uris(out))
    }

    @Test
    fun parsesVariantAttributes() {
        val variants = TwitchAdFilter.parseVariants(master("chunked" to "https://a/1.m3u8", "480p30" to "https://a/2.m3u8"), primaryMasterUrl)
        assertEquals(listOf("chunked", "480p30"), variants.map { it.name })
        assertEquals(1280 * 720, variants[0].pixels)
        assertEquals(3000000L, variants[0].bandwidth)
    }
}

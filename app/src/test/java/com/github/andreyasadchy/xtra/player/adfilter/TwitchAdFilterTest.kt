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
    fun adSegmentsAreFoundPerSegment() {
        // Marker: everything not titled "live" is an ad.
        val marked = TwitchAdFilter.analyze(adsAt(100, 0))
        assertTrue(marked.ads)
        assertEquals(3, marked.adSegments)
        assertEquals(0, marked.liveTail)
        // No marker, but ad-titled segments left over at the end of a break: still ads.
        val leftover = TwitchAdFilter.analyze(media(100, (0..2).map { Triple(it, "https://seg/a$it.ts", "live") } + listOf(Triple(3, "https://seg/ad3.ts", "DCM|12345"))))
        assertTrue(leftover.ads)
        assertEquals(1, leftover.adSegments)
        // No marker and nothing ad-titled: a normal playlist, whatever the other titles are.
        val normal = TwitchAdFilter.analyze(media(100, (0..2).map { Triple(it, "https://seg/a$it.ts", "live") } + listOf(Triple(3, "https://seg/a3.ts", ""))))
        assertFalse(normal.ads)
        assertTrue(TwitchAdFilter.isAdTitle("Amazon|abc-123"))
        assertFalse(TwitchAdFilter.isAdTitle("live"))
    }

    @Test
    fun leftoverAdSegmentsWithoutMarkerAreCutOut() {
        val filter = TwitchAdFilter({ null }, { _, _ -> null }, {})
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        val text = media(100, (0..2).map { Triple(it, "https://seg/a$it.ts", "live") } + listOf(Triple(3, "https://seg/ad3.ts", "DCM|12345")) + (4..5).map { Triple(it, "https://seg/a$it.ts", "live") })
        val out = filter.onMediaPlaylist(text, primary720)
        assertFalse(out.contains("https://seg/ad"))
        assertEquals(listOf("a0", "a1", "a2", "a4", "a5").map { "https://seg/$it.ts" }, uris(out))
    }

    @Test
    fun breakTailPlaysTwitchStreamWithoutPrefetch() {
        // The marker is still there, but the ads are behind two live segments: no backup needed.
        var tokenRequests = 0
        val filter = TwitchAdFilter({ null }, { _, _ -> tokenRequests++; null }, {})
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(cleanStart(), primary720)
        val tail = media(103, (3..4).map { Triple(it, "https://seg/a$it.ts", "live") } + (5..6).map { Triple(it, "https://seg/ad$it.ts", "Amazon|1") } + (7..8).map { Triple(it, "https://seg/a$it.ts", "live") }, prefetch = listOf("https://seg/p9.ts"), ads = true)
        val out = filter.onMediaPlaylist(tail, primary720)
        assertEquals(listOf("a0", "a1", "a2", "a3", "a4", "a7", "a8").map { "https://seg/$it.ts" }, uris(out))
        assertFalse(out.contains("https://seg/p9.ts"))
        assertEquals(0, tokenRequests)
    }

    @Test
    fun adLadenBackupSessionIsKeptUntilItsAdEnds() {
        // Every backup has ads at first. A new token would be a new viewer session with its own
        // ad, so the sessions are kept and checked again; autoplay's ad ends and it's used.
        var now = 1_000_000L
        val autoplayMaster = "https://usher.ttvnw.net/autoplay.m3u8"
        var autoplayPolls = 0
        val tokens = mutableMapOf<String, Int>()
        val filter = TwitchAdFilter(
            fetchText = { url ->
                when (url) {
                    autoplayMaster -> master360()
                    backup360 -> {
                        autoplayPolls++
                        if (autoplayPolls < 3) adsAt(500L + autoplayPolls, autoplayPolls) else media(600, (6..10).map { Triple(it, "https://seg/b$it.ts", "live") })
                    }
                    backupMasterUrl -> master("720p60" to backup720)
                    backup720 -> adsAt(700, 0)
                    else -> null
                }
            },
            loadBackupMasterUrl = { _, type ->
                tokens[type] = (tokens[type] ?: 0) + 1
                if (type == "autoplay") autoplayMaster else backupMasterUrl
            },
            onAdBreak = {},
            clock = { now },
        )
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(cleanStart(), primary720)
        val outs = (0..2).map {
            now += 2_000
            filter.onMediaPlaylist(adsAt(102L + it, 2 + it), primary720).replace("#EXT-X-MEDIA-SEQUENCE", "")
        }
        // One token per type for the whole break so far, and no ad segment ever reached the output.
        assertTrue(tokens.toString(), tokens.values.all { it == 1 })
        assertTrue(outs.none { it.contains("https://seg/ad") })
        assertTrue(outs[2].contains("https://seg/b10.ts"))
    }

    @Test
    fun fullQualityAdLadenSessionIsReplacedAfterItsHoldTime() {
        var now = 1_000_000L
        var tokens = 0
        val filter = TwitchAdFilter(
            fetchText = { url -> when (url) { backupMasterUrl -> master("720p60" to backup720); backup720 -> adsAt(700, 0); else -> null } },
            loadBackupMasterUrl = { _, type -> if (type == "embed") { tokens++; backupMasterUrl } else null },
            onAdBreak = {},
            clock = { now },
        )
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(cleanStart(), primary720)
        fun poll(i: Int) { now += 2_000; filter.onMediaPlaylist(adsAt(102L + i, 2 + i), primary720) }
        (0..9).forEach { poll(it) } // 20 s
        assertEquals(1, tokens)
        now += TwitchAdFilter.SESSION_HOLD_MS
        poll(10) // held for longer than the hold time: dropped
        poll(11) // a new session
        assertEquals(2, tokens)
    }

    @Test
    fun playStationPlayerIsTriedOnPrerollsOnly() {
        var now = 1_000_000L
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        val filter = TwitchAdFilter({ null }, { platform, type -> asked.add("$type-$platform"); null }, {}, clock = { now })
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(cleanStart(), primary720)
        filter.onMediaPlaylist(adsAt(102, 2).replace("CLASS=", "X-TV-TWITCH-AD-ROLL-TYPE=\"PREROLL\",CLASS="), primary720)
        assertTrue(asked.toString(), "site-ps4" in asked)
        // A mid-roll long after the stream started.
        val later = TwitchAdFilter({ null }, { platform, type -> asked.add("later:$type-$platform"); null }, {}, clock = { now })
        now += 10 * 60 * 1000L
        later.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        later.onMediaPlaylist(cleanStart(), primary720)
        later.onMediaPlaylist(adsAt(102, 2).replace("CLASS=", "X-TV-TWITCH-AD-ROLL-TYPE=\"MIDROLL\",CLASS="), primary720)
        assertFalse(asked.toString(), "later:site-ps4" in asked)
        assertTrue(asked.toString(), "later:autoplay-android" in asked)
    }

    /** Adds Twitch's broadcast offset of the first segment (time index [first] is 1000 s + 2 s per index). */
    private fun withElapsed(text: String, first: Int) = text.replaceFirst("#EXT-X-TWITCH", "#EXT-X-TWITCH").let {
        it.replace(Regex("(#EXT-X-MEDIA-SEQUENCE:\\d+\n)"), "$1#EXT-X-TWITCH-ELAPSED-SECS:${1000 + first * 2}.000\n")
    }

    @Test
    fun adBreakWithoutBackupIsFilledFromTheLiveArchive() {
        val archiveMaster = "https://usher.ttvnw.net/vod/v2/123.m3u8"
        val archive720 = "https://d1.cloudfront.net/abc_test_123/720p60/index-dvr.m3u8"
        // The archive has recorded the broadcast up to 1040 s: 10 s segments 0.ts .. 103.ts.
        val archiveText = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-TWITCH-ELAPSED-SECS:0.000\n")
            for (k in 0..103) append("#EXTINF:10.000,\n$k.ts\n")
        }
        val lines = mutableListOf<String>()
        val filter = TwitchAdFilter(
            fetchText = { url ->
                when (url) {
                    archiveMaster -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,VIDEO=\"720p60\",FRAME-RATE=60.000\n$archive720\n"
                    archive720 -> archiveText
                    else -> null
                }
            },
            loadBackupMasterUrl = { _, _ -> null },
            onAdBreak = {},
            loadArchiveMasterUrl = { archiveMaster },
            log = { synchronized(lines) { lines.add(it) } },
        )
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(withElapsed(cleanStart(), 0), primary720)
        filter.onMediaPlaylist(withElapsed(adsAt(102, 2), 2), primary720) // finds the archive in the background
        Thread.sleep(300)
        val out = filter.onMediaPlaylist(withElapsed(adsAt(103, 3), 3), primary720)
        assertFalse(out.contains("https://seg/ad"))
        // Live played up to time index 4 (1008-1010 s); the archive continues with what was recorded after it.
        val archived = uris(out).filter { it.startsWith("https://d1.cloudfront.net/") }
        assertEquals(listOf(101, 102, 103).map { "https://d1.cloudfront.net/abc_test_123/720p60/$it.ts" }, archived)
        assertEquals(uris(out).indexOf(archived.first()), uris(out).indexOf("https://seg/a4.ts") + 1)
        // Archive segments are played at the time they were live.
        assertTrue(out.contains("#EXT-X-PROGRAM-DATE-TIME:" + kotlin.time.Instant.fromEpochMilliseconds(t0 + 10_000)))
        assertTrue(lines.toString(), lines.any { it.contains("archive 720p60") && it.contains("behind live") })
        // Ads over: back to live.
        val after = filter.onMediaPlaylist(withElapsed(media(120, (20..24).map { Triple(it, "https://seg/a$it.ts", "live") }), 20), primary720)
        assertEquals("https://seg/a24.ts", uris(after).last())
        assertTrue(lines.toString(), lines.any { it.startsWith("ad break over") && it.contains("archive") })
    }

    @Test
    fun archiveFillCanBeTurnedOff() {
        var asked = false
        val filter = TwitchAdFilter({ null }, { _, _ -> null }, {}, config = AdFilterConfig(archiveFill = false), loadArchiveMasterUrl = { asked = true; null })
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(cleanStart(), primary720)
        filter.onMediaPlaylist(adsAt(102, 2), primary720)
        Thread.sleep(200)
        assertFalse(asked)
    }

    @Test
    fun configFileInTheRepositoryMatchesTheDefaults() {
        val file = listOf(java.io.File("../adfilter-config.json"), java.io.File("adfilter-config.json"), java.io.File("/home/claude/xtra-tv/adfilter-config.json")).first { it.exists() }
        assertEquals(AdFilterConfig.DEFAULT, AdFilterConfig.parse(file.readText()))
    }

    @Test
    fun brokenConfigValuesKeepTheirDefaults() {
        assertEquals(null, AdFilterConfig.parse("not json"))
        val config = AdFilterConfig.parse("""{"adSignifiers": [], "adTitlePattern": "li", "backupTypes": [["embed"]], "sessionHoldMs": 5, "minLiveTail": "2", "archiveFill": false, "searchBudgetMs": 1500, "unknown": 1}""")!!
        val d = AdFilterConfig.DEFAULT
        assertEquals(d.adSignifiers, config.adSignifiers)
        assertEquals(d.adTitlePattern, config.adTitlePattern) // would match "live"
        assertEquals(d.backupTypes, config.backupTypes)
        assertEquals(d.sessionHoldMs, config.sessionHoldMs)
        assertEquals(d.minLiveTail, config.minLiveTail)
        assertEquals(false, config.archiveFill)
        assertEquals(1500L, config.searchBudgetMs)
    }

    @Test
    fun configChangesWhatIsTriedAndWhatCountsAsAnAd() {
        val config = AdFilterConfig(adSignifiers = listOf("new-ad-marker"), backupTypes = listOf("custom" to "web"), prerollTypes = emptyList())
        assertTrue(TwitchAdFilter.analyze(media(1, listOf(Triple(0, "u", "live"))) + "#EXT-X-DATERANGE:CLASS=\"new-ad-marker\"\n", config).ads)
        assertFalse(TwitchAdFilter.analyze(adsAt(1, 0).replace("Amazon", "live"), config).ads)
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        val filter = TwitchAdFilter({ null }, { platform, type -> asked.add("$type-$platform"); null }, {}, config = config)
        filter.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
        filter.onMediaPlaylist(cleanStart(), primary720)
        filter.onMediaPlaylist(adsAt(102, 2).replace("stitched", "new-ad-marker"), primary720)
        assertEquals(listOf("custom-web"), asked.toList())
    }

    @Test
    fun configStoreDownloadsCachesAndFallsBack() {
        val cache = java.io.File.createTempFile("adfilter-config", ".json").apply { delete() }
        var fetches = 0
        AdFilterConfigStore.refresh("https://example.test/c.json", cache, { fetches++; """{"sessionHoldMs": 30000}""" }, now = 1_000L)
        assertEquals(30_000L, AdFilterConfigStore.current.sessionHoldMs)
        assertTrue(cache.readText().contains("30000"))
        // Not due again for 6 hours.
        AdFilterConfigStore.refresh("https://example.test/c.json", cache, { fetches++; null }, now = 2_000L)
        assertEquals(1, fetches)
        // A failed download keeps the last good settings.
        AdFilterConfigStore.refresh("https://example.test/c.json", cache, { fetches++; "oops" }, now = 1_000L + 7 * 60 * 60 * 1000L)
        assertEquals(30_000L, AdFilterConfigStore.current.sessionHoldMs)
        // No URL: built-in defaults.
        AdFilterConfigStore.refresh("", cache, { null })
        assertEquals(AdFilterConfig.DEFAULT, AdFilterConfigStore.current)
        cache.delete()
    }

    @Test
    fun encryptionKeysSurviveStitching() {
        // An encrypted stream (e.g. 1440p HEVC) carries EXT-X-KEY; every segment must keep its key.
        val stitcher = PlaylistStitcher()
        val encrypted = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key1\",KEYFORMAT=\"identity\"\n" +
            (0..2).joinToString("") { pdt(it) + "\n#EXTINF:2.000,live\nhttps://seg/e$it.mp4\n" }
        stitcher.update(encrypted, "https://host/p/live.m3u8", "primary", false)
        // A clear backup, then the encrypted stream again.
        stitcher.update(media(50, (3..4).map { Triple(it, "https://seg/b$it.ts", "live") }), "https://x/b.m3u8", "backup", false)
        val back = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:5\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key2\",KEYFORMAT=\"identity\"\n" + pdt(5) + "\n#EXTINF:2.000,live\nhttps://seg/e5.mp4\n"
        val out = stitcher.update(back, "https://host/p/live.m3u8", "primary", false)
        val lines = out.lines()
        fun keyBefore(uri: String) = lines.take(lines.indexOf(uri)).last { it.startsWith("#EXT-X-KEY") }
        assertEquals("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"https://host/p/key1\",KEYFORMAT=\"identity\"", keyBefore("https://seg/e0.mp4"))
        assertEquals(keyBefore("https://seg/e0.mp4"), keyBefore("https://seg/e2.mp4"))
        assertEquals("#EXT-X-KEY:METHOD=NONE", keyBefore("https://seg/b3.ts"))
        assertEquals("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"https://host/p/key2\",KEYFORMAT=\"identity\"", keyBefore("https://seg/e5.mp4"))
    }

    @Test
    fun backupsKeepACodecTheDeviceIsAlreadyDecoding() {
        fun v(name: String, res: String, codecs: String) = TwitchAdFilter.Variant(name, 1, res, "60.000", res.split('x').let { it[0].toInt() * it[1].toInt() }, "https://v/$name", codecs)
        val hevc1440 = v("1440p60", "2560x1440", "hvc1.1.2.L150,mp4a.40.2")
        val avc1080 = v("1080p60", "1920x1080", "avc1.64002A,mp4a.40.2")
        val hevc1080 = v("1080p60hevc", "1920x1080", "hvc1.1.2.L123,mp4a.40.2")
        val av1720 = v("720p60av1", "1280x720", "av01.0.08M.08,mp4a.40.2")
        // Watching H.264 1080p: never switch to HEVC or AV1, even at the same resolution.
        assertEquals(avc1080, TwitchAdFilter.pickVariant(listOf(hevc1080, av1720, avc1080), avc1080.let { v("1080p60", "1920x1080", "avc1.64002A") }))
        // Watching 1440p HEVC: a backup without 1440p gives HEVC 1080p if it has it...
        assertEquals(hevc1080, TwitchAdFilter.pickVariant(listOf(avc1080, hevc1080), hevc1440))
        // ...else H.264, which every device decodes, rather than AV1.
        assertEquals(avc1080, TwitchAdFilter.pickVariant(listOf(av1720, avc1080), hevc1440))
        // Codecs are read from the multivariant playlist.
        assertEquals("avc", TwitchAdFilter.parseVariants(master("720p60" to primary720), primaryMasterUrl).single().videoCodec)
    }

    @Test
    fun cushionIsConfigurable() {
        assertEquals(8_000L, AdFilterConfig.DEFAULT.cushionMs)
        assertEquals(12_000L, AdFilterConfig.parse("""{"cushionMs": 12000}""")!!.cushionMs)
        assertEquals(8_000L, AdFilterConfig.parse("""{"cushionMs": 500}""")!!.cushionMs)
    }

    @Test
    fun changedTwitchQueryHashesAreUsed() {
        val newHash = "a".repeat(64)
        val body = """{"extensions":{"persistedQuery":{"sha256Hash":"ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9","version":1}},"operationName":"PlaybackAccessToken","variables":{"login":"test"}}"""
        val out = GqlHashes.apply(body, mapOf("PlaybackAccessToken" to newHash))
        assertTrue(out.contains(newHash))
        assertFalse(out.contains("ed230aa1"))
        assertTrue(out.contains("\"login\":\"test\""))
        // Other operations and no overrides: sent exactly as built.
        assertEquals(body, GqlHashes.apply(body, mapOf("ChannelClipCore" to newHash)))
        assertEquals(body, GqlHashes.apply(body, emptyMap()))
        // Batched requests
        val batch = "[$body,${body.replace("PlaybackAccessToken", "Other")}]"
        val outBatch = GqlHashes.apply(batch, mapOf("PlaybackAccessToken" to newHash))
        assertEquals(1, Regex(newHash).findAll(outBatch).count())
        // From the settings file: only valid hashes are taken.
        val config = AdFilterConfig.parse("""{"gqlHashes": {"PlaybackAccessToken": "${newHash.uppercase()}", "Bad": "xyz", "": "$newHash"}}""")!!
        assertEquals(mapOf("PlaybackAccessToken" to newHash), config.gqlHashes)
    }

    @Test
    fun targetDurationRecoversAfterTheArchive() {
        // Xtra's playlist parser turns a target duration under 10 s into 2 s refreshes; one archive
        // fill (10 s segments) must not leave the stream refreshing every 10 s afterwards.
        val stitcher = PlaylistStitcher()
        stitcher.update(media(0, (0..2).map { Triple(it, "https://seg/a$it.ts", "live") }), "https://x/p.m3u8", "primary", false)
        val archive = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-MEDIA-SEQUENCE:7\n" + pdt(3) + "\n#EXTINF:10.000,live\nhttps://vod/7.ts\n"
        assertEquals("10", tag(stitcher.update(archive, "https://vod/index-dvr.m3u8", "archive", false), "#EXT-X-TARGETDURATION"))
        val out = stitcher.update(media(10, (8..10).map { Triple(it, "https://seg/a$it.ts", "live") }), "https://x/p.m3u8", "primary", false)
        assertTrue(out.contains("https://vod/7.ts"))
        assertEquals("6", tag(out, "#EXT-X-TARGETDURATION"))
    }

    @Test
    fun proxyIsOnlyUsedWhenNoBackupIsAdFree() {
        val proxyMaster = "https://proxy.test/live/testchannel"
        val proxy720 = "https://video-weaver.proxy.test/v1/playlist/proxy720.m3u8"
        val asked = mutableListOf<String>()
        fun filter(backupsAdFree: Boolean) = TwitchAdFilter(
            fetchText = { url ->
                asked.add(url)
                when (url) {
                    proxyMaster -> master("720p60" to proxy720)
                    proxy720 -> media(800, (5..9).map { Triple(it, "https://seg/p$it.ts", "live") })
                    backupMasterUrl -> master("720p60" to backup720)
                    backup720 -> if (backupsAdFree) media(900, (5..9).map { Triple(it, "https://seg/b$it.ts", "live") }) else adsAt(700, 0)
                    else -> null
                }
            },
            loadBackupMasterUrl = { _, type -> if (type == "embed") backupMasterUrl else null },
            onAdBreak = {},
            loadProxyMasterUrl = { proxyMaster },
        )
        // A backup is ad-free: the proxy isn't contacted at all.
        filter(backupsAdFree = true).let {
            it.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
            it.onMediaPlaylist(cleanStart(), primary720)
            assertTrue(it.onMediaPlaylist(adsAt(102, 2), primary720).contains("https://seg/b9.ts"))
        }
        assertFalse(asked.toString(), asked.any { it.startsWith("https://proxy.test") || it.contains("proxy.test") })
        // Every backup has ads: the proxy's stream is played.
        filter(backupsAdFree = false).let {
            it.onMultivariantPlaylist(master("720p60" to primary720), primaryMasterUrl)
            it.onMediaPlaylist(cleanStart(), primary720)
            val out = it.onMediaPlaylist(adsAt(102, 2), primary720)
            assertTrue(out.contains("https://seg/p9.ts"))
            assertFalse(out.contains("https://seg/ad"))
        }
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

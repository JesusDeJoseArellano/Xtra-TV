package com.github.andreyasadchy.xtra.player.adblock

import com.github.andreyasadchy.xtra.player.adfilter.PlaylistStitcher
import com.github.andreyasadchy.xtra.player.adfilter.TwitchAdFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdMarkersTest {
    private val base = "https://video-weaver.example.hls.ttvnw.net/v1/playlist/abc.m3u8"

    private fun playlist(vararg body: String) = (listOf(
        "#EXTM3U",
        "#EXT-X-VERSION:3",
        "#EXT-X-TARGETDURATION:2",
        "#EXT-X-MEDIA-SEQUENCE:100",
    ) + body).joinToString("\n")

    private val liveA = arrayOf(
        "#EXT-X-PROGRAM-DATE-TIME:2026-12-09T20:00:00.000Z",
        "#EXTINF:2.000,live",
        "https://video-edge.example.net/v1/segment/live-a.ts",
    )
    private val liveB = arrayOf(
        "#EXT-X-PROGRAM-DATE-TIME:2026-12-09T20:00:02.000Z",
        "#EXTINF:2.000,live",
        "https://video-edge.example.net/v1/segment/live-b.ts",
    )

    @Test
    fun adUris() {
        assertTrue(AdMarkers.isAdUri("https://video-edge.example.net/adsquared/abc/seg1.ts"))
        assertTrue(AdMarkers.isAdUri("https://video-edge.example.net/_404/seg.ts?x=1"))
        // "stitched" is left to the remote settings file's ad signifiers
        assertFalse(AdMarkers.isAdUri("https://example.net/stitched-ad/seg.ts"))
        assertFalse(AdMarkers.isAdUri("https://video-edge.example.net/v1/segment/live-a.ts"))
        assertFalse(AdMarkers.isAdUri("https://example.net/v1/playlist/_404/x.m3u8"))
        // Only the path counts, not the query
        assertFalse(AdMarkers.isAdUri("https://video-edge.example.net/v1/segment/a.ts?src=adsquared"))
    }

    @Test
    fun adCues() {
        assertTrue(AdMarkers.isAdCue("#EXT-X-CUE-OUT:30"))
        assertTrue(AdMarkers.isAdCue("#EXT-X-DATERANGE:ID=\"x\",CLASS=\"twitch-ad\",START-DATE=\"2026-12-09T20:00:00Z\""))
        assertTrue(AdMarkers.isAdCue("#EXT-X-DATERANGE:ID=\"x\",CLASS=\"twitch-ad-quartile\",START-DATE=\"2026-12-09T20:00:00Z\""))
        assertTrue(AdMarkers.isAdCue("#EXT-X-DATERANGE:ID=\"x\",START-DATE=\"2026-12-09T20:00:00Z\",SCTE35-OUT=0xFC30"))
        assertFalse(AdMarkers.isAdCue("#EXT-X-DATERANGE:ID=\"x\",CLASS=\"twitch-maf-ad\",START-DATE=\"2026-12-09T20:00:00Z\""))
        assertFalse(AdMarkers.isAdCue("#EXT-X-DATERANGE:ID=\"playlist-creation\",CLASS=\"twitch-session\",START-DATE=\"2026-12-09T20:00:00Z\""))
        assertFalse(AdMarkers.isAdCue("#EXT-X-DATERANGE:ID=\"source\",CLASS=\"twitch-assignment\",START-DATE=\"2026-12-09T20:00:00Z\""))
    }

    @Test
    fun combinedMethodFlagsAdUrlEvenWhenTitledLive() {
        val text = playlist(*liveA,
            "#EXTINF:2.000,live",
            "https://video-edge.example.net/adsquared/abc/seg1.ts",
            *liveB)
        val parsed = TwitchPlaylist.parse(text, base)
        assertEquals(listOf(false, true, false), parsed.segments.map { it.isAd })
        assertTrue(parsed.hasAds)
    }

    @Test
    fun combinedMethodTreatsCueOutAsMarker() {
        val text = playlist("#EXT-X-CUE-OUT:30", "#EXTINF:2.000,Partner", "https://video-edge.example.net/v1/segment/x.ts", *liveB)
        val parsed = TwitchPlaylist.parse(text, base)
        assertTrue(parsed.adMarker)
        assertEquals(listOf(true, false), parsed.segments.map { it.isAd })
    }

    @Test
    fun cleanPlaylistHasNoAds() {
        val text = playlist(
            "#EXT-X-DATERANGE:ID=\"playlist-creation\",CLASS=\"twitch-session\",START-DATE=\"2026-12-09T20:00:00Z\"",
            *liveA, *liveB)
        assertFalse(TwitchPlaylist.parse(text, base).hasAds)
        val info = TwitchAdFilter.analyze(text)
        assertEquals(0, info.adSegments)
        assertFalse(info.ads)
    }

    @Test
    fun classicMethodCountsAdUrlsAndCues() {
        val urlAd = playlist(*liveA, "#EXTINF:2.000,live", "https://video-edge.example.net/_404/seg.ts", *liveB)
        val info = TwitchAdFilter.analyze(urlAd)
        assertEquals(1, info.adSegments)
        assertTrue(info.ads)

        val cue = playlist("#EXT-X-DATERANGE:ID=\"x\",START-DATE=\"2026-12-09T20:00:00Z\",SCTE35-OUT=0xFC30", *liveA, *liveB)
        assertTrue(TwitchAdFilter.analyze(cue).ads)
    }

    @Test
    fun stitcherDropsAdUrlSegments() {
        val text = playlist(*liveA, "#EXTINF:2.000,live", "https://video-edge.example.net/adsquared/abc/seg1.ts", *liveB)
        val out = PlaylistStitcher().update(text, base, "primary", adsPresent = false)
        assertFalse(out.contains("adsquared"))
        assertTrue(out.contains("live-a.ts"))
        assertTrue(out.contains("live-b.ts"))
    }

    @Test
    fun stitcherNeverPutsTsAfterFragmentedMp4() {
        val stitcher = PlaylistStitcher()
        val fmp4 = playlist("#EXT-X-MAP:URI=\"https://video-edge.example.net/init.mp4\"",
            "#EXT-X-PROGRAM-DATE-TIME:2026-12-09T20:00:00.000Z", "#EXTINF:2.000,live", "https://video-edge.example.net/v1/segment/a.mp4")
        stitcher.update(fmp4, base, "primary", adsPresent = false)
        val ts = playlist("#EXT-X-PROGRAM-DATE-TIME:2026-12-09T20:00:02.000Z", "#EXTINF:2.000,live", "https://backup.example.net/v1/segment/b.ts")
        val out = stitcher.update(ts, "https://backup.example.net/v1/playlist/x.m3u8", "backup", adsPresent = false)
        assertFalse(out.contains("b.ts"))
        assertTrue(out.contains("a.mp4"))
        assertEquals(1, stitcher.formatMismatches)
    }
}

package com.github.andreyasadchy.xtra.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The TV player's choices that don't need a device: Channel up / down and frame rate matching. */
class TvPlayerLogicTest {

    private val channels = listOf("a", "b", "c")

    @Test
    fun channelUpAndDownWrapAround() {
        assertEquals("b", FollowedChannelSwitcher.next(channels, { it == "a" }, 1))
        assertEquals("a", FollowedChannelSwitcher.next(channels, { it == "c" }, 1))
        assertEquals("c", FollowedChannelSwitcher.next(channels, { it == "a" }, -1))
    }

    @Test
    fun channelNotInTheListStartsAtEitherEnd() {
        assertEquals("a", FollowedChannelSwitcher.next(channels, { it == "x" }, 1))
        assertEquals("c", FollowedChannelSwitcher.next(channels, { it == "x" }, -1))
    }

    @Test
    fun noOtherChannelToSwitchTo() {
        assertNull(FollowedChannelSwitcher.next(emptyList<String>(), { true }, 1))
        assertNull(FollowedChannelSwitcher.next(listOf("a"), { it == "a" }, 1))
        assertEquals("a", FollowedChannelSwitcher.next(listOf("a"), { it == "x" }, 1))
    }

    @Test
    fun neighboursAreTheChannelsUpAndDownWithoutRepeats() {
        assertEquals(listOf("c", "a"), FollowedChannelSwitcher.neighbours(channels) { it == "b" })
        assertEquals(listOf("b"), FollowedChannelSwitcher.neighbours(listOf("a", "b")) { it == "a" })
        assertEquals(emptyList<String>(), FollowedChannelSwitcher.neighbours(listOf("a")) { it == "a" })
    }

    @Test
    fun refreshRateFitsWholeMultiplesOfTheFrameRate() {
        assertTrue(FrameRateMatcher.fits(60f, 30f))
        assertTrue(FrameRateMatcher.fits(59.94f, 29.97f))
        assertTrue(FrameRateMatcher.fits(50f, 50f))
        assertFalse(FrameRateMatcher.fits(60f, 50f))
        assertFalse(FrameRateMatcher.fits(50f, 60f))
    }

    @Test
    fun picksAFittingRefreshRateNear60() {
        val supported = listOf(24f, 50f, 60f, 100f, 120f)
        assertEquals(50f, FrameRateMatcher.pickRefreshRate(60f, supported, 25f))
        assertEquals(50f, FrameRateMatcher.pickRefreshRate(60f, supported, 50f))
        assertEquals(60f, FrameRateMatcher.pickRefreshRate(50f, supported, 30f))
        assertEquals(24f, FrameRateMatcher.pickRefreshRate(60f, supported, 24f))
    }

    @Test
    fun staysWhenTheCurrentRateFitsOrNoneDoes() {
        assertNull(FrameRateMatcher.pickRefreshRate(60f, listOf(50f, 60f), 30f))
        assertNull(FrameRateMatcher.pickRefreshRate(60f, listOf(60f), 50f))
        assertNull(FrameRateMatcher.pickRefreshRate(60f, listOf(50f, 60f), 0f))
    }

    @Test
    fun startFallsBackToAStreamThatLoadedNotJustOneWithAToken() {
        // popout got a token but its playlist didn't load; ps4 loaded (with ads)
        assertEquals("ps4", LiveStreamSessions.fallbackStartUrl(listOf("popout", "ps4", "site"), listOf(false, true, true)))
        // nothing loaded yet: the first with a token, as before
        assertEquals("popout", LiveStreamSessions.fallbackStartUrl(listOf("popout", null, "site"), listOf(false, false, false)))
        assertEquals("site", LiveStreamSessions.fallbackStartUrl(listOf(null, null, "site"), listOf(false, false, false)))
        // no token at all: null, so the player asks for the stream the usual way
        assertNull(LiveStreamSessions.fallbackStartUrl(listOf(null, null), listOf(false, false)))
    }
}

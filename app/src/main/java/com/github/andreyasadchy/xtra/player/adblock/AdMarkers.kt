package com.github.andreyasadchy.xtra.player.adblock

/**
 * Ad signs that both ad blocking methods check on top of the `stitched` marker (which the remote
 * settings file controls, see [com.github.andreyasadchy.xtra.player.adfilter.AdFilterConfig.adSignifiers])
 * and ad segment titles. Adapted from TTV AB (https://github.com/GosuDRM/TTV-AB, MIT License).
 *
 * - Ad segment URLs: paths with `/adsquared/` or `/_404/` in them are ad segments, even when a
 *   segment's title doesn't give it away.
 * - Ad cue tags: `#EXT-X-CUE-OUT` and a DATERANGE with `SCTE35-OUT` announce an ad break, as does a
 *   DATERANGE whose class is `twitch-ad…`. `twitch-maf-ad` isn't one: it's for client-side ads,
 *   which this app's player never plays.
 */
object AdMarkers {
    private val AD_PATHS = arrayOf("/adsquared/", "/_404/")
    private val AD_CLASS = Regex("^twitch-ad(?:-.*)?$")

    /** The segment at this URL is an ad. */
    fun isAdUri(uri: String): Boolean {
        val path = uri.substringBefore('?')
        if (path.endsWith(".m3u8")) return false
        return AD_PATHS.any { path.contains(it) }
    }

    /** This playlist line announces an ad break. */
    fun isAdCue(line: String): Boolean {
        return when {
            line.startsWith("#EXT-X-CUE-OUT") -> true
            line.startsWith("#EXT-X-DATERANGE:") -> isAdDateRange(line)
            else -> false
        }
    }

    /** A DATERANGE for an ad: an ad class or an SCTE-35 cue-out. */
    fun isAdDateRange(dateRange: String): Boolean {
        val cls = TwitchPlaylist.attribute(dateRange, "CLASS")
        return (cls != null && AD_CLASS.matches(cls)) ||
                dateRange.contains(",SCTE35-OUT=") || dateRange.contains(":SCTE35-OUT=")
    }

    /** The playlist text has an ad cue anywhere in it. */
    fun hasAdCue(text: String): Boolean {
        if (!text.contains("CUE-OUT") && !text.contains("SCTE35-OUT") && !text.contains("twitch-ad")) return false
        return text.lineSequence().any { isAdCue(it.trim()) }
    }
}

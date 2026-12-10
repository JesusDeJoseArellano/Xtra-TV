package com.github.andreyasadchy.xtra.player.adfilter

import com.github.andreyasadchy.xtra.player.adblock.AdMarkers
import java.net.URI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.time.Instant

/**
 * Builds one continuous HLS media playlist while the ad filter switches between Twitch's normal
 * stream, ad-free backup streams and ad-stripped versions of the normal stream.
 *
 * A live player expects a media sequence number to always point to the same segment, and a
 * change of source to be marked with EXT-X-DISCONTINUITY. So this keeps its own window:
 * - every segment gets a sequence number once and keeps it,
 * - segments are lined up by broadcast time (EXT-X-PROGRAM-DATE-TIME), so switching sources
 *   never replays or skips what was already played,
 * - a discontinuity is inserted wherever the source changes or ads were cut out.
 *
 * Twitch's #EXT-X-TWITCH-PREFETCH segments are included as normal segments, like Xtra's
 * low latency playlist parser does, so numbering stays the same as what the player already saw.
 *
 * Not thread safe: callers synchronize.
 */
class PlaylistStitcher(private val maxWindow: Int = 120) {

    private class Segment(
        val seq: Long,
        val uri: String,
        val duration: Double,
        val pdtMs: Long?,
        val pdtLine: String?,
        val extinf: String,
        val map: String?,
        val key: String?,
        val discontinuity: Boolean,
    )

    private val window = ArrayDeque<Segment>()
    private var nextSeq: Long? = null
    private var discontinuitySeq = 0L
    private var targetDuration = 0
    private var version = 3
    private var lastSource: String? = null

    /** Ads were skipped since the last appended segment. */
    private var pendingGap = false

    /** Segments left out because they were in the other format (fMP4 or TS) than the playlist. */
    var formatMismatches = 0
        private set

    /** Segments added by the last [update]; 0 means the player got nothing new to play. */
    var appended = 0
        private set

    /** Start time of the newest segment, or null. */
    val lastPdtMs: Long? get() = window.lastOrNull()?.pdtMs

    /**
     * Adds the new content of [text] (a media playlist loaded from [baseUrl], coming from [source])
     * and returns the playlist to give the player. With [adsPresent], segments whose #EXTINF title
     * isn't "live" are ads and are dropped.
     */
    fun update(text: String, baseUrl: String, source: String, adsPresent: Boolean): String {
        appended = 0
        var mediaSequence = 0L
        var currentMap: String? = null
        var currentKey: String? = null
        var pdtLine: String? = null
        var extinf: String? = null
        var gap = pendingGap
        val prefetch = mutableListOf<String>()
        var lastDuration = 2.0
        var lastPdtMs: Long? = null

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-TARGETDURATION:") -> {
                    // The current source's value, not the largest ever seen: one archive playlist (10 s
                    // segments) must not slow the player's playlist refreshes for the rest of the stream
                    targetDuration = line.substringAfter(':').trim().toIntOrNull() ?: targetDuration
                }
                line.startsWith("#EXT-X-VERSION:") -> {
                    version = max(version, line.substringAfter(':').trim().toIntOrNull() ?: 3)
                }
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-MAP:") -> currentMap = absoluteMap(line, baseUrl)
                // Encryption (e.g. 1440p HEVC streams): applies to every following segment of this playlist.
                line.startsWith("#EXT-X-KEY:") -> currentKey = absoluteMap(line, baseUrl).takeUnless { it.contains("METHOD=NONE") }
                line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> pdtLine = line
                line.startsWith("#EXTINF:") -> extinf = line
                line.startsWith("#EXT-X-TWITCH-PREFETCH:") -> {
                    prefetch.add(resolve(baseUrl, line.substringAfter(':').trim()))
                }
                !line.startsWith("#") -> {
                    // A segment URI: everything collected since the previous one belongs to it.
                    val inf = extinf
                    val segmentPdtLine = pdtLine
                    val segmentSeq = mediaSequence
                    pdtLine = null
                    extinf = null
                    mediaSequence++
                    if (inf == null) continue
                    if ((adsPresent && !inf.endsWith(",live")) || AdMarkers.isAdUri(line)) {
                        gap = true
                        continue
                    }
                    // fMP4 (EXT-X-MAP) and TS segments can't be mixed: an EXT-X-MAP applies to every
                    // later segment, even after a discontinuity, so TS after fMP4 (a 1440p HEVC/AV1
                    // stream filled from an H.264 backup) would be read with the wrong init segment
                    // and playback gets stuck. Such segments are left out, like ads.
                    val last = window.lastOrNull()
                    if (last != null && (last.map != null) != (currentMap != null)) {
                        gap = true
                        formatMismatches++
                        continue
                    }
                    val uri = resolve(baseUrl, line)
                    val duration = inf.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 2.0
                    val pdtMs = segmentPdtLine?.let { parseDate(it.substringAfter(':')) }
                    lastDuration = duration
                    lastPdtMs = pdtMs?.let { it + (duration * 1000).toLong() }

                    // Already have it (same file), or it's from before what was already played.
                    if (window.any { it.uri == uri }) {
                        gap = false
                        continue
                    }
                    if (isBeforeLast(pdtMs)) continue
                    append(segmentSeq, uri, duration, pdtMs, segmentPdtLine, inf, currentMap, currentKey, source, gap)
                    gap = false
                }
            }
        }

        // Prefetch segments: the URI is the one the segment keeps once it's listed normally, so
        // the duplicate check above skips it later. Times continue from the last listed segment.
        if (!adsPresent) {
            var t = lastPdtMs
            for (uri in prefetch) {
                val pdtMs = t
                t = t?.let { it + (lastDuration * 1000).toLong() }
                if (window.any { it.uri == uri }) continue
                if (isBeforeLast(pdtMs)) continue
                if (nextSeq == null) continue
                append(
                    seq = 0L,
                    uri = uri,
                    duration = lastDuration,
                    pdtMs = pdtMs,
                    pdtLine = pdtMs?.let { "#EXT-X-PROGRAM-DATE-TIME:" + Instant.fromEpochMilliseconds(it).toString() },
                    extinf = "#EXTINF:" + String.format(java.util.Locale.US, "%.3f", lastDuration) + ",live",
                    map = window.lastOrNull()?.map,
                    key = currentKey,
                    source = source,
                    gap = gap,
                )
                gap = false
            }
        }
        pendingGap = gap

        // Slide the window; count discontinuities that fall off the front.
        while (window.size > maxWindow) {
            if (window.first().discontinuity) discontinuitySeq++
            window.removeFirst()
        }
        return render()
    }

    private fun isBeforeLast(pdtMs: Long?): Boolean {
        val last = window.lastOrNull() ?: return false
        val lastPdt = last.pdtMs ?: return false
        return pdtMs != null && pdtMs < lastPdt + ((last.duration - 0.5) * 1000).toLong()
    }

    private fun append(seq: Long, uri: String, duration: Double, pdtMs: Long?, pdtLine: String?, extinf: String, map: String?, key: String?, source: String, gap: Boolean) {
        // Start out matching Twitch's numbering, then count on from there.
        val number = nextSeq ?: seq
        val changedSource = lastSource != null && lastSource != source
        window.addLast(Segment(number, uri, duration, pdtMs, pdtLine, extinf, map, key, window.isNotEmpty() && (changedSource || gap)))
        appended++
        nextSeq = number + 1
        lastSource = source
    }

    private fun render(): String {
        // Newest segment, not the longest in the window: Xtra's playlist parser treats a target duration
        // under 10 s as 2 s (low latency refreshes), so a 10 s archive segment still in the window must
        // not keep it at 10 s (a refresh every 10 s: the 2 s live buffer runs dry, the picture freezes).
        val longest = ceil(window.lastOrNull()?.duration ?: 2.0).toInt()
        val out = StringBuilder()
        out.append("#EXTM3U\n")
        out.append("#EXT-X-VERSION:").append(max(version, 3)).append('\n')
        out.append("#EXT-X-TARGETDURATION:").append(maxOf(targetDuration, longest, 1)).append('\n')
        out.append("#EXT-X-MEDIA-SEQUENCE:").append(window.firstOrNull()?.seq ?: nextSeq ?: 0L).append('\n')
        out.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(discontinuitySeq).append('\n')
        var map: String? = null
        var key: String? = null
        for ((index, segment) in window.withIndex()) {
            // DISCONTINUITY-SEQUENCE only counts tags that have left the window, so a tag on the
            // first segment is still written.
            if (segment.discontinuity) out.append("#EXT-X-DISCONTINUITY\n")
            if (segment.map != null && (segment.map != map || segment.discontinuity)) {
                out.append(segment.map).append('\n')
                map = segment.map
            }
            if (segment.key != key || (segment.discontinuity && segment.key != null)) {
                if (segment.key != null) {
                    out.append(segment.key).append('\n')
                } else if (index > 0) {
                    out.append("#EXT-X-KEY:METHOD=NONE\n")
                }
                key = segment.key
            }
            segment.pdtLine?.let { out.append(it).append('\n') }
            out.append(segment.extinf).append('\n')
            out.append(segment.uri).append('\n')
        }
        return out.toString()
    }

    companion object {
        fun parseDate(value: String): Long? {
            return Instant.parseOrNull(value.trim())?.toEpochMilliseconds()
        }

        /** Segment, map and key URIs are made absolute, since different sources have different base URLs. */
        fun resolve(baseUrl: String, uri: String): String {
            if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
            return try {
                URI(baseUrl).resolve(uri).toString()
            } catch (e: Exception) {
                uri
            }
        }

        private fun absoluteMap(line: String, baseUrl: String): String {
            val start = line.indexOf("URI=\"")
            if (start == -1) return line
            val valueStart = start + 5
            val end = line.indexOf('"', valueStart)
            if (end == -1) return line
            val uri = line.substring(valueStart, end)
            return line.substring(0, valueStart) + resolve(baseUrl, uri) + line.substring(end)
        }
    }
}

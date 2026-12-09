package com.github.andreyasadchy.xtra.player.adblock

import kotlin.math.roundToLong

/**
 * One Twitch live media playlist, read into what the consensus ad blocker needs.
 *
 * What Twitch puts in a live playlist (captured December 2026):
 * - Every segment is titled: `live` for the broadcast, the ad's source and ID for an ad
 *   (`DCM|265758505`, `Amazon|583548986339748680`).
 * - A stitched ad is announced by an `#EXT-X-DATERANGE` with `CLASS="twitch-stitched-ad"`,
 *   `ID="stitched-ad-…"`, its `START-DATE` and `DURATION`, usually one refresh before its first
 *   segment is listed.
 * - `#EXT-X-TWITCH-LIVE-SEQUENCE:n` gives the broadcast's own number for the next live segment.
 *   It's the same for every viewer, unlike `#EXT-X-MEDIA-SEQUENCE`, which counts this viewer's ad
 *   segments too. It's in the header when the playlist starts with a live segment, and before the
 *   first live segment after an ad, though Twitch sometimes leaves that one out.
 */
class TwitchPlaylist(
    val targetDuration: Int,
    val mediaSequence: Long,
    val segments: List<Segment>,
    /** The playlist carries Twitch's stitched-ad marker. */
    val adMarker: Boolean,
    val endList: Boolean,
    /** `#EXT-X-TWITCH-ELAPSED-SECS`: seconds since the broadcast started, at the first segment. */
    val elapsedSecs: Double? = null,
    /** A stitched ad here is a pre-roll (`X-TV-TWITCH-AD-ROLL-TYPE="PREROLL"`). */
    val preroll: Boolean = false,
) {
    class Segment(
        val uri: String,
        val durationSec: Double,
        val title: String,
        /** `#EXT-X-PROGRAM-DATE-TIME` of this segment (or worked out from the previous one), in ms. */
        val pdtMs: Long?,
        /** `#EXT-X-TWITCH-LIVE-SEQUENCE` given right before this segment, if any. */
        val liveSequenceTag: Long?,
        val isAd: Boolean,
        /** The `#EXT-X-MAP` tag (init segment, for fMP4 streams) that applies, with its URL made absolute. */
        val mapTag: String? = null,
        /** The `#EXT-X-KEY` tag that applies, with its URL made absolute; null if none or METHOD=NONE. */
        val keyTag: String? = null,
    )

    val hasAds: Boolean get() = adMarker || segments.any { it.isAd }

    companion object {
        /** Segment titles Twitch gives ads, used when the playlist has no marker: `Name|id`. */
        private val AD_TITLE = Regex("^[A-Za-z][\\w.-]*\\|")

        /**
         * Reads a media playlist. A segment is an ad if any of these says so (a live segment taken
         * for an ad costs nothing, since another session fills that moment; the reverse would show
         * the ad):
         * - the playlist carries the stitched-ad marker and the segment isn't titled `live`;
         * - its title looks like an ad's (`Name|id`);
         * - it starts inside a declared stitched ad (`START-DATE` + `DURATION`);
         * - its URL is an ad segment's ([AdMarkers.isAdUri]).
         * An `#EXT-X-CUE-OUT` or an ad DATERANGE ([AdMarkers.isAdDateRange]) counts as the marker.
         *
         * @param extraSignifiers more text that marks an ad break, from the remote settings file
         */
        fun parse(text: String, baseUrl: String, extraSignifiers: List<String> = emptyList()): TwitchPlaylist {
            var targetDuration = 0
            var mediaSequence = 0L
            var endList = false
            var elapsed: Double? = null
            var preroll = false
            var marker = extraSignifiers.any { it.length >= 3 && text.contains(it) }
            val adWindows = ArrayList<Pair<Long, Long>>()
            class Raw(val uri: String, val duration: Double, val title: String, val pdt: Long?, val liveSeq: Long?, val map: String?, val key: String?)
            var map: String? = null
            var key: String? = null
            val raws = ArrayList<Raw>()
            var pendingDuration: Double? = null
            var pendingTitle = ""
            var pendingPdt: Long? = null
            var pendingLiveSeq: Long? = null
            var lastPdtEnd: Long? = null
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                when {
                    line.isEmpty() -> {}
                    line.startsWith("#EXT-X-TARGETDURATION:") -> targetDuration = line.substringAfter(':').trim().toIntOrNull() ?: targetDuration
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: mediaSequence
                    line.startsWith("#EXT-X-ENDLIST") -> endList = true
                    line.startsWith("#EXT-X-TWITCH-ELAPSED-SECS:") -> elapsed = line.substringAfter(':').trim().toDoubleOrNull()
                    line.startsWith("#EXT-X-TWITCH-LIVE-SEQUENCE:") -> pendingLiveSeq = line.substringAfter(':').trim().toLongOrNull()
                    line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> pendingPdt = IsoTime.parse(line.substringAfter(':'))
                    line.startsWith("#EXT-X-MAP:") -> map = absoluteUri(line, baseUrl)
                    line.startsWith("#EXT-X-KEY:") -> key = if (attribute(line, "METHOD") == "NONE") null else absoluteUri(line, baseUrl)
                    line.startsWith("#EXT-X-CUE-OUT") -> marker = true
                    line.startsWith("#EXT-X-DATERANGE:") -> {
                        if (isStitchedAd(line)) {
                            marker = true
                            if (attribute(line, "X-TV-TWITCH-AD-ROLL-TYPE").equals("PREROLL", ignoreCase = true)) preroll = true
                            val start = attribute(line, "START-DATE")?.let { IsoTime.parse(it) }
                            val duration = attribute(line, "DURATION")?.toDoubleOrNull()
                            if (start != null && duration != null && duration > 0) {
                                adWindows.add(start to start + (duration * 1000).roundToLong())
                            }
                        }
                    }
                    line.startsWith("#EXTINF:") -> {
                        val body = line.removePrefix("#EXTINF:")
                        pendingDuration = body.substringBefore(',').trim().toDoubleOrNull()
                        pendingTitle = body.substringAfter(',', "").trim()
                    }
                    line.startsWith("#") -> {}
                    else -> {
                        val duration = pendingDuration ?: continue
                        val pdt = pendingPdt ?: lastPdtEnd
                        raws.add(Raw(resolve(baseUrl, line), duration, pendingTitle, pdt, pendingLiveSeq, map, key))
                        lastPdtEnd = pdt?.plus((duration * 1000).roundToLong())
                        pendingDuration = null
                        pendingTitle = ""
                        pendingPdt = null
                        pendingLiveSeq = null
                    }
                }
            }
            val segments = raws.map { raw ->
                val titledAd = if (marker) raw.title != LIVE_TITLE else isAdTitle(raw.title)
                // 50 ms of slack: the live segment right after an ad starts exactly at the ad's end.
                val inAdWindow = raw.pdt != null && adWindows.any { (start, end) -> raw.pdt >= start && raw.pdt < end - 50 }
                Segment(raw.uri, raw.duration, raw.title, raw.pdt, raw.liveSeq, titledAd || isAdTitle(raw.title) || inAdWindow || AdMarkers.isAdUri(raw.uri), raw.map, raw.key)
            }
            return TwitchPlaylist(targetDuration, mediaSequence, segments, marker, endList, elapsed, preroll)
        }

        const val LIVE_TITLE = "live"

        fun isAdTitle(title: String): Boolean = !title.startsWith(LIVE_TITLE, ignoreCase = true) && AD_TITLE.containsMatchIn(title)

        /**
         * Twitch's stitched ad DATERANGE, recognised the way Streamlink does: its class, its ID, or
         * Twitch's ad attributes. `twitch-maf-ad` (attributes `X-TTV-MAF-AD-…`) isn't one: it's for
         * client-side ads, which this app's player never plays.
         */
        fun isStitchedAd(dateRange: String): Boolean {
            return attribute(dateRange, "CLASS") == "twitch-stitched-ad" ||
                    attribute(dateRange, "ID")?.startsWith("stitched-ad-") == true ||
                    dateRange.contains(",X-TV-TWITCH-AD-") || dateRange.contains(":X-TV-TWITCH-AD-") ||
                    AdMarkers.isAdDateRange(dateRange)
        }

        /** An attribute of an HLS tag line, without quotes; null if it isn't there. */
        fun attribute(line: String, key: String): String? {
            for (needle in arrayOf(":$key=", ",$key=")) {
                val start = line.indexOf(needle)
                if (start == -1) continue
                val rest = line.substring(start + needle.length)
                return if (rest.startsWith('"')) {
                    val end = rest.indexOf('"', 1)
                    if (end == -1) null else rest.substring(1, end)
                } else {
                    rest.substringBefore(',')
                }
            }
            return null
        }

        /** A tag line with its `URI` attribute made absolute. */
        fun absoluteUri(line: String, baseUrl: String): String {
            val uri = attribute(line, "URI") ?: return line
            return line.replace("URI=\"$uri\"", "URI=\"${resolve(baseUrl, uri)}\"")
        }

        /** A playlist entry's URL resolved against the playlist's URL. */
        fun resolve(baseUrl: String, uri: String): String {
            if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
            val base = baseUrl.substringBefore('?')
            return if (uri.startsWith("/")) {
                val schemeEnd = base.indexOf("://")
                val hostEnd = if (schemeEnd == -1) -1 else base.indexOf('/', schemeEnd + 3)
                (if (hostEnd == -1) base else base.substring(0, hostEnd)) + uri
            } else {
                base.substringBeforeLast('/') + "/" + uri
            }
        }
    }
}

/** ISO 8601 times as in HLS playlists (`2026-12-03T04:02:39.524Z`), without java.time (API 26+). */
object IsoTime {
    private val PATTERN = Regex("^(\\d{4})-(\\d{2})-(\\d{2})[Tt](\\d{2}):(\\d{2}):(\\d{2})(?:[.,](\\d+))?(Z|z|[+-]\\d{2}:?\\d{2})?$")

    /** Milliseconds since 1970, or null if it isn't a time. A time without a zone is UTC. */
    fun parse(text: String): Long? {
        val m = PATTERN.matchEntire(text.trim().removeSurrounding("\"")) ?: return null
        val (y, mo, d, h, mi, s) = m.destructured
        val month = mo.toInt()
        val day = d.toInt()
        if (month !in 1..12 || day !in 1..31 || h.toInt() > 23 || mi.toInt() > 59 || s.toInt() > 60) return null
        val fraction = m.groupValues[7].let { if (it.isEmpty()) 0 else (it + "00").substring(0, 3).toInt() }
        val zone = m.groupValues[8]
        val offsetMinutes = if (zone.isEmpty() || zone == "Z" || zone == "z") 0 else {
            val digits = zone.substring(1).replace(":", "")
            val minutes = digits.substring(0, 2).toInt() * 60 + digits.substring(2, 4).toInt()
            if (zone[0] == '-') -minutes else minutes
        }
        val days = daysFromCivil(y.toLong(), month, day)
        return ((days * 24 + h.toLong()) * 60 + mi.toLong() - offsetMinutes) * 60_000L + s.toLong() * 1000L + fraction
    }

    /** `2026-12-03T04:02:39.524Z` for milliseconds since 1970. */
    fun format(ms: Long): String {
        val days = Math.floorDiv(ms, 86_400_000L)
        val dayMs = Math.floorMod(ms, 86_400_000L)
        val (y, m, d) = civilFromDays(days)
        val h = dayMs / 3_600_000
        val mi = dayMs / 60_000 % 60
        val s = dayMs / 1000 % 60
        val f = dayMs % 1000
        return String.format(java.util.Locale.US, "%04d-%02d-%02dT%02d:%02d:%02d.%03dZ", y, m, d, h, mi, s, f)
    }

    // Howard Hinnant's algorithms for the proleptic Gregorian calendar.
    private fun daysFromCivil(year: Long, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = Math.floorDiv(y, 400L)
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    private fun civilFromDays(days: Long): Triple<Long, Int, Int> {
        val z = days + 719_468
        val era = Math.floorDiv(z, 146_097L)
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
        val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
        val y = yoe + era * 400 + if (m <= 2) 1 else 0
        return Triple(y, m, d)
    }
}

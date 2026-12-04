package com.github.andreyasadchy.xtra.player.adblock

/**
 * Numbers the live segments of one session's playlist (one quality) with the broadcast's own
 * segment numbers (Twitch's live sequence), so the same moment can be matched across sessions.
 *
 * Twitch gives the number of a live segment only now and then (see [TwitchPlaylist]), so:
 * - Inside a run of live segments with no ad between them, numbers go up by one.
 * - A run starts from a `#EXT-X-TWITCH-LIVE-SEQUENCE` tag, or from a segment already numbered
 *   on an earlier refresh (remembered by its URL), counting forward and back from it.
 * - Numbers never carry across an ad: the ad replaced an unknown number of live segments. A run
 *   with nothing to start from stays unnumbered (and unused) until a later refresh numbers it;
 *   Twitch has been seen leaving the tag after an ad out for several refreshes.
 *
 * Not thread-safe: one per session and quality, used under the blocker's lock.
 */
class LiveSequencer {

    class LiveSegment(
        val seq: Long,
        val uri: String,
        val durationSec: Double,
        val pdtMs: Long?,
        val mapTag: String? = null,
        val keyTag: String? = null,
    )

    /** What one refresh of a session's playlist holds. */
    class Snapshot(
        val live: List<LiveSegment>,
        /** The newest segment listed is an ad (the session is in an ad break right now). */
        val tailIsAd: Boolean,
        val hasAds: Boolean,
        val targetDuration: Int,
        val endList: Boolean,
        val takenAtMs: Long,
        /**
         * A live segment number and the broadcast's elapsed seconds at it (from Twitch's
         * `ELAPSED-SECS`, when the playlist starts with a numbered live segment), to line the
         * live stream up with the broadcast's recording.
         */
        val elapsedAnchor: Pair<Long, Double>? = null,
        /** Ad segments listed, for the pre-roll ad requests. */
        val adUris: List<String> = emptyList(),
        val preroll: Boolean = false,
    ) {
        val newestLiveSeq: Long? get() = live.maxOfOrNull { it.seq }
        val oldestLiveSeq: Long? get() = live.minOfOrNull { it.seq }
    }

    /** Segment URL to live sequence number, for recent segments. */
    private val known = object : LinkedHashMap<String, Long>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > MAX_KNOWN
    }

    fun number(playlist: TwitchPlaylist, nowMs: Long): Snapshot {
        val segments = playlist.segments
        val seqs = arrayOfNulls<Long>(segments.size)
        var i = 0
        while (i < segments.size) {
            if (segments[i].isAd) {
                i++
                continue
            }
            var end = i
            while (end < segments.size && !segments[end].isAd) end++
            numberRun(segments, i, end, seqs)
            i = end
        }
        val live = ArrayList<LiveSegment>()
        segments.forEachIndexed { index, segment ->
            val seq = seqs[index] ?: return@forEachIndexed
            known[segment.uri] = seq
            live.add(LiveSegment(seq, segment.uri, segment.durationSec, segment.pdtMs, segment.mapTag, segment.keyTag))
        }
        return Snapshot(
            live = live,
            tailIsAd = segments.lastOrNull()?.isAd == true,
            hasAds = playlist.hasAds,
            targetDuration = playlist.targetDuration,
            endList = playlist.endList,
            takenAtMs = nowMs,
            elapsedAnchor = playlist.elapsedSecs?.let { elapsed -> seqs.firstOrNull()?.let { it to elapsed } },
            adUris = segments.filter { it.isAd }.map { it.uri },
            preroll = playlist.preroll,
        )
    }

    /** Numbers segments[from until to], a run of live segments, if anything in it gives a number. */
    private fun numberRun(segments: List<TwitchPlaylist.Segment>, from: Int, to: Int, seqs: Array<Long?>) {
        // Forward: a tag sets the number, otherwise one more than the previous segment, otherwise
        // what this URL was numbered before.
        var current: Long? = null
        for (j in from until to) {
            val segment = segments[j]
            current = segment.liveSequenceTag ?: current?.plus(1) ?: known[segment.uri]
            seqs[j] = current
        }
        // Backward, for segments before the first one numbered.
        val first = (from until to).firstOrNull { seqs[it] != null } ?: return
        for (j in first - 1 downTo from) {
            seqs[j] = seqs[j + 1]!! - 1
        }
        for (j in from until to) {
            if ((seqs[j] ?: 0) < 0) seqs[j] = null
        }
    }

    companion object {
        private const val MAX_KNOWN = 400
    }
}

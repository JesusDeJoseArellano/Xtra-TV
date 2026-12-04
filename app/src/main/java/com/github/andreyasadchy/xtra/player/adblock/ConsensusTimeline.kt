package com.github.andreyasadchy.xtra.player.adblock

import java.util.TreeMap
import kotlin.math.ceil
import kotlin.math.roundToLong

/**
 * Builds the playlist handed to the player, one broadcast segment at a time, from several viewer
 * sessions of the same stream. Each segment of the broadcast (by Twitch's live sequence number,
 * see [LiveSequencer]) is taken from any session that has it as live video. A session showing an
 * ad at that moment simply doesn't have it, so an ad only matters if every session has it at the
 * same time, and even then it's never played: that moment is left out.
 *
 * Rules, for the next segment number s:
 * 1. If a session has s live, it's played: the session that played the previous segment if it
 *    has it (no switching back and forth), otherwise the first in priority order, and a session
 *    with the quality asked for before one with a near quality.
 * 2. Otherwise s is left out once it's clear no session will have it: some session is already
 *    past s, and every session still working is either past s or in an ad. A session that's live
 *    but behind (sessions don't all have the same delay) is waited for, at most [maxWaitMs].
 * 3. Otherwise the player waits for the next refresh (all sessions are in an ad, or s isn't out
 *    yet).
 *
 * Each segment is decided once for every quality: whether it's played, from which session, its
 * media sequence number, its discontinuity sequence number and its program date time. So when
 * the player switches quality the playlists line up, as HLS requires. A discontinuity is marked
 * where segments were left out and where the session changes, so the player never assumes two
 * sessions' timestamps match. Program date times run on without the time left out: the player
 * places segments by the first one's time plus the durations, so a jump would move them.
 *
 * A quality the player stops loading is resynchronised when it's loaded again: segments that
 * have left every session's playlist are dropped from its playlist (its media sequence then
 * jumps forward, which players handle).
 *
 * Not thread-safe: called under the blocker's lock. Pure logic, no network: see [ConsensusAdBlocker].
 */
class ConsensusTimeline(
    private val maxWaitMs: Long = 8_000L,
    private val windowSize: Int = 20,
    private val log: (String) -> Unit = {},
) {
    /** One session's latest playlist for the quality being built. Sources are given in priority order. */
    class Source(val id: String, val snapshot: LiveSequencer.Snapshot?, val exactQuality: Boolean = true)

    private sealed class Decision {
        class Play(
            val outSeq: Long,
            val discontinuitySeq: Long,
            val pdtMs: Long,
            val durationSec: Double,
            val source: String,
        ) : Decision()

        object Leave : Decision()
    }

    private class Entry(
        val seq: Long,
        val mediaSeq: Long,
        val discontinuitySeq: Long,
        val uri: String,
        val durationSec: Double,
        val pdtMs: Long,
        val source: String,
        val mapTag: String?,
        val keyTag: String?,
    )

    private class Output(val name: String) {
        val entries = ArrayDeque<Entry>()
        var pointer: Long? = null
        var targetDuration = 0
        var lastBuiltMs = 0L
        /** Live segments seen recently, by number and session. */
        val memory = TreeMap<Long, HashMap<String, LiveSequencer.LiveSegment>>()
        /** The number each session's segment was last seen with (session + URL), to drop it from [memory] if Twitch renumbers it. */
        val numberOf = HashMap<String, Long>()
        /** Segments already played: never played twice, whatever number Twitch gives them later. */
        val played = object : LinkedHashMap<String, Boolean>(512, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > PLAYED_KEPT
        }
    }

    private val decisions = TreeMap<Long, Decision>()
    private var nextUndecided: Long? = null
    private var nextOutSeq = 0L
    private var lastPlay: Pair<Long, Decision.Play>? = null
    private var blocked: Pair<Long, Long>? = null
    private var waitingLogged = false
    private val outputs = HashMap<String, Output>()

    /** Counters for the log and tests. */
    var played = 0L
        private set
    var leftOut = 0L
        private set
    var switches = 0L
        private set

    /**
     * The playlist for one quality ([variant]), given every session's latest playlist for it.
     * [endList] adds `#EXT-X-ENDLIST` (the stream is over).
     */
    fun build(variant: String, sources: List<Source>, nowMs: Long, endList: Boolean = false): String {
        val out = outputs.getOrPut(variant) { Output(variant) }
        out.lastBuiltMs = nowMs
        val healthy = sources.filter { it.snapshot != null && nowMs - it.snapshot.takenAtMs <= staleMs(it.snapshot) }
        remember(out, sources)
        if (out.pointer == null) {
            out.pointer = startingPoint(out, sources)
        }
        var guard = 0
        while (out.pointer != null && guard++ < MAX_STEPS) {
            if (!step(out, sources, healthy, nowMs)) break
        }
        prune(out, nowMs)
        return render(out, endList)
    }

    private fun remember(out: Output, sources: List<Source>) {
        for (source in sources) {
            val snapshot = source.snapshot ?: continue
            if (snapshot.targetDuration > out.targetDuration) out.targetDuration = snapshot.targetDuration
            for (segment in snapshot.live) {
                // Twitch sometimes renumbers a session's segments after an ad (its live sequence
                // number is one too low for a while, then corrected): forget the old number.
                val key = source.id + "|" + segment.uri
                val before = out.numberOf.put(key, segment.seq)
                if (before != null && before != segment.seq) {
                    out.memory[before]?.let { bySource ->
                        if (bySource[source.id]?.uri == segment.uri) bySource.remove(source.id)
                        if (bySource.isEmpty()) out.memory.remove(before)
                    }
                    log("[${out.name}] ${source.id} renumbered a segment from $before to ${segment.seq}")
                }
                out.memory.getOrPut(segment.seq) { HashMap() }[source.id] = segment
            }
        }
    }

    /** Where a quality's playlist starts (or starts again after falling behind). */
    private fun startingPoint(out: Output, sources: List<Source>): Long? {
        val next = nextUndecided
        if (next == null) {
            // The first playlist: from the oldest live segment of the first session that has one.
            val start = sources.firstNotNullOfOrNull { it.snapshot?.oldestLiveSeq } ?: return null
            nextUndecided = start
            nextOutSeq = start
            return start
        }
        // Start at a segment already decided that this quality has, so all qualities line up.
        val firstPlayable = out.memory.keys.firstOrNull { seq -> decisions[seq] is Decision.Play && unplayed(out, seq) != null }
        return firstPlayable ?: next
    }

    /** Decides and adds the segment at the pointer; false to wait for the next refresh. */
    private fun step(out: Output, sources: List<Source>, healthy: List<Source>, nowMs: Long): Boolean {
        val s = out.pointer ?: return false
        val next = nextUndecided ?: return false
        when {
            s < next -> when (val decision = decisions[s]) {
                is Decision.Play -> {
                    val picked = pick(out, s, sources, decision.source)
                    if (picked == null) {
                        if (!isGone(s, healthy, out)) return false
                        resync(out, sources, "segment $s is no longer in any session's playlist")
                        return out.pointer != null && out.pointer != s
                    }
                    add(out, s, decision, picked.first, picked.second)
                }
                Decision.Leave -> out.pointer = s + 1
                null -> {
                    // Decided so long ago it was forgotten: this quality wasn't loaded for a while.
                    resync(out, sources, "it wasn't loaded for a while")
                    return out.pointer != null && out.pointer != s
                }
            }
            s == next -> {
                val picked = pick(out, s, sources, lastPlay?.second?.source)
                if (picked != null) {
                    val (source, segment) = picked
                    val play = decide(s, source, segment, nowMs)
                    add(out, s, play, source, segment)
                } else if (canLeaveOut(s, out, healthy, nowMs)) {
                    decisions[s] = Decision.Leave
                    nextUndecided = s + 1
                    blocked = null
                    leftOut++
                    out.pointer = s + 1
                } else {
                    if (!waitingLogged && healthy.isNotEmpty() && healthy.all { it.snapshot!!.tailIsAd }) {
                        log("every session is in an ad: waiting at segment $s")
                        waitingLogged = true
                    }
                    return false
                }
            }
            else -> out.pointer = next // can't happen: a quality can't get ahead of the decisions
        }
        return true
    }

    /** Decides to play segment [s] from [source], for every quality. */
    private fun decide(s: Long, source: String, segment: LiveSequencer.LiveSegment, nowMs: Long): Decision.Play {
        val previous = lastPlay
        val gap = previous != null && previous.first != s - 1
        val switched = previous != null && previous.second.source != source
        if (switched) {
            switches++
            log("segment $s: now from $source (was ${previous!!.second.source})")
        }
        val play = Decision.Play(
            outSeq = nextOutSeq++,
            discontinuitySeq = (previous?.second?.discontinuitySeq ?: 0L) + if (gap || switched) 1 else 0,
            // Runs on from the previous segment, without the time left out (see the class description).
            pdtMs = previous?.second?.let { it.pdtMs + (it.durationSec * 1000).roundToLong() } ?: segment.pdtMs ?: nowMs,
            durationSec = segment.durationSec,
            source = source,
        )
        decisions[s] = play
        lastPlay = s to play
        nextUndecided = s + 1
        blocked = null
        if (waitingLogged) {
            log("live video again at segment $s, from $source")
            waitingLogged = false
        }
        return play
    }

    private fun add(out: Output, seq: Long, play: Decision.Play, source: String, segment: LiveSequencer.LiveSegment) {
        if (source != play.source) {
            log("[${out.name}] segment $seq: from $source, ${play.source} doesn't have it in this quality")
        }
        val last = out.entries.lastOrNull()
        if (last != null && last.mediaSeq != play.outSeq - 1) {
            // Can't happen (every played segment is added in order, or the playlist starts again).
            out.entries.clear()
        }
        out.entries.addLast(Entry(seq, play.outSeq, play.discontinuitySeq, segment.uri, segment.durationSec, play.pdtMs, source, segment.mapTag, segment.keyTag))
        while (out.entries.size > windowSize) out.entries.removeFirst()
        if (ceil(segment.durationSec).toInt() > out.targetDuration) out.targetDuration = ceil(segment.durationSec).toInt()
        out.played[segment.uri] = true
        out.pointer = seq + 1
        played++
    }

    /** Drops this quality's playlist and starts it again from what the sessions have now. */
    private fun resync(out: Output, sources: List<Source>, reason: String) {
        log("[${out.name}] starting this quality's playlist again: $reason")
        out.entries.clear()
        val from = out.pointer ?: return
        val firstPlayable = out.memory.keys.firstOrNull { seq -> seq > from && decisions[seq] is Decision.Play && unplayed(out, seq) != null }
        out.pointer = firstPlayable ?: nextUndecided?.takeIf { it > from } ?: startingPoint(out, sources)
    }

    private fun unplayed(out: Output, s: Long): Map<String, LiveSequencer.LiveSegment>? {
        return out.memory[s]?.filterValues { !out.played.containsKey(it.uri) }?.takeIf { it.isNotEmpty() }
    }

    /** The session to take segment [s] from, if any has it: [preferred] if it can. */
    private fun pick(out: Output, s: Long, sources: List<Source>, preferred: String?): Pair<String, LiveSequencer.LiveSegment>? {
        val have = unplayed(out, s) ?: return null
        val exact = sources.filter { it.exactQuality }.map { it.id }.toSet()
        val anyExact = have.keys.any { it in exact }
        if (preferred != null && have.containsKey(preferred) && (preferred in exact || !anyExact || sources.none { it.id == preferred })) {
            return preferred to have.getValue(preferred)
        }
        val ordered = sources.filter { it.exactQuality } + sources.filter { !it.exactQuality }
        for (source in ordered) {
            have[source.id]?.let { return source.id to it }
        }
        // A session no longer listed (replaced) that still had it.
        return have.entries.first().let { it.key to it.value }
    }

    /**
     * True if no session will have segment [s]: one is past it, and every session still working is
     * past it, in an ad, or has been waited for long enough.
     */
    private fun canLeaveOut(s: Long, out: Output, healthy: List<Source>, nowMs: Long): Boolean {
        val past = out.memory.higherKey(s) != null
        if (!past) {
            blocked = null
            return false
        }
        val stillComing = healthy.any { source ->
            val snapshot = source.snapshot!!
            val newest = snapshot.newestLiveSeq
            !snapshot.tailIsAd && (newest == null || newest < s)
        }
        if (!stillComing) return true
        val since = blocked?.takeIf { it.first == s }?.second ?: nowMs.also { blocked = s to it }
        if (nowMs - since >= maxWaitMs) {
            log("segment $s: gave up waiting for a session that's behind")
            return true
        }
        return false
    }

    /** True if segment [s] has left the window of every session, so it can't be found anymore. */
    private fun isGone(s: Long, healthy: List<Source>, out: Output): Boolean {
        if (out.memory.higherKey(s) == null) return false
        return healthy.all { source -> source.snapshot!!.oldestLiveSeq?.let { it > s } ?: true }
    }

    private fun staleMs(snapshot: LiveSequencer.Snapshot): Long {
        return maxOf(STALE_MIN_MS, snapshot.targetDuration * 3_000L)
    }

    private fun prune(out: Output, nowMs: Long) {
        val pointer = out.pointer ?: return
        while (out.memory.isNotEmpty() && out.memory.firstKey() < pointer - MEMORY_BEHIND) {
            out.memory.pollFirstEntry()
        }
        out.numberOf.values.removeIf { it < pointer - MEMORY_BEHIND }
        // Qualities not loaded lately don't hold decisions back; they're resynchronised when loaded again.
        val oldestPointer = outputs.values.filter { nowMs - it.lastBuiltMs <= IDLE_MS }.mapNotNull { it.pointer }.minOrNull() ?: return
        while (decisions.isNotEmpty() && decisions.firstKey() < oldestPointer - DECISIONS_BEHIND) {
            decisions.pollFirstEntry()
        }
    }

    private fun render(out: Output, endList: Boolean): String {
        val sb = StringBuilder(4096)
        val fmp4 = out.entries.any { it.mapTag != null }
        sb.append("#EXTM3U\n#EXT-X-VERSION:").append(if (fmp4) 6 else 3).append('\n')
        sb.append("#EXT-X-TARGETDURATION:").append(maxOf(out.targetDuration, 1)).append('\n')
        val first = out.entries.firstOrNull()
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(first?.mediaSeq ?: nextOutSeq).append('\n')
        sb.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(first?.discontinuitySeq ?: (lastPlay?.second?.discontinuitySeq ?: 0L)).append('\n')
        var previous: Entry? = null
        for (entry in out.entries) {
            val discontinuity = previous != null && entry.discontinuitySeq != previous.discontinuitySeq
            if (discontinuity) sb.append("#EXT-X-DISCONTINUITY\n")
            if (entry.keyTag != previous?.keyTag || (discontinuity && entry.keyTag != null)) {
                if (entry.keyTag != null || previous != null) sb.append(entry.keyTag ?: "#EXT-X-KEY:METHOD=NONE").append('\n')
            }
            if (entry.mapTag != null && (entry.mapTag != previous?.mapTag || discontinuity)) {
                sb.append(entry.mapTag).append('\n')
            }
            sb.append("#EXT-X-PROGRAM-DATE-TIME:").append(IsoTime.format(entry.pdtMs)).append('\n')
            sb.append("#EXTINF:").append(String.format(java.util.Locale.US, "%.3f", entry.durationSec)).append(",live\n")
            sb.append(entry.uri).append('\n')
            previous = entry
        }
        if (endList) sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    companion object {
        private const val MAX_STEPS = 400
        private const val STALE_MIN_MS = 10_000L
        private const val MEMORY_BEHIND = 8
        private const val DECISIONS_BEHIND = 200
        private const val PLAYED_KEPT = 400
        private const val IDLE_MS = 60_000L
    }
}

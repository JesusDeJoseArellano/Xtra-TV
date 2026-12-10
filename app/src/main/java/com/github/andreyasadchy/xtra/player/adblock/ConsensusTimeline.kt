package com.github.andreyasadchy.xtra.player.adblock

import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToLong

/**
 * Builds the playlist handed to the player, one broadcast segment at a time, from several viewer
 * sessions of the same stream. Each segment of the broadcast (by Twitch's live sequence number,
 * see [LiveSequencer]) is taken from any session that has it as live video. A session showing an
 * ad at that moment simply doesn't have it, so an ad only matters if every session has it at the
 * same time, and even then it's never played.
 *
 * Rules, for the next segment number s:
 * 1. If a session has s live, it's played: the session that played the previous segment if it
 *    has it (no switching back and forth), otherwise the first in priority order, and a session
 *    with the quality asked for before one with a near quality.
 * 2. Otherwise s is left out once it's clear no session will have it: some session is already
 *    past s, and every session still working is either past s or in an ad. A session that's live
 *    but behind (sessions don't all have the same delay) is waited for, at most [maxWaitMs].
 * 3. Otherwise, if every session has been in an ad for [archiveAfterMs] and the broadcast's live
 *    recording (its archive video, which has no ads) is given, the recording is played from where
 *    the live video stopped, as far as it has been recorded (it runs behind live, so the picture
 *    may wait for it). As soon as a session is live again, the stream jumps back to live.
 * 4. Otherwise the player waits for the next refresh.
 *
 * Everything played goes into one plan shared by every quality: each item's media sequence
 * number, discontinuity sequence number, program date time and session are decided once, so
 * when the player switches quality the playlists line up, as HLS requires. A discontinuity is
 * marked where segments were left out and wherever the session (or the recording) changes, so the
 * player never assumes two sources' timestamps match. Program date times run on without the time
 * left out: the player places segments by the first one's time plus the durations, so a jump
 * would move them.
 *
 * A quality the player stops loading is resynchronised when it's loaded again: items that have
 * left every session's playlist are dropped from its playlist (its media sequence then jumps
 * forward, which players handle).
 *
 * Not thread-safe: called under the blocker's lock. Pure logic, no network: see [ConsensusAdBlocker].
 */
class ConsensusTimeline(
    private val maxWaitMs: Long = 8_000L,
    private val windowSize: Int = 30,
    private val archiveAfterMs: Long = 3_000L,
    private val log: (String) -> Unit = {},
) {
    /** One session's latest playlist for the quality being built. Sources are given in priority order. */
    class Source(val id: String, val snapshot: LiveSequencer.Snapshot?, val exactQuality: Boolean = true)

    /** A segment of the broadcast's recording: its start in seconds since the broadcast started. */
    class ArchiveSegment(val offsetSec: Double, val durationSec: Double, val uri: String, val mapTag: String? = null)

    private sealed class Item(val discontinuitySeq: Long, val pdtMs: Long, val durationSec: Double) {
        abstract val source: String

        class Live(val seq: Long, override val source: String, disc: Long, pdt: Long, duration: Double) : Item(disc, pdt, duration)

        class Archive(val offsetSec: Double, disc: Long, pdt: Long, duration: Double) : Item(disc, pdt, duration) {
            override val source get() = ARCHIVE
        }
    }

    private class Entry(
        val mediaSeq: Long,
        val discontinuitySeq: Long,
        val uri: String,
        val durationSec: Double,
        val pdtMs: Long,
        val mapTag: String?,
        val keyTag: String?,
    )

    private class Output(val name: String) {
        val entries = ArrayDeque<Entry>()
        /** The next plan item (media sequence number) to add. */
        var pointer: Long? = null
        var targetDuration = 0
        var lastBuiltMs = 0L
        /** Live segments seen recently, by number and session. */
        val memory = TreeMap<Long, HashMap<String, LiveSequencer.LiveSegment>>()
        /** The number each session's segment was last seen with (session + URL), to drop it from [memory] if Twitch renumbers it. */
        val numberOf = HashMap<String, Long>()
        /** Segments already played: never played twice, whatever number Twitch gives them later. */
        /** Formats already reported as not fitting this quality's playlist (logged once each). */
        val formatMismatchLogged = HashSet<String>()
        val played = object : LinkedHashMap<String, Boolean>(512, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > PLAYED_KEPT
        }
    }

    /** What's played, by media sequence number, for every quality. */
    private val plan = TreeMap<Long, Item>()
    private var nextOutSeq = 0L
    /** The next live segment number to decide on. */
    private var nextUndecided: Long? = null
    private var lastLiveDecided: Long? = null
    private var gapSinceLast = false
    private var blocked: Pair<Long, Long>? = null
    private var allAdsSinceMs: Long? = null
    private var inArchive = false
    /** A live segment number and the broadcast's elapsed seconds at it. */
    private var anchor: Pair<Long, Double>? = null
    private val outputs = HashMap<String, Output>()

    /** Counters for the log and tests. */
    var played = 0L
        private set
    var leftOut = 0L
        private set
    var switches = 0L
        private set
    var fromArchive = 0L
        private set

    /** True while the recording is being played or would be: the blocker should load it. */
    val wantsArchive: Boolean get() = inArchive || allAdsSinceMs != null

    /**
     * The playlist for one quality ([variant]), given every session's latest playlist for it and,
     * during a break no session can cover, the broadcast's recording in this quality ([archive]).
     * [endList] adds `#EXT-X-ENDLIST` (the stream is over).
     */
    fun build(variant: String, sources: List<Source>, nowMs: Long, endList: Boolean = false, archive: List<ArchiveSegment>? = null): String {
        val out = outputs.getOrPut(variant) { Output(variant) }
        out.lastBuiltMs = nowMs
        val healthy = sources.filter { it.snapshot != null && nowMs - it.snapshot.takenAtMs <= staleMs(it.snapshot) }
        remember(out, sources)
        if (out.pointer == null) {
            // Nothing live anywhere yet (every session opened on a pre-roll): start anyway, so the
            // recording can fill it.
            out.pointer = startingPoint(out, sources, archive) ?: if (plan.isEmpty() && nextUndecided == null) nextOutSeq else null
        }
        var guard = 0
        while (out.pointer != null && guard++ < MAX_STEPS) {
            if (!step(out, sources, healthy, archive, nowMs)) break
        }
        prune(out, nowMs)
        return render(out, endList)
    }

    /**
     * Checks the assumption everything rests on: that a live segment number means the same moment
     * in every session. Twitch's elapsed seconds (`ELAPSED-SECS`, at a playlist's first segment)
     * are compared between the first session and each other one, on playlists without ads (after
     * an ad, Twitch's numbering can be off for a while). The result is logged once per session,
     * and again if it changes, so it can be checked on real streams.
     */
    private fun checkAlignment(sources: List<Source>) {
        val reference = sources.firstOrNull()?.snapshot?.takeIf { !it.hasAds } ?: return
        val (refSeq, refElapsed) = reference.elapsedAnchor ?: return
        for (source in sources.drop(1)) {
            val snapshot = source.snapshot?.takeIf { !it.hasAds } ?: continue
            val (seq, elapsed) = snapshot.elapsedAnchor ?: continue
            val offBy = elapsed - (refElapsed + (seq - refSeq) * LIVE_SEGMENT_SEC)
            val state = alignment.getOrPut(source.id) { Alignment() }
            val aligned = abs(offBy) <= ALIGNMENT_TOLERANCE_SEC
            state.streak = if (aligned == state.lastAligned) state.streak + 1 else 1
            state.lastAligned = aligned
            if (state.streak == ALIGNMENT_CHECKS && state.reported != aligned) {
                state.reported = aligned
                log(if (aligned) "numbering check: ${source.id} lines up with ${sources.first().id}"
                    else "numbering check: ${source.id} is off by ${"%.1f".format(java.util.Locale.US, offBy)}s from ${sources.first().id} (segment numbers don't mean the same moment)")
            }
        }
    }

    private class Alignment {
        var lastAligned: Boolean? = null
        var streak = 0
        var reported: Boolean? = null
    }

    private val alignment = HashMap<String, Alignment>()

    /** For tests: whether each session's numbering was found to line up with the first session's. */
    val alignmentReport: Map<String, Boolean?> get() = alignment.mapValues { it.value.reported }

    private fun remember(out: Output, sources: List<Source>) {
        checkAlignment(sources)
        for (source in sources) {
            val snapshot = source.snapshot ?: continue
            if (snapshot.targetDuration > out.targetDuration) out.targetDuration = snapshot.targetDuration
            snapshot.elapsedAnchor?.let { anchor = it }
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
    private fun startingPoint(out: Output, sources: List<Source>, archive: List<ArchiveSegment>?, after: Long? = null): Long? {
        if (nextUndecided == null && plan.isEmpty()) {
            // The first playlist: from the oldest live segment of the first session that has one.
            val start = sources.firstNotNullOfOrNull { it.snapshot?.oldestLiveSeq } ?: return null
            nextUndecided = start
            nextOutSeq = start
            return start
        }
        // Start at an item already decided that this quality has, so all qualities line up.
        val from = maxOf(after?.plus(1) ?: Long.MIN_VALUE, nextOutSeq - windowSize)
        val firstPlayable = plan.tailMap(from, true).entries.firstOrNull { (_, item) -> resolve(out, item, archive, null) != null }?.key
        return firstPlayable ?: nextOutSeq
    }

    /** Adds the plan item at the pointer (deciding the next one if needed); false to wait for the next refresh. */
    private fun step(out: Output, sources: List<Source>, healthy: List<Source>, archive: List<ArchiveSegment>?, nowMs: Long): Boolean {
        val p = out.pointer ?: return false
        if (p < nextOutSeq) {
            val item = plan[p] ?: run {
                // Decided so long ago it was forgotten: this quality wasn't loaded for a while.
                resync(out, sources, archive, "it wasn't loaded for a while")
                return out.pointer != p
            }
            val resolved = resolve(out, item, archive, sources)
            if (resolved == null) {
                if (!isGone(item, healthy, out, archive)) return false
                resync(out, sources, archive, "an item is no longer available in this quality")
                return out.pointer != p
            }
            add(out, p, item, resolved)
            return true
        }
        return extend(out, sources, healthy, archive, nowMs)
    }

    /** Decides what's played next (a live segment, or the recording); false if nothing can be yet. */
    private fun extend(out: Output, sources: List<Source>, healthy: List<Source>, archive: List<ArchiveSegment>?, nowMs: Long): Boolean {
        val last = plan.lastEntry()?.value
        if (nextUndecided == null) {
            // Only the recording has been played so far (every session opened on a pre-roll):
            // live video starts with the first a session has.
            nextUndecided = sources.firstNotNullOfOrNull { it.snapshot?.oldestLiveSeq } ?: out.memory.keys.firstOrNull()
        }
        val s = nextUndecided
        if (s != null && last is Item.Archive && isBeforeRecordingEnd(s, last, out)) {
            // Back from the recording: don't play again what it already showed.
            nextUndecided = s + 1
            gapSinceLast = true
            return true
        }
        val picked = s?.let { pick(out, it, sources, (last as? Item.Live)?.source) }
        if (s != null && picked != null) {
            val (source, segment) = picked
            val switched = last != null && last.source != source
            if (switched) {
                switches++
                log("segment $s: now from $source (was ${last!!.source})")
            }
            if (inArchive) log("live video again at segment $s, from $source: leaving the recording")
            else if (allAdsSinceMs != null) log("live video again at segment $s, from $source")
            val gap = gapSinceLast || (last is Item.Live && last.seq != s - 1)
            append(Item.Live(s, source, nextDiscontinuity(last, gap || switched), nextPdt(last, segment.pdtMs ?: nowMs), segment.durationSec))
            lastLiveDecided = s
            nextUndecided = s + 1
            blocked = null
            allAdsSinceMs = null
            inArchive = false
            gapSinceLast = false
            return true
        }
        if (s != null && canLeaveOut(s, out, healthy, nowMs)) {
            nextUndecided = s + 1
            blocked = null
            leftOut++
            gapSinceLast = true
            return true
        }
        val allAds = healthy.isEmpty() || healthy.all { it.snapshot!!.tailIsAd || it.snapshot.live.isEmpty() }
        if (!allAds) {
            allAdsSinceMs = null
            return false
        }
        val since = allAdsSinceMs ?: nowMs.also {
            allAdsSinceMs = it
            log("every session is in an ad: waiting" + (s?.let { " at segment $it" } ?: ""))
        }
        if (archive != null && (inArchive || nowMs - since >= archiveAfterMs)) {
            val next = nextArchiveSegment(last, archive)?.takeIf { fitsFormat(out, it.mapTag) } ?: return false
            if (!inArchive) log("filling the break from the broadcast's recording" + (s?.let { ", ${"%.1f".format(java.util.Locale.US, behindLive(next, it))}s behind live" } ?: " (every session opened on an ad)"))
            inArchive = true
            val gap = gapSinceLast || (last is Item.Archive && abs(next.offsetSec - (last.offsetSec + last.durationSec)) > ARCHIVE_SLACK_SEC)
            append(Item.Archive(next.offsetSec, nextDiscontinuity(last, gap || last !is Item.Archive), nextPdt(last, nowMs), next.durationSec))
            gapSinceLast = false
            fromArchive++
            return true
        }
        return false
    }

    /**
     * True if live segment [s] is from before where the recording played up to: by Twitch's elapsed
     * seconds if known, otherwise anything more than 2 segments behind the newest live one.
     */
    private fun isBeforeRecordingEnd(s: Long, last: Item.Archive, out: Output): Boolean {
        val elapsed = elapsedAt(s)
        if (elapsed != null) return elapsed + LIVE_SEGMENT_SEC <= last.offsetSec + last.durationSec + ARCHIVE_SLACK_SEC
        val newest = out.memory.lastEntry()?.key ?: return false
        return s < newest - 2
    }

    /**
     * The recording's next segment: from where the last item ends in the broadcast, if recorded yet.
     * When nothing has been played yet, its newest segment (the recording runs close to live).
     */
    private fun nextArchiveSegment(last: Item?, archive: List<ArchiveSegment>): ArchiveSegment? {
        val end = when (last) {
            is Item.Archive -> last.offsetSec + last.durationSec
            is Item.Live -> elapsedAt(last.seq)?.plus(last.durationSec)
            null -> return archive.lastOrNull()
        } ?: return null
        val after = (last as? Item.Archive)?.offsetSec
        return archive.firstOrNull { it.offsetSec >= end - ARCHIVE_SLACK_SEC && (after == null || it.offsetSec > after + ARCHIVE_SLACK_SEC) }
    }

    /** The broadcast's elapsed seconds at the start of live segment [seq], from Twitch's 2-second segments. */
    private fun elapsedAt(seq: Long): Double? = anchor?.let { (a, elapsed) -> elapsed + (seq - a) * LIVE_SEGMENT_SEC }

    private fun behindLive(segment: ArchiveSegment, liveSeq: Long): Double = (elapsedAt(liveSeq) ?: segment.offsetSec) - segment.offsetSec

    private fun nextDiscontinuity(last: Item?, change: Boolean): Long = (last?.discontinuitySeq ?: 0L) + if (last != null && change) 1 else 0

    /** Program date times run on from the previous item, without the time left out (see the class description). */
    private fun nextPdt(last: Item?, first: Long): Long = last?.let { it.pdtMs + (it.durationSec * 1000).roundToLong() } ?: first

    private fun append(item: Item) {
        plan[nextOutSeq++] = item
    }

    /** This quality's segment for a plan item, or null if it doesn't have it (yet). */
    private fun resolve(out: Output, item: Item, archive: List<ArchiveSegment>?, sources: List<Source>?): Resolved? {
        return when (item) {
            is Item.Live -> {
                val picked = if (sources != null) pick(out, item.seq, sources, item.source) else unplayed(out, item.seq)?.entries?.first()?.toPair()
                picked?.let { (source, segment) ->
                    if (source != item.source && sources != null) log("[${out.name}] segment ${item.seq}: from $source, ${item.source} doesn't have it in this quality")
                    Resolved(segment.uri, segment.mapTag, segment.keyTag)
                }
            }
            is Item.Archive -> archive?.firstOrNull { abs(it.offsetSec - item.offsetSec) <= ARCHIVE_SLACK_SEC && fitsFormat(out, it.mapTag) }?.let { Resolved(it.uri, it.mapTag, null) }
        }
    }

    private class Resolved(val uri: String, val mapTag: String?, val keyTag: String?)

    private fun add(out: Output, outSeq: Long, item: Item, resolved: Resolved) {
        val last = out.entries.lastOrNull()
        if (last != null && last.mediaSeq != outSeq - 1) {
            // Can't happen (every item is added in order, or the playlist starts again).
            out.entries.clear()
        }
        out.entries.addLast(Entry(outSeq, item.discontinuitySeq, resolved.uri, item.durationSec, item.pdtMs, resolved.mapTag, resolved.keyTag))
        while (out.entries.size > windowSize) out.entries.removeFirst()
        if (ceil(item.durationSec).toInt() > out.targetDuration) out.targetDuration = ceil(item.durationSec).toInt()
        out.played[resolved.uri] = true
        out.pointer = outSeq + 1
        played++
    }

    /** Drops this quality's playlist and starts it again from what's available now. */
    private fun resync(out: Output, sources: List<Source>, archive: List<ArchiveSegment>?, reason: String) {
        log("[${out.name}] starting this quality's playlist again: $reason")
        out.entries.clear()
        out.pointer = startingPoint(out, sources, archive, after = out.pointer)
    }

    private fun unplayed(out: Output, s: Long): Map<String, LiveSequencer.LiveSegment>? {
        return out.memory[s]?.filterValues { !out.played.containsKey(it.uri) && fitsFormat(out, it.mapTag, s) }?.takeIf { it.isNotEmpty() }
    }

    /**
     * Whether a segment can follow this quality's playlist: fMP4 (with an `EXT-X-MAP` init
     * segment) after fMP4, TS (without) after TS. They can't be mixed, because an `EXT-X-MAP`
     * applies to every later segment of the playlist, even across a discontinuity: TS segments
     * after fMP4 ones would be read with the fMP4 init segment and playback gets stuck. That's
     * what happened at 1440p (HEVC or AV1, in fMP4) when a session only had H.264 (in TS). A
     * segment that doesn't fit counts as missing, so it's left out like an ad.
     */
    private fun fitsFormat(out: Output, mapTag: String?, s: Long? = null): Boolean {
        val fmp4 = out.entries.lastOrNull()?.let { it.mapTag != null } ?: return true
        if (fmp4 == (mapTag != null)) return true
        if (out.formatMismatchLogged.add(if (mapTag != null) "fmp4" else "ts")) {
            log("[${out.name}] " + (if (s != null) "segment $s: " else "") + "a source has this quality only as ${if (mapTag != null) "fMP4" else "TS"}, " +
                    "the playlist is ${if (fmp4) "fMP4" else "TS"}: not used (they can't be mixed)")
        }
        return false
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

    /** True if this quality can't get [item] anymore. */
    private fun isGone(item: Item, healthy: List<Source>, out: Output, archive: List<ArchiveSegment>?): Boolean {
        return when (item) {
            is Item.Live -> out.memory.higherKey(item.seq) != null &&
                    healthy.all { source -> source.snapshot!!.oldestLiveSeq?.let { it > item.seq } ?: true }
            // The recording keeps everything: gone only if this quality has no recording at all.
            is Item.Archive -> archive == null && !inArchive
        }
    }

    private fun staleMs(snapshot: LiveSequencer.Snapshot): Long {
        return maxOf(STALE_MIN_MS, snapshot.targetDuration * 3_000L)
    }

    private fun prune(out: Output, nowMs: Long) {
        val oldestLive = (lastLiveDecided ?: nextUndecided)?.minus(windowSize + MEMORY_BEHIND)
        if (oldestLive != null) {
            while (out.memory.isNotEmpty() && out.memory.firstKey() < oldestLive) out.memory.pollFirstEntry()
            out.numberOf.values.removeIf { it < oldestLive }
        }
        // Qualities not loaded lately don't hold the plan back; they're resynchronised when loaded again.
        val oldestPointer = outputs.values.filter { nowMs - it.lastBuiltMs <= IDLE_MS }.mapNotNull { it.pointer }.minOrNull() ?: return
        while (plan.isNotEmpty() && plan.firstKey() < oldestPointer - PLAN_BEHIND) plan.pollFirstEntry()
    }

    private fun render(out: Output, endList: Boolean): String {
        val sb = StringBuilder(4096)
        val fmp4 = out.entries.any { it.mapTag != null }
        sb.append("#EXTM3U\n#EXT-X-VERSION:").append(if (fmp4) 6 else 3).append('\n')
        sb.append("#EXT-X-TARGETDURATION:").append(maxOf(out.targetDuration, 1)).append('\n')
        val first = out.entries.firstOrNull()
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(first?.mediaSeq ?: nextOutSeq).append('\n')
        sb.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(first?.discontinuitySeq ?: (plan.lastEntry()?.value?.discontinuitySeq ?: 0L)).append('\n')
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
        const val ARCHIVE = "archive"
        private const val MAX_STEPS = 400
        private const val STALE_MIN_MS = 10_000L
        private const val MEMORY_BEHIND = 8
        private const val PLAN_BEHIND = 200
        private const val PLAYED_KEPT = 400
        private const val IDLE_MS = 60_000L
        private const val LIVE_SEGMENT_SEC = 2.0
        /** Twitch's ads can shift elapsed seconds by up to their fraction of a second. */
        private const val ALIGNMENT_TOLERANCE_SEC = 1.0
        private const val ALIGNMENT_CHECKS = 3
        /** Recording segments within this of a time count as at that time. */
        private const val ARCHIVE_SLACK_SEC = 0.5
    }
}

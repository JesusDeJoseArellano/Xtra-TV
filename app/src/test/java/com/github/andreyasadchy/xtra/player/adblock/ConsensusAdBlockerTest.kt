package com.github.andreyasadchy.xtra.player.adblock

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Replays real Twitch ad breaks (test resources `twitch-ad-breaks/`, recorded December 2026) as
 * the player's own session, against simulated standby sessions of the same broadcast, and checks
 * what the player is given: never an ad segment, every moment once and in order, and a playlist
 * that stays valid HLS from one refresh to the next.
 */
class ConsensusAdBlockerTest {

    /** Recordings where Twitch numbers the live segments consistently. */
    private val fixtures = listOf(
        "midroll-2adpod-2026-12-03",
        "midroll-rotation-2026-12-03",
        "midroll-complete30-2026-12-02",
    )

    /**
     * In this one Twitch numbers the live segments after the ad one too low for a while (its own
     * elapsed time disagrees), then corrects it; see [twitchRenumberingNeverReplaysOrShowsAnAd].
     */
    private val renumbered = "midroll-fulltail-2026-12-02"

    private fun polls(name: String): List<String> {
        val text = javaClass.classLoader!!.getResource("twitch-ad-breaks/$name.json")!!.readText()
        return (Json.parseToJsonElement(text) as JsonObject)["mediaPolls"]!!.jsonArray.map { it.jsonPrimitive.content }
    }

    /** Everything known about the recorded session: its ad segments and the broadcast number and time of its live ones. */
    private class Recording(polls: List<String>) {
        val adUris = HashSet<String>()
        val seqOf = HashMap<String, Long>()
        val pdtOf = HashMap<String, Long>()
        /** Broadcast time of each live segment number, from the first time it was seen. */
        val timeOfSeq = java.util.TreeMap<Long, Long>()
        val newestLiveByPoll = ArrayList<Long?>()

        init {
            // Numbered here without the code under test: Twitch's live sequence tag gives the
            // number of the next segment, and live segments without one follow the previous live
            // segment, unless an ad is in between. Two passes, so a segment numbered only on a
            // later refresh is known.
            val numbers = HashMap<String, Long>()
            fun numberPoll(poll: String): Long? {
                val lines = poll.lines()
                var tag: Long? = null
                var current: Long? = null
                var newest: Long? = null
                for ((i, line) in lines.withIndex()) {
                    if (line.startsWith("#EXT-X-TWITCH-LIVE-SEQUENCE:")) tag = line.substringAfter(':').toLong()
                    if (!line.startsWith("#EXTINF:")) continue
                    val uri = lines[i + 1]
                    if (line.substringAfter(',') != "live") {
                        current = null
                        tag = null
                        continue
                    }
                    current = tag ?: current?.plus(1) ?: numbers[uri]
                    tag = null
                    current?.let { numbers[uri] = it; newest = maxOf(newest ?: it, it) }
                }
                return newest
            }
            polls.forEach { numberPoll(it) }
            polls.forEach { newestLiveByPoll.add(numberPoll(it)) }
            for (poll in polls) {
                // Read without the code under test: a segment not titled "live" is an ad.
                val lines = poll.lines()
                var pdt: Long? = null
                for ((i, line) in lines.withIndex()) {
                    if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) pdt = IsoTime.parse(line.substringAfter(':'))
                    if (!line.startsWith("#EXTINF:")) continue
                    val uri = lines[i + 1]
                    if (line.substringAfter(',') != "live") adUris.add(uri)
                    pdt?.let { pdtOf[uri] = it }
                    pdt = null
                }
            }
            for ((uri, seq) in numbers) {
                seqOf[uri] = seq
                pdtOf[uri]?.let { timeOfSeq.putIfAbsent(seq, it) }
            }
        }

        /** Twitch's elapsed seconds at a live segment number, from the first refresh's header. */
        val elapsedAnchor: Pair<Long, Double>? = polls.first().let { poll ->
            val head = poll.substringBefore("#EXTINF")
            val seq = Regex("#EXT-X-TWITCH-LIVE-SEQUENCE:(\\d+)").find(head)?.groupValues?.get(1)?.toLong()
            val elapsed = Regex("#EXT-X-TWITCH-ELAPSED-SECS:([\\d.]+)").find(head)?.groupValues?.get(1)?.toDouble()
            if (seq != null && elapsed != null) seq to elapsed else null
        }

        fun elapsedOf(seq: Long): Double? = elapsedAnchor?.let { (s, e) -> e + (seq - s) * 2.0 }

        /** Time of a live segment number, worked out from the nearest known one before it. */
        fun timeOf(seq: Long): Long {
            val (s, t) = timeOfSeq.floorEntry(seq) ?: timeOfSeq.firstEntry()
            return t + (seq - s) * 2000
        }
    }

    /**
     * A simulated standby session: a clean copy of the broadcast (or one with its own ad) whose
     * newest segment follows the recorded session's, [lag] segments behind.
     */
    private class StandbyWorld(val recording: Recording, val lag: Int = 0, val adSeqs: LongRange? = null, val elapsedOffBy: Double = 0.0) {
        @Volatile var poll = 0
        private val edges = ArrayList<Long>()

        init {
            var edge = recording.newestLiveByPoll.firstNotNullOf { it }
            for (newest in recording.newestLiveByPoll) {
                edge = maxOf(edge + if (edges.isEmpty()) 0 else 1, newest ?: edge)
                edges.add(edge)
            }
        }

        fun edge(): Long = edges[poll.coerceAtMost(edges.size - 1)] - lag

        fun uriOf(type: String, seq: Long) = "https://standby.example/$type/seg/$seq.ts"
        fun adUriOf(type: String, seq: Long) = "https://standby.example/$type/ad/$seq.ts"

        fun media(type: String): String {
            val edge = edges[poll.coerceAtMost(edges.size - 1)] - lag
            val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n")
            val first = edge - 14
            sb.append("#EXT-X-MEDIA-SEQUENCE:$first\n#EXT-X-TWITCH-LIVE-SEQUENCE:$first\n")
            recording.elapsedOf(first)?.let { sb.append("#EXT-X-TWITCH-ELAPSED-SECS:${String.format(java.util.Locale.US, "%.3f", it + elapsedOffBy)}\n") }
            var afterAd = false
            for (seq in first..edge) {
                val ad = adSeqs != null && seq in adSeqs
                sb.append("#EXT-X-PROGRAM-DATE-TIME:").append(IsoTime.format(recording.timeOf(seq))).append('\n')
                if (ad) {
                    sb.append("#EXTINF:2.000,Amazon|123\n").append(adUriOf(type, seq)).append('\n')
                    afterAd = true
                } else {
                    if (afterAd) sb.append("#EXT-X-TWITCH-LIVE-SEQUENCE:$seq\n")
                    afterAd = false
                    sb.append("#EXTINF:2.000,live\n").append(uriOf(type, seq)).append('\n')
                }
            }
            if (adSeqs != null && edge >= adSeqs.first && first <= adSeqs.last) {
                sb.insert(sb.indexOf("#EXT-X-PROGRAM-DATE-TIME"), "#EXT-X-DATERANGE:ID=\"stitched-ad-1\",CLASS=\"twitch-stitched-ad\",START-DATE=\"${IsoTime.format(recording.timeOf(adSeqs.first))}\",DURATION=${(adSeqs.last - adSeqs.first + 1) * 2}.000\n")
            }
            return sb.toString()
        }
    }

    private class Played(val uri: String, val mediaSeq: Long, val discontinuitySeq: Long, val pdtMs: Long, val durationSec: Double)

    /** Reads an output playlist and checks it against the previous one, as a player would rely on. */
    private class HlsChecker {
        private val uriByMediaSeq = HashMap<Long, String>()
        private val discByMediaSeq = HashMap<Long, Long>()
        private var lastMediaSeq = -1L
        private var targetDuration: Int? = null
        val played = LinkedHashMap<String, Played>()

        fun check(text: String) {
            val lines = text.lines()
            assertEquals("#EXTM3U", lines.first())
            val td = lines.first { it.startsWith("#EXT-X-TARGETDURATION:") }.substringAfter(':').toInt()
            targetDuration?.let { assertTrue("target duration only grows", td >= it) }
            targetDuration = td
            val mediaSeq = lines.first { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }.substringAfter(':').toLong()
            var disc = lines.first { it.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") }.substringAfter(':').toLong()
            assertTrue("media sequence never goes back", mediaSeq >= lastMediaSeq)
            lastMediaSeq = mediaSeq
            var seq = mediaSeq
            var pdt: Long? = null
            var duration: Double? = null
            var first = true
            for (line in lines.drop(1)) {
                when {
                    line == "#EXT-X-DISCONTINUITY" -> {
                        assertFalse("no discontinuity tag before the first segment", first)
                        disc++
                    }
                    line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> pdt = IsoTime.parse(line.substringAfter(':'))
                    line.startsWith("#EXTINF:") -> {
                        duration = line.removePrefix("#EXTINF:").substringBefore(',').toDouble()
                        assertEquals("live", line.substringAfter(','))
                        assertTrue(duration <= td + 0.5)
                    }
                    line.isNotEmpty() && !line.startsWith("#") -> {
                        uriByMediaSeq[seq]?.let { assertEquals("media sequence $seq keeps its segment", it, line) }
                        discByMediaSeq[seq]?.let { assertEquals("media sequence $seq keeps its discontinuity sequence", it, disc) }
                        uriByMediaSeq[seq] = line
                        discByMediaSeq[seq] = disc
                        assertNotNull(pdt)
                        played.getOrPut(line) { Played(line, seq, disc, pdt!!, duration!!) }
                        seq++
                        pdt = null
                        first = false
                    }
                }
            }
        }
    }

    private class Run(val checker: HlsChecker, val blocker: ConsensusAdBlocker, val log: List<String>, val outputs: List<String>)

    /**
     * Plays [polls] through a blocker. [every] = 3 refreshes only every third recorded poll, as the
     * player does (every target duration, 6 s). [fetchDelayMs] slows the standby's playlist down
     * (with [budgetMs], a refresh then uses the one fetched for the previous refresh).
     */
    private fun run(
        polls: List<String>,
        world: StandbyWorld?,
        standbyTypes: List<String> = listOf("popout"),
        every: Int = 1,
        fetchDelayMs: Long = 0,
        budgetMs: Long = 1500,
    ): Run {
        val msPerPoll = 2000L * every
        var now = 1_000_000L
        val log = java.util.Collections.synchronizedList(ArrayList<String>())
        val ready = CountDownLatch(if (world == null) 0 else standbyTypes.size)
        val fetches = ConcurrentHashMap<String, Int>()
        val blocker = ConsensusAdBlocker(
            fetchText = { url ->
                fetches.merge(url, 1, Int::plus)
                when {
                    world == null -> null
                    url.endsWith("/master.m3u8") -> master(url.substringBeforeLast('/') + "/1080p60.m3u8").also { ready.countDown() }
                    else -> world.media(url.substringAfter("standby.example/").substringBefore('/')).also { if (fetchDelayMs > 0) Thread.sleep(fetchDelayMs) }
                }
            },
            loadStandbyMasterUrl = { playerType, _ -> if (world == null) null else "https://standby.example/$playerType/master.m3u8" },
            settings = ConsensusAdBlocker.Settings(
                standbyTypes = if (world == null) emptyList() else standbyTypes.map { it to "web" },
                spareTypes = emptyList(),
                fetchBudgetMs = budgetMs,
            ),
            log = { log.add(it) },
            clock = { now },
        )
        blocker.onMultivariantPlaylist(master(PRIMARY_URL), "https://usher.example/master.m3u8")
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        val checker = HlsChecker()
        val outputs = ArrayList<String>()
        for ((index, poll) in polls.withIndex()) {
            if (index % every != 0 && index != polls.size - 1) continue
            world?.poll = index
            val out = blocker.onMediaPlaylist(poll, PRIMARY_URL)
            checker.check(out)
            outputs.add(out)
            now += msPerPoll
        }
        return Run(checker, blocker, log, outputs)
    }

    /** The first refresh whose playlist lists an ad segment. */
    private fun firstAdPoll(polls: List<String>): Int = polls.indexOfFirst { poll -> poll.lines().any { it.startsWith("#EXTINF:") && it.substringAfter(',') != "live" } }

    private fun master(variantUrl: String) = "#EXTM3U\n" +
            "#EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID=\"1080p60\",NAME=\"1080p60\",AUTOSELECT=YES,DEFAULT=YES\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS=\"avc1.64002A,mp4a.40.2\",VIDEO=\"1080p60\",FRAME-RATE=60.000\n" +
            "$variantUrl\n"

    /** Broadcast segment numbers of what was played, in order. */
    private fun playedSeqs(run: Run, recording: Recording): List<Long> {
        return run.checker.played.keys.map { uri ->
            recording.seqOf[uri] ?: Regex("/seg/(\\d+)\\.ts$").find(uri)?.groupValues?.get(1)?.toLong()
            ?: error("played something that isn't a known live segment: $uri")
        }
    }

    @Test
    fun cleanStandbyCoversEveryRecordedBreak() {
        for (name in fixtures) for (every in listOf(1, 3)) {
            val polls = polls(name)
            val recording = Recording(polls)
            assertTrue("$name: the recording has an ad", recording.adUris.size >= 10)
            val run = run(polls, StandbyWorld(recording), every = every)
            val played = run.checker.played.keys
            assertTrue("$name: no ad played", played.none { it in recording.adUris })
            val seqs = playedSeqs(run, recording)
            assertEquals("$name: each moment once", seqs.size, seqs.toSet().size)
            assertEquals("$name: in order, nothing missing", (seqs.first()..seqs.last()).toList(), seqs)
            assertEquals("$name: nothing left out", 0L, run.blocker.leftOutForTest)
            assertTrue("$name: the standby filled the break", played.any { it.contains("standby.example") })
            val times = run.checker.played.values.map { it.pdtMs }
            assertEquals("$name: program date times go forward", times.sorted(), times)
        }
    }

    @Test
    fun slowStandbyIsUsedAtTheNextRefresh() {
        val polls = polls("midroll-2adpod-2026-12-03")
        val recording = Recording(polls)
        // Every standby playlist takes longer than the refresh waits for it.
        val run = run(polls, StandbyWorld(recording), fetchDelayMs = 250, budgetMs = 100)
        val seqs = playedSeqs(run, recording)
        assertTrue(run.checker.played.keys.none { it in recording.adUris })
        assertTrue(run.checker.played.keys.any { it.contains("standby.example") })
        assertEquals((seqs.first()..seqs.last()).toList(), seqs)
    }

    @Test
    fun standbyThatIsBehindIsWaitedFor() {
        for (name in fixtures) {
            val polls = polls(name)
            val recording = Recording(polls)
            val run = run(polls, StandbyWorld(recording, lag = 2))
            val seqs = playedSeqs(run, recording)
            assertTrue("$name: no ad played", run.checker.played.keys.none { it in recording.adUris })
            assertEquals("$name: in order, nothing missing", (seqs.first()..seqs.last()).toList(), seqs)
        }
    }

    @Test
    fun withoutStandbyAdsAreLeftOutAndPlaybackContinues() {
        for (name in fixtures) {
            val polls = polls(name)
            val recording = Recording(polls)
            val run = run(polls, world = null)
            val played = run.checker.played.keys
            assertTrue("$name: no ad played", played.none { it in recording.adUris })
            val seqs = playedSeqs(run, recording)
            assertEquals("$name: each moment once", seqs.size, seqs.toSet().size)
            assertEquals("$name: in order", seqs.sorted(), seqs)
            val newestRecorded = recording.newestLiveByPoll.last()!!
            assertEquals("$name: back to live after the break", newestRecorded, seqs.last())
            // Program date times run on without the time left out (the player adds up durations).
            for ((a, b) in run.checker.played.values.zipWithNext()) {
                assertEquals("$name: continuous program date times", a.pdtMs + (a.durationSec * 1000).toLong(), b.pdtMs)
            }
            // Where the ad was, there's a discontinuity in the playlist.
            val gaps = seqs.zipWithNext().filter { (a, b) -> b != a + 1 }
            for ((a, b) in gaps) {
                val before = run.checker.played.values.elementAt(seqs.indexOf(a))
                val after = run.checker.played.values.elementAt(seqs.indexOf(b))
                assertTrue("$name: discontinuity between $a and $b", after.discontinuitySeq > before.discontinuitySeq)
            }
        }
    }

    @Test
    fun twitchRenumberingNeverReplaysOrShowsAnAd() {
        val polls = polls(renumbered)
        val recording = Recording(polls)
        for (world in listOf(null, StandbyWorld(recording), StandbyWorld(recording, lag = 2))) {
            val run = run(polls, world)
            val played = run.checker.played.keys.toList()
            assertTrue(played.none { it in recording.adUris })
            assertEquals("never the same segment twice", played.size, played.toSet().size)
            // The recorded session's segments play in their own time order.
            val ownTimes = played.filter { it in recording.pdtOf }.map { recording.pdtOf.getValue(it) }
            assertEquals(ownTimes.sorted(), ownTimes)
            assertTrue(ownTimes.zipWithNext().all { (a, b) -> b > a })
            // At most the one segment whose number Twitch changed is left out.
            assertTrue("left out ${run.blocker.leftOutForTest}", world == null || run.blocker.leftOutForTest <= 1)
            assertTrue(run.log.any { it.contains("renumbered") })
        }
    }

    @Test
    fun standbyWithItsOwnAdAtTheSameTimeIsNeverPlayed() {
        val polls = polls("midroll-2adpod-2026-12-03")
        val recording = Recording(polls)
        // The standby has its own ad over the same moments (and a bit longer).
        val world = StandbyWorld(recording, adSeqs = 12_619L..12_641L)
        val run = run(polls, world)
        val played = run.checker.played.keys
        assertTrue(played.none { it in recording.adUris })
        assertTrue(played.none { it.contains("/ad/") })
        val seqs = playedSeqs(run, recording)
        assertEquals(seqs.sorted(), seqs)
        assertEquals(seqs.size, seqs.toSet().size)
    }

    @Test
    fun qualitiesStayLinedUpWhenThePlayerSwitches() {
        // The player loads two qualities (as when switching), through the recorded ad break.
        val polls = polls("midroll-2adpod-2026-12-03")
        val recording = Recording(polls)
        val world = StandbyWorld(recording)
        val variants = listOf("1080p60", "720p30")
        fun rewrite(text: String, variant: String) = if (variant == "1080p60") text else text.replace("/v1/segment/", "/v1/segment/$variant-")
        val masterText = "#EXTM3U\n" + variants.joinToString("") { v ->
            "#EXT-X-STREAM-INF:BANDWIDTH=${if (v == "1080p60") 6000000 else 3000000},RESOLUTION=${if (v == "1080p60") "1920x1080" else "1280x720"},CODECS=\"avc1.64002A,mp4a.40.2\",VIDEO=\"$v\",FRAME-RATE=${if (v == "1080p60") "60.000" else "30.000"}\nhttps://primary.example/$v.m3u8\n"
        }
        val blocker = ConsensusAdBlocker(
            fetchText = { url ->
                if (url.endsWith("/master.m3u8")) masterText.replace("https://primary.example/", url.substringBeforeLast('/') + "/")
                else {
                    val v = url.substringAfterLast('/').removeSuffix(".m3u8")
                    world.media("popout").replace("/seg/", "/seg/$v-")
                }
            },
            loadStandbyMasterUrl = { playerType, _ -> "https://standby.example/$playerType/master.m3u8" },
            settings = ConsensusAdBlocker.Settings(standbyTypes = listOf("popout" to "web"), spareTypes = emptyList()),
        )
        blocker.onMultivariantPlaylist(masterText, "https://usher.example/master.m3u8")
        Thread.sleep(300)
        val checkers = variants.associateWith { HlsChecker() }
        for ((index, poll) in polls.withIndex()) {
            world.poll = index
            for (v in variants) {
                // The second quality is loaded at the start, not loaded for a while (as when the
                // player switched away from it), then loaded again.
                if (v == "720p30" && index in 3 until polls.size / 2) continue
                checkers.getValue(v).check(blocker.onMediaPlaylist(rewrite(poll, v), "https://primary.example/$v.m3u8"))
            }
        }
        fun bySeq(v: String) = checkers.getValue(v).played.values.associateBy { played ->
            val uri = played.uri.replace("$v-", "")
            recording.seqOf[uri] ?: Regex("/seg/(\\d+)\\.ts$").find(uri)!!.groupValues[1].toLong()
        }
        val high = bySeq("1080p60")
        val low = bySeq("720p30")
        assertTrue(low.size > 5)
        for ((seq, played) in low) {
            val other = high[seq] ?: continue
            assertEquals("segment $seq: same media sequence in both qualities", other.mediaSeq, played.mediaSeq)
            assertEquals("segment $seq: same time in both qualities", other.pdtMs, played.pdtMs)
            assertEquals("segment $seq: same discontinuity sequence in both qualities", other.discontinuitySeq, played.discontinuitySeq)
        }
        assertTrue(checkers.values.all { c -> c.played.keys.none { it.replace("720p30-", "") in recording.adUris } })
    }

    @Test
    fun fragmentedMp4KeepsEachSessionsInitSegment() {
        // HEVC and AV1 streams are fMP4: every segment needs its session's init segment (EXT-X-MAP).
        val polls = polls("midroll-2adpod-2026-12-03").map { it.replaceFirst("#EXT-X-PROGRAM-DATE-TIME", "#EXT-X-MAP:URI=\"init-primary.mp4\"\n#EXT-X-PROGRAM-DATE-TIME") }
        val recording = Recording(polls)
        val world = StandbyWorld(recording)
        val blocker = ConsensusAdBlocker(
            fetchText = { url ->
                if (url.endsWith("/master.m3u8")) master(url.substringBeforeLast('/') + "/1080p60.m3u8")
                else world.media("popout").replaceFirst("#EXT-X-PROGRAM-DATE-TIME", "#EXT-X-MAP:URI=\"/popout/init-standby.mp4\"\n#EXT-X-PROGRAM-DATE-TIME")
            },
            loadStandbyMasterUrl = { playerType, _ -> "https://standby.example/$playerType/master.m3u8" },
            settings = ConsensusAdBlocker.Settings(standbyTypes = listOf("popout" to "web"), spareTypes = emptyList()),
        )
        blocker.onMultivariantPlaylist(master(PRIMARY_URL), "https://usher.example/master.m3u8")
        Thread.sleep(300)
        val checker = HlsChecker()
        var sawStandby = false
        for ((index, poll) in polls.withIndex()) {
            world.poll = index
            val out = blocker.onMediaPlaylist(poll, PRIMARY_URL)
            checker.check(out)
            if (!out.contains("#EXTINF")) continue
            assertTrue(out.contains("#EXT-X-VERSION:6"))
            var map: String? = null
            val lines = out.lines()
            for ((i, line) in lines.withIndex()) {
                if (line.startsWith("#EXT-X-MAP:")) map = TwitchPlaylist.attribute(line, "URI")
                if (!line.startsWith("#EXTINF")) continue
                val uri = lines[i + 1]
                val expected = if (uri.contains("standby.example")) "https://standby.example/popout/init-standby.mp4" else PRIMARY_URL.substringBeforeLast('/') + "/init-primary.mp4"
                assertEquals("init segment of $uri", expected, map)
                sawStandby = sawStandby || uri.contains("standby.example")
            }
        }
        assertTrue(sawStandby)
        assertTrue(checker.played.keys.none { it in recording.adUris })
    }

    @Test
    fun tsSegmentsNeverFollowFragmentedMp4() {
        // 1440p HEVC/AV1 is fMP4, but a standby may only have the quality in H.264, which is TS.
        // An EXT-X-MAP applies to every later segment, so a TS segment after fMP4 ones would be
        // read with the fMP4 init segment and playback gets stuck: the standby's TS segments must
        // never be put after fMP4 ones. The break is left out instead, and playback continues.
        val polls = polls("midroll-2adpod-2026-12-03").map { it.replaceFirst("#EXT-X-PROGRAM-DATE-TIME", "#EXT-X-MAP:URI=\"init-primary.mp4\"\n#EXT-X-PROGRAM-DATE-TIME") }
        val recording = Recording(polls)
        val world = StandbyWorld(recording)
        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        val blocker = ConsensusAdBlocker(
            fetchText = { url ->
                if (url.endsWith("/master.m3u8")) master(url.substringBeforeLast('/') + "/1080p60.m3u8")
                else world.media("popout") // TS: no EXT-X-MAP
            },
            loadStandbyMasterUrl = { playerType, _ -> "https://standby.example/$playerType/master.m3u8" },
            settings = ConsensusAdBlocker.Settings(standbyTypes = listOf("popout" to "web"), spareTypes = emptyList()),
            log = { logs.add(it) },
        )
        blocker.onMultivariantPlaylist(master(PRIMARY_URL), "https://usher.example/master.m3u8")
        Thread.sleep(300)
        val checker = HlsChecker()
        var liveAfterBreak = 0
        var sawAd = false
        for ((index, poll) in polls.withIndex()) {
            world.poll = index
            val out = blocker.onMediaPlaylist(poll, PRIMARY_URL)
            checker.check(out)
            var mapSeen = false
            val lines = out.lines()
            for ((i, line) in lines.withIndex()) {
                if (line.startsWith("#EXT-X-MAP:")) mapSeen = true
                if (!line.startsWith("#EXTINF")) continue
                val uri = lines[i + 1]
                if (mapSeen) assertTrue("TS segment $uri after fMP4 ones (refresh $index)", !uri.contains("standby.example"))
            }
            sawAd = sawAd || poll.lines().any { it.startsWith("#EXTINF:") && it.substringAfter(',') != "live" }
            if (sawAd && lines.any { it.startsWith("#EXTINF") }) liveAfterBreak++
        }
        assertTrue(checker.played.keys.none { it in recording.adUris })
        assertTrue(checker.played.keys.none { it.contains("standby.example") })
        assertTrue("playback continues after the break", liveAfterBreak > 0)
        assertTrue(logs.any { it.contains("can't be mixed") })
    }

    @Test
    fun recordingFillsABreakNoSessionCanCover() {
        // No standby, so the recorded session's ad can't be covered: the broadcast's recording
        // (10 s segments, 6 s behind live) is played until the live video is back.
        val polls = polls("midroll-2adpod-2026-12-03")
        val recording = Recording(polls)
        val world = StandbyWorld(recording)
        // Broadcast elapsed seconds of live segment 12605, from the recording's header.
        val elapsed0 = 25_211.25
        fun elapsedOf(seq: Long) = elapsed0 + (seq - 12_605) * 2.0
        val archiveLoads = java.util.concurrent.atomic.AtomicInteger()
        var now = 1_000_000L
        val log = java.util.Collections.synchronizedList(ArrayList<String>())
        val blocker = ConsensusAdBlocker(
            fetchText = { url ->
                when {
                    url == "https://archive.example/master.m3u8" -> master("https://archive.example/1080p60.m3u8")
                    url == "https://archive.example/1080p60.m3u8" -> {
                        val recorded = elapsedOf(world.edge()) - 6
                        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-MEDIA-SEQUENCE:0\n")
                        var offset = 0.0
                        while (offset + 10 <= recorded) {
                            sb.append("#EXTINF:10.000,\nhttps://archive.example/${offset.toLong()}.ts\n")
                            offset += 10
                        }
                        sb.toString()
                    }
                    else -> null
                }
            },
            loadStandbyMasterUrl = { _, _ -> null },
            settings = ConsensusAdBlocker.Settings(standbyTypes = emptyList(), spareTypes = emptyList()),
            log = { log.add(it) },
            clock = { now },
            loadArchiveMasterUrl = { archiveLoads.incrementAndGet(); "https://archive.example/master.m3u8" },
        )
        blocker.onMultivariantPlaylist(master(PRIMARY_URL), "https://usher.example/master.m3u8")
        val checker = HlsChecker()
        var archiveLoadsBeforeAd = 0
        for ((index, poll) in polls.withIndex()) {
            world.poll = index
            if (index <= firstAdPoll(polls)) archiveLoadsBeforeAd = archiveLoads.get()
            checker.check(blocker.onMediaPlaylist(poll, PRIMARY_URL))
            Thread.sleep(20) // the recording loads in the background
            now += 2000
        }
        assertEquals("the recording isn't looked up before a break", 0, archiveLoadsBeforeAd)
        val played = checker.played.keys.toList()
        assertTrue(played.none { it in recording.adUris })
        val fromRecording = played.filter { it.startsWith("https://archive.example/") }
        assertTrue("played from the recording: $fromRecording\n${log.joinToString("\n")}", fromRecording.isNotEmpty())
        // The recording continues from where the live video stopped (the next 10 s boundary)...
        val lastLiveBefore = played.takeWhile { !it.startsWith("https://archive.example/") }.last()
        val firstRecorded = fromRecording.first().substringAfterLast('/').removeSuffix(".ts").toDouble()
        val stoppedAt = elapsedOf(recording.seqOf.getValue(lastLiveBefore)) + 2
        assertTrue("recording from $firstRecorded, live stopped at $stoppedAt", firstRecorded >= stoppedAt - 0.5 && firstRecorded < stoppedAt + 10)
        // ...in order, and live comes back after it.
        assertEquals(fromRecording.sortedBy { it.substringAfterLast('/').removeSuffix(".ts").toLong() }, fromRecording)
        assertTrue(played.last().let { it in recording.seqOf })
        for ((a, b) in checker.played.values.zipWithNext()) {
            assertEquals("continuous program date times", a.pdtMs + (a.durationSec * 1000).toLong(), b.pdtMs)
        }
        assertTrue(log.any { it.contains("leaving the recording") })
    }

    @Test
    fun recordingCoversAPrerollEverySessionHas() {
        // Seen live (December 2026): all three signed-out sessions of a channel opened on the same
        // pre-roll. The recording, which runs a few seconds behind live, is played until live
        // video comes, then live continues from where the recording stopped.
        val prerollPolls = polls("preroll-stitched-ad-2026-11-08")
        val adUris = prerollPolls.flatMap { poll -> poll.lines().zipWithNext().filter { (a, _) -> a.startsWith("#EXTINF:") && a.substringAfter(',') != "live" }.map { it.second } }.toSet()
        fun elapsedOf(seq: Long) = 5000.0 + (seq - 1000) * 2
        fun edge(poll: Int) = 1000L + poll
        fun live(poll: Int): String {
            val first = edge(poll) - 14
            val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:$first\n#EXT-X-TWITCH-LIVE-SEQUENCE:$first\n#EXT-X-TWITCH-ELAPSED-SECS:${elapsedOf(first)}\n")
            for (seq in first..edge(poll)) sb.append("#EXT-X-PROGRAM-DATE-TIME:${IsoTime.format(1_796_000_000_000L + (seq - 1000) * 2000)}\n#EXTINF:2.000,live\nhttps://live.example/$seq.ts\n")
            return sb.toString()
        }
        var poll = 0
        var now = 1_000_000L
        val log = java.util.Collections.synchronizedList(ArrayList<String>())
        val blocker = ConsensusAdBlocker(
            fetchText = { url ->
                when (url) {
                    "https://archive.example/master.m3u8" -> master("https://archive.example/1080p60.m3u8")
                    "https://archive.example/1080p60.m3u8" -> {
                        val recorded = elapsedOf(edge(poll)) + 2 - 4
                        val sb = StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-TWITCH-ELAPSED-SECS:4900.000\n")
                        var offset = 4900.0
                        while (offset + 10 <= recorded) {
                            sb.append("#EXTINF:10.000,\nhttps://archive.example/${offset.toLong()}.ts\n")
                            offset += 10
                        }
                        sb.toString()
                    }
                    else -> null
                }
            },
            loadStandbyMasterUrl = { _, _ -> null },
            settings = ConsensusAdBlocker.Settings(standbyTypes = emptyList(), spareTypes = emptyList()),
            log = { log.add(it) },
            clock = { now },
            loadArchiveMasterUrl = { "https://archive.example/master.m3u8" },
        )
        blocker.onMultivariantPlaylist(master(PRIMARY_URL), "https://usher.example/master.m3u8")
        val checker = HlsChecker()
        // 6 refreshes of pre-roll (every session has it), then live video.
        for (i in 0 until 16) {
            poll = i
            val text = if (i < prerollPolls.size) prerollPolls[i] else live(i)
            checker.check(blocker.onMediaPlaylist(text, PRIMARY_URL))
            Thread.sleep(20)
            now += 2000
        }
        val played = checker.played.keys.toList()
        assertTrue(played.none { it in adUris })
        val recorded = played.takeWhile { it.startsWith("https://archive.example/") }
        assertTrue("the recording covered the pre-roll: $played\n${log.joinToString("\n")}", recorded.isNotEmpty())
        val liveSeqs = played.drop(recorded.size).map { it.substringAfterLast('/').removeSuffix(".ts").toLong() }
        assertTrue(liveSeqs.isNotEmpty())
        assertEquals(liveSeqs.sorted(), liveSeqs)
        // Live picks up where the recording stopped: nothing it showed is played again.
        val recordingEnd = recorded.last().substringAfterLast('/').removeSuffix(".ts").toDouble() + 10
        assertTrue("live from ${elapsedOf(liveSeqs.first())}, recording ended at $recordingEnd", elapsedOf(liveSeqs.first()) + 2 > recordingEnd)
        assertEquals(edge(15), liveSeqs.last())
    }

    @Test
    fun proxyIsOnlyUsedWhileEverySessionHasAnAd() {
        val polls = polls("midroll-2adpod-2026-12-03")
        val recording = Recording(polls)
        val world = StandbyWorld(recording)
        val proxyLoads = java.util.concurrent.atomic.AtomicInteger()
        var now = 1_000_000L
        val blocker = ConsensusAdBlocker(
            fetchText = { url ->
                when {
                    url.endsWith("/master.m3u8") -> master(url.substringBeforeLast('/') + "/1080p60.m3u8")
                    url.startsWith("https://standby.example/proxy/") -> world.media("proxy")
                    else -> null
                }
            },
            loadStandbyMasterUrl = { _, _ -> null },
            settings = ConsensusAdBlocker.Settings(standbyTypes = emptyList(), spareTypes = emptyList()),
            clock = { now },
            loadProxyMasterUrl = { proxyLoads.incrementAndGet(); "https://standby.example/proxy/master.m3u8" },
        )
        blocker.onMultivariantPlaylist(master(PRIMARY_URL), "https://usher.example/master.m3u8")
        val checker = HlsChecker()
        for ((index, poll) in polls.withIndex()) {
            world.poll = index
            // Until the recorded ad shows up in the playlist, the proxy is never asked.
            if (index <= firstAdPoll(polls)) assertEquals("refresh $index", 0, proxyLoads.get())
            checker.check(blocker.onMediaPlaylist(poll, PRIMARY_URL))
            Thread.sleep(20)
            now += 2000
        }
        assertEquals(1, proxyLoads.get())
        val played = checker.played.keys
        assertTrue(played.none { it in recording.adUris })
        assertTrue(played.any { it.contains("/proxy/seg/") })
    }

    @Test
    fun numberingCheckIsLogged() {
        for (name in fixtures) {
            val polls = polls(name)
            val recording = Recording(polls)
            assertNotNull(recording.elapsedAnchor)
            // A standby whose numbers mean the same moments lines up...
            val good = run(polls, StandbyWorld(recording))
            assertEquals("$name", true, good.blocker.alignmentForTest["popout-web"])
            assertTrue(good.log.any { it.contains("numbering check: popout-web lines up") })
            // ...and one whose numbers are a segment off is reported.
            val off = run(polls, StandbyWorld(recording, elapsedOffBy = 2.0))
            assertEquals("$name", false, off.blocker.alignmentForTest["popout-web"])
            assertTrue(off.log.filter { it.contains("numbering") }.toString(), off.log.any { it.contains("numbering check: popout-web is off by") })
        }
    }

    @Test
    fun prerollIsReplacedByTheStandby() {
        val polls = polls("preroll-stitched-ad-2026-11-08")
        val recording = Recording(polls)
        assertTrue(recording.seqOf.isEmpty())
        assertTrue(recording.adUris.size >= 5)
        // The recorded session is all ad: the standby (a copy of the broadcast at the same time) is played.
        val world = object {
            fun media(): String {
                val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:500\n#EXT-X-TWITCH-LIVE-SEQUENCE:500\n")
                for (seq in 500L..514L) sb.append("#EXT-X-PROGRAM-DATE-TIME:").append(IsoTime.format(1_794_164_990_000L + (seq - 500) * 2000)).append("\n#EXTINF:2.000,live\nhttps://standby.example/popout/seg/$seq.ts\n")
                return sb.toString()
            }
        }
        val blocker = ConsensusAdBlocker(
            fetchText = { url ->
                if (url.endsWith("/master.m3u8")) {
                    Thread.sleep(200) // a slow start
                    master(url.substringBeforeLast('/') + "/1080p60.m3u8")
                } else world.media()
            },
            loadStandbyMasterUrl = { playerType, _ -> "https://standby.example/$playerType/master.m3u8" },
            settings = ConsensusAdBlocker.Settings(standbyTypes = listOf("popout" to "web"), spareTypes = emptyList()),
        )
        blocker.onMultivariantPlaylist(master(PRIMARY_URL), "https://usher.example/master.m3u8")
        // No pause: the stream opens on the ad while the standby is still starting, and the first
        // playlist already comes from it.
        val checker = HlsChecker()
        for (poll in polls) {
            checker.check(blocker.onMediaPlaylist(poll, PRIMARY_URL))
            assertTrue(checker.played.isNotEmpty())
        }
        assertTrue(checker.played.keys.none { it in recording.adUris })
        assertEquals((500L..514L).map { "https://standby.example/popout/seg/$it.ts" }, checker.played.keys.toList())
    }

    @Test
    fun prerollWithoutStandbyGivesAnEmptyPlaylistNotTheAd() {
        val polls = polls("preroll-stitched-ad-2026-11-08")
        val recording = Recording(polls)
        val run = run(polls, world = null)
        assertTrue(run.checker.played.isEmpty())
        assertTrue(run.outputs.all { out -> recording.adUris.none { out.contains(it) } })
    }

    @Test
    fun liveNumbersSurviveTwitchDroppingTheTagAfterAnAd() {
        // In this recording Twitch stops tagging the live segment after the ad (refreshes 14-22).
        val polls = polls("midroll-fulltail-2026-12-02")
        val sequencer = LiveSequencer()
        val snapshots = polls.map { sequencer.number(TwitchPlaylist.parse(it, PRIMARY_URL), 0) }
        val firstAfterAd = snapshots[13].live.first { it.uri.endsWith("cada0.ts") }
        assertEquals(7072L, firstAfterAd.seq)
        for (index in 14..22) {
            val segment = snapshots[index].live.firstOrNull { it.uri.endsWith("cada0.ts") } ?: continue
            assertEquals("refresh $index", 7072L, segment.seq)
        }
        assertEquals(7073L, snapshots[23].live.first().seq)
        // A run after an ad with nothing to number it from stays unnumbered rather than guessed.
        val fresh = LiveSequencer().number(TwitchPlaylist.parse(polls[16], PRIMARY_URL), 0)
        assertTrue(fresh.live.isEmpty())
        assertTrue(fresh.hasAds)
    }

    @Test
    fun adSegmentsAreRecognised() {
        val polls = polls("midroll-2adpod-2026-12-03")
        val playlist = TwitchPlaylist.parse(polls[30], PRIMARY_URL)
        assertTrue(playlist.adMarker)
        val ads = playlist.segments.filter { it.isAd }
        assertEquals(20, ads.size)
        assertTrue(ads.all { it.title.startsWith("DCM|") || it.title.startsWith("Amazon|") })
        assertTrue(playlist.segments.filter { !it.isAd }.all { it.title == "live" })
        // Without the marker, titles still give the ads away.
        val unmarked = polls[30].lines().filter { !it.startsWith("#EXT-X-DATERANGE") }.joinToString("\n")
        assertEquals(20, TwitchPlaylist.parse(unmarked, PRIMARY_URL).segments.count { it.isAd })
        // A playlist with only client-side ad slots (twitch-maf-ad) and live segments has no ads.
        val maf = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:1\n" +
                "#EXT-X-DATERANGE:ID=\"maf-1\",CLASS=\"twitch-maf-ad\",START-DATE=\"2026-12-03T04:02:39.524Z\",PLANNED-DURATION=30,X-TTV-MAF-AD-PRIMARY-POD=\"6\"\n" +
                "#EXT-X-PROGRAM-DATE-TIME:2026-12-03T04:02:39.524Z\n#EXTINF:2.000,live\nseg1.ts\n"
        assertFalse(TwitchPlaylist.parse(maf, PRIMARY_URL).hasAds)
    }

    @Test
    fun timesRoundTrip() {
        val t = IsoTime.parse("2026-12-03T04:02:39.524Z")!!
        assertEquals(1_796_270_559_524L, t)
        assertEquals("2026-12-03T04:02:39.524Z", IsoTime.format(t))
        assertEquals(t, IsoTime.parse("2026-12-03T05:02:39.524+01:00"))
        assertEquals(t - 524, IsoTime.parse("2026-12-03T04:02:39Z"))
        assertEquals("1970-01-01T00:00:00.000Z", IsoTime.format(0))
        assertEquals("2024-02-29T23:59:59.999Z", IsoTime.format(IsoTime.parse("2024-02-29T23:59:59.999Z")!!))
        assertNull(IsoTime.parse("not a date"))
    }

    @Test
    fun matchingQualities() {
        val variants = StreamVariant.parse(
            "#EXTM3U\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=2560x1440,CODECS=\"hev1.1.6.L150.B0,mp4a.40.2\",VIDEO=\"1440p60\",FRAME-RATE=60.000\nhevc.m3u8\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS=\"avc1.64002A,mp4a.40.2\",VIDEO=\"1080p60\",FRAME-RATE=60.000\n1080p60.m3u8\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS=\"avc1.4D401F,mp4a.40.2\",VIDEO=\"720p30\",FRAME-RATE=30.000\n720p30.m3u8\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=160000,CODECS=\"mp4a.40.2\",VIDEO=\"audio_only\"\naudio.m3u8\n",
            "https://standby.example/x/master.m3u8",
        )
        fun target(name: String, resolution: String?, codecs: String, fps: String? = "60.000") =
            StreamVariant(name, 6_000_000, resolution, fps, codecs, "https://primary/$name.m3u8")
        assertEquals("1080p60", ConsensusAdBlocker.pickVariant(variants, target("1080p60", "1920x1080", "avc1.64002A"))!!.name)
        // An H.264 viewer is never switched to HEVC, even at the same resolution.
        assertEquals("1080p60", ConsensusAdBlocker.pickVariant(variants, target("chunked", "2560x1440", "avc1.64002A"))!!.name)
        assertEquals("audio_only", ConsensusAdBlocker.pickVariant(variants, target("audio_only", null, "mp4a.40.2", null))!!.name)
        assertNull(ConsensusAdBlocker.pickVariant(variants.filter { it.name != "audio_only" }, target("audio_only", null, "mp4a.40.2", null)))
        assertTrue(ConsensusAdBlocker.isSameQuality(variants[1], target("x", "1920x1080", "avc1", "60.000")))
        assertFalse(ConsensusAdBlocker.isSameQuality(variants[2], target("720p60", "1280x720", "avc1", "60.000")))
    }

    companion object {
        private const val PRIMARY_URL = "https://video-weaver.example.hls.ttvnw.net/v1/playlist/primary.m3u8"
    }
}

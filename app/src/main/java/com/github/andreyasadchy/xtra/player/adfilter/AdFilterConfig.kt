package com.github.andreyasadchy.xtra.player.adfilter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The ad filter's tunable values. Twitch changes how it serves ads every few weeks, so these can be
 * updated from a JSON file (by default `adfilter-config.json` in the app's GitHub repository)
 * without a new release; see [parse]. Anything missing or invalid in the file keeps its default.
 *
 * @param adSignifiers text whose presence in a media playlist marks an ad break
 * @param adTitlePattern regex for the #EXTINF title of an ad segment when no marker is present
 * @param backupTypes player types tried for an ad-free copy, in order (player type, platform)
 * @param prerollTypes extra player types tried first on pre-rolls only
 * @param wholeBreakTypes player types whose ad-laden sessions are kept for the whole break
 * @param startTypes player types tried in order when a stream starts (platform, player type)
 * @param sessionHoldMs how long another ad-laden backup session is kept before a new token
 * @param searchBudgetMs how long a playlist refresh waits for the backup search
 * @param minLiveTail live segments needed after the ads for a playlist to be played
 * @param archiveFill whether ad breaks without a backup are filled from the live archive (VOD)
 * @param archiveSegments how many of the archive's newest segments are offered per refresh
 * @param cushionMs how much further behind live the player stays when "Smoother ad breaks" is on
 * @param gqlHashes new Twitch GraphQL query hashes by operation name, for when Twitch changes a
 * query the app uses (see [GqlHashes]); empty = the hashes built into the app
 * @param consensusStandbyTypes consensus method: (player type, platform) of the signed-out
 * standby sessions kept from the start
 * @param consensusSpareTypes consensus method: sessions added one at a time while every session
 * has an ad
 * @param consensusFetchBudgetMs consensus method: how long a refresh waits for the standby playlists
 * @param consensusMaxWaitMs consensus method: how long to wait for a session that's behind before
 * leaving a segment out
 */
data class AdFilterConfig(
    val adSignifiers: List<String> = listOf("stitched"),
    val adTitlePattern: String = "^[A-Za-z][\\w.-]*\\|",
    val backupTypes: List<Pair<String, String>> = listOf(
        "embed" to "web",
        "popout" to "web",
        "mobile_web" to "web",
        "autoplay" to "android",
        "picture-by-picture" to "web",
    ),
    val prerollTypes: List<Pair<String, String>> = listOf("site" to "ps4"),
    val wholeBreakTypes: Set<String> = setOf("autoplay", "picture-by-picture"),
    val startTypes: List<Pair<String, String>> = listOf("web" to "popout", "ps4" to "site", "web" to "embed"),
    val sessionHoldMs: Long = 60_000L,
    val searchBudgetMs: Long = 2_000L,
    val minLiveTail: Int = 2,
    val archiveFill: Boolean = true,
    val archiveSegments: Int = 6,
    val cushionMs: Long = 8_000L,
    val gqlHashes: Map<String, String> = emptyMap(),
    val consensusStandbyTypes: List<Pair<String, String>> = listOf("embed" to "web", "site" to "ps4"),
    val consensusSpareTypes: List<Pair<String, String>> = listOf("popout" to "web", "mobile_web" to "web", "autoplay" to "android"),
    val consensusFetchBudgetMs: Long = 1_500L,
    val consensusMaxWaitMs: Long = 8_000L,
) {
    /** [adTitlePattern] compiled; the default pattern if it doesn't compile. */
    val adTitleRegex: Regex = try {
        Regex(adTitlePattern)
    } catch (e: Exception) {
        Regex(DEFAULT_TITLE_PATTERN)
    }

    companion object {
        private const val DEFAULT_TITLE_PATTERN = "^[A-Za-z][\\w.-]*\\|"
        private val HASH = Regex("^[0-9a-f]{64}$")

        /** At most this many standby (and spare) sessions from the settings file. */
        private const val MAX_SESSIONS = 4

        val DEFAULT = AdFilterConfig()

        /**
         * Reads a config file. Unknown keys are ignored, and a key with a missing, wrong-type or
         * out-of-range value keeps its default, so a broken file can't break ad blocking.
         * Returns null if the text isn't a JSON object at all.
         *
         * ```
         * {
         *   "adSignifiers": ["stitched"],
         *   "adTitlePattern": "^[A-Za-z][\\w.-]*\\|",
         *   "backupTypes": [["embed", "web"], ["autoplay", "android"]],
         *   "prerollTypes": [["site", "ps4"]],
         *   "wholeBreakTypes": ["autoplay"],
         *   "startTypes": [["web", "popout"]],
         *   "sessionHoldMs": 60000, "searchBudgetMs": 2000, "minLiveTail": 2,
         *   "archiveFill": true, "archiveSegments": 6, "cushionMs": 8000,
         *   "gqlHashes": { "PlaybackAccessToken": "<64 hex characters>" },
         *   "consensusStandbyTypes": [["embed", "web"], ["site", "ps4"]],
         *   "consensusSpareTypes": [["popout", "web"], ["mobile_web", "web"], ["autoplay", "android"]],
         *   "consensusFetchBudgetMs": 1500, "consensusMaxWaitMs": 8000
         * }
         * ```
         */
        fun parse(text: String): AdFilterConfig? {
            val root = try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: return null
            val d = DEFAULT
            return AdFilterConfig(
                adSignifiers = strings(root["adSignifiers"])?.filter { it.length >= 3 }?.takeIf { it.isNotEmpty() } ?: d.adSignifiers,
                adTitlePattern = (root["adTitlePattern"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?.takeIf { pattern -> runCatching { Regex(pattern) }.isSuccess && !Regex(pattern).containsMatchIn("live") }
                    ?: d.adTitlePattern,
                backupTypes = pairs(root["backupTypes"])?.takeIf { it.isNotEmpty() } ?: d.backupTypes,
                prerollTypes = pairs(root["prerollTypes"]) ?: d.prerollTypes,
                wholeBreakTypes = strings(root["wholeBreakTypes"])?.toSet() ?: d.wholeBreakTypes,
                startTypes = pairs(root["startTypes"])?.takeIf { it.isNotEmpty() } ?: d.startTypes,
                sessionHoldMs = long(root["sessionHoldMs"])?.takeIf { it in 5_000L..600_000L } ?: d.sessionHoldMs,
                searchBudgetMs = long(root["searchBudgetMs"])?.takeIf { it in 200L..10_000L } ?: d.searchBudgetMs,
                minLiveTail = long(root["minLiveTail"])?.takeIf { it in 1L..10L }?.toInt() ?: d.minLiveTail,
                archiveFill = (root["archiveFill"] as? JsonPrimitive)?.booleanOrNull ?: d.archiveFill,
                archiveSegments = long(root["archiveSegments"])?.takeIf { it in 1L..30L }?.toInt() ?: d.archiveSegments,
                cushionMs = long(root["cushionMs"])?.takeIf { it in 2_000L..30_000L } ?: d.cushionMs,
                gqlHashes = (root["gqlHashes"] as? JsonObject)?.mapNotNull { (operation, value) ->
                    (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase()
                        ?.takeIf { operation.isNotBlank() && HASH.matches(it) }?.let { operation to it }
                }?.toMap() ?: d.gqlHashes,
                consensusStandbyTypes = pairs(root["consensusStandbyTypes"])?.takeIf { it.isNotEmpty() }?.take(MAX_SESSIONS) ?: d.consensusStandbyTypes,
                consensusSpareTypes = pairs(root["consensusSpareTypes"])?.take(MAX_SESSIONS) ?: d.consensusSpareTypes,
                consensusFetchBudgetMs = long(root["consensusFetchBudgetMs"])?.takeIf { it in 200L..5_000L } ?: d.consensusFetchBudgetMs,
                consensusMaxWaitMs = long(root["consensusMaxWaitMs"])?.takeIf { it in 1_000L..30_000L } ?: d.consensusMaxWaitMs,
            )
        }

        private fun long(element: Any?): Long? = (element as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

        private fun strings(element: Any?): List<String>? {
            val array = element as? JsonArray ?: return null
            return array.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf { s -> s.isNotEmpty() } }
        }

        private fun pairs(element: Any?): List<Pair<String, String>>? {
            val array = element as? JsonArray ?: return null
            return array.mapNotNull { entry ->
                val pair = strings(entry)?.takeIf { it.size == 2 } ?: return@mapNotNull null
                pair[0] to pair[1]
            }
        }
    }
}

package com.github.andreyasadchy.xtra.player.adblock

import com.github.andreyasadchy.xtra.player.adfilter.AdFilterConfig
import com.github.andreyasadchy.xtra.player.adfilter.PlaylistFilter
import com.github.andreyasadchy.xtra.player.adfilter.TwitchAdFilter
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** The ad blocking methods a user can choose in Settings › Playback › Ad blocking method. */
enum class AdBlockMethod(val prefValue: String) {
    /** Each moment from whichever session has no ad ([ConsensusAdBlocker]). The default. */
    COMBINED("consensus"),

    /** Switch to an ad-free copy during a break ([TwitchAdFilter]). */
    CLASSIC("classic");

    companion object {
        /** The method for a saved setting; anything unknown or missing is [COMBINED]. */
        fun fromPref(value: String?): AdBlockMethod = entries.find { it.prefValue == value } ?: COMBINED
    }
}

/**
 * What an ad blocker needs from the player. The player supplies these and [AdBlockers.create]
 * builds the method the user picked, so the player never depends on either method's details.
 *
 * Every function is called on the player's loader threads and may block.
 */
class AdBlockerHost(
    /** Makes the HTTP requests for playlists; a call timeout is added per method. */
    val httpClient: OkHttpClient,
    /** This stream's multivariant playlist URL for a player type and platform, from a signed-out access token; null on failure. */
    val loadSignedOutMasterUrl: (playerType: String, platform: String) -> String?,
    /** Same, with the app's own access token request; null on failure. */
    val loadMasterUrl: (playerType: String, platform: String) -> String?,
    /** The multivariant playlist URL of this broadcast's live recording, or null if there is none. */
    val loadArchiveMasterUrl: () -> String?,
    /** Called when an ad break starts (true) or ends (false). */
    val onAdBreak: (Boolean) -> Unit,
    /** Receives one line per ad blocking event. */
    val log: (String) -> Unit,
)

/** User settings that change how ads are blocked. */
data class AdBlockerOptions(
    val method: AdBlockMethod,
    /** Fill breaks nothing else covers from the broadcast's live recording. */
    val archiveFill: Boolean,
    /** The ad break proxy's playlist address, with `$channel` for the channel's login; null if none is set. */
    val proxyTemplate: String?,
)

object AdBlockers {

    private const val COMBINED_TIMEOUT_SECONDS = 6L
    private const val CLASSIC_TIMEOUT_SECONDS = 8L

    /** The ad blocker for one live stream of [channelLogin]. */
    fun create(channelLogin: String, options: AdBlockerOptions, config: AdFilterConfig, host: AdBlockerHost): PlaylistFilter {
        val proxyUrl = proxyUrl(options.proxyTemplate, channelLogin)
        return when (options.method) {
            AdBlockMethod.COMBINED -> {
                host.log("stream started: $channelLogin (consensus ad blocking)")
                ConsensusAdBlocker(
                    fetchText = fetcher(host.httpClient, COMBINED_TIMEOUT_SECONDS),
                    loadStandbyMasterUrl = { playerType, platform ->
                        host.loadSignedOutMasterUrl(playerType, platform) ?: host.loadMasterUrl(playerType, platform)
                    },
                    onAdBreak = host.onAdBreak,
                    settings = ConsensusAdBlocker.Settings(
                        standbyTypes = config.consensusStandbyTypes,
                        spareTypes = config.consensusSpareTypes,
                        fetchBudgetMs = config.consensusFetchBudgetMs,
                        maxWaitMs = config.consensusMaxWaitMs,
                        extraSignifiers = config.adSignifiers,
                    ),
                    log = host.log,
                    loadArchiveMasterUrl = if (options.archiveFill) host.loadArchiveMasterUrl else null,
                    // Only while every session has an ad
                    loadProxyMasterUrl = proxyUrl?.let { url -> { url } },
                )
            }
            AdBlockMethod.CLASSIC -> {
                host.log("stream started: $channelLogin")
                TwitchAdFilter(
                    fetchText = fetcher(host.httpClient, CLASSIC_TIMEOUT_SECONDS),
                    loadBackupMasterUrl = { platform, playerType -> host.loadMasterUrl(playerType, platform) },
                    onAdBreak = host.onAdBreak,
                    config = if (options.archiveFill) config else config.copy(archiveFill = false),
                    loadArchiveMasterUrl = host.loadArchiveMasterUrl,
                    log = host.log,
                    // Only during ad breaks with nothing ad-free
                    loadProxyMasterUrl = { proxyUrl },
                )
            }
        }
    }

    /** The proxy's address for this channel, or null if no proxy (or no web address) is set. */
    fun proxyUrl(template: String?, channelLogin: String): String? {
        return template?.trim()?.takeIf { it.startsWith("http") }?.replace("\$channel", channelLogin.lowercase())
    }

    /** Loads a URL's text, or null on any failure. */
    private fun fetcher(client: OkHttpClient, timeoutSeconds: Long): (String) -> String? {
        val timed = client.newBuilder().callTimeout(timeoutSeconds, TimeUnit.SECONDS).build()
        return { url ->
            try {
                timed.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (response.isSuccessful) response.body.string() else null
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}

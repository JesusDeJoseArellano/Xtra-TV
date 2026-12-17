package com.github.andreyasadchy.xtra.ui.player

import android.content.Context
import android.os.SystemClock
import com.github.andreyasadchy.xtra.XtraModule
import com.github.andreyasadchy.xtra.model.drops.TwitchDrops
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.prefs
import com.github.andreyasadchy.xtra.util.tokenPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Xtra TV: earns Twitch Drops while a live stream with drops is playing.
 *
 * The ad blocker may play a copy of the stream that isn't tied to the account (or another
 * player type), which Twitch may not count. So every [WATCH_INTERVAL_MS], while the stream is
 * actually playing, this does what TwitchDropsMiner does to count as watching: it asks Twitch
 * for the stream as the logged in user (web, "site" player), loads its lowest quality playlist
 * and checks (HEAD) its newest video segments. Every [CLAIM_INTERVAL_MS] it claims drops that
 * are finished. Nothing happens without a login, for streams without drops, or with the
 * "Earn drops" setting off.
 *
 * @param isWatching whether this channel's live stream is playing right now (called on the main thread)
 * @param onClaimed called on the main thread with the rewards of each drop claimed
 */
class DropsWatcher(
    private val context: Context,
    private val xtraModule: XtraModule,
    private val scope: CoroutineScope,
    private val isWatching: (channelLogin: String) -> Boolean,
    private val onClaimed: (rewards: String) -> Unit,
) {

    private var job: Job? = null
    private var watchedChannelId: String? = null

    /** channel ID to (has drops, checked at) */
    private val dropsCache = HashMap<String, Pair<Boolean, Long>>()
    private var streamUrl: String? = null

    private val client by lazy {
        xtraModule.okHttpClient.value.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
    }

    private fun gqlHeaders() = TwitchApiHelper.getGQLHeaders(context, true)

    fun isLoggedIn() = !gqlHeaders()[C.HEADER_TOKEN].isNullOrBlank()

    fun isEnabled() = context.prefs().getBoolean(C.PLAYER_EARN_DROPS, true) && isLoggedIn()

    /** Whether ad blocking should be off for this channel ("Show ads on streams with drops"). */
    suspend fun showAdsForDrops(channelId: String): Boolean {
        if (!isEnabled() || !context.prefs().getBoolean(C.PLAYER_DROPS_SHOW_ADS, false)) return false
        // Don't hold up the stream start for long if Twitch is slow
        return withTimeoutOrNull(START_CHECK_TIMEOUT_MS) { hasDrops(channelId) } == true
    }

    /** Whether watching this channel now earns drops (checked at most every [DROPS_CHECK_INTERVAL_MS]). */
    suspend fun hasDrops(channelId: String): Boolean {
        dropsCache[channelId]?.let { (hasDrops, time) ->
            if (SystemClock.elapsedRealtime() - time < DROPS_CHECK_INTERVAL_MS) return hasDrops
        }
        val count = try {
            TwitchDrops.parseAvailableCampaignCount(
                xtraModule.graphQLRepository.loadAvailableDrops(networkLibrary(), gqlHeaders(), channelId)
            )
        } catch (e: Exception) {
            null
        } ?: return false // unknown: check again next time
        val hasDrops = count > 0
        dropsCache[channelId] = hasDrops to SystemClock.elapsedRealtime()
        return hasDrops
    }

    /** Starts earning drops for this stream (if it has any); replaces the stream watched before. */
    fun start(channelId: String, channelLogin: String) {
        if (watchedChannelId == channelId && job?.isActive == true) return
        stop()
        if (!isEnabled()) return
        watchedChannelId = channelId
        job = scope.launch {
            var lastClaimCheck = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(WATCH_INTERVAL_MS)
                if (!isWatching(channelLogin) || !isEnabled() || !hasDrops(channelId)) continue
                val counted = withContext(Dispatchers.IO) { sendWatch(channelLogin) }
                if (!counted) {
                    streamUrl = null // get a new access token next time
                }
                if (SystemClock.elapsedRealtime() - lastClaimCheck >= CLAIM_INTERVAL_MS) {
                    lastClaimCheck = SystemClock.elapsedRealtime()
                    claimFinishedDrops().forEach { onClaimed(it) }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        watchedChannelId = null
        streamUrl = null
    }

    private fun networkLibrary() = context.prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)

    private fun fetch(url: String): Pair<Int, String?> {
        return client.newCall(Request.Builder().url(url).header("Connection", "close").build()).execute().use { response ->
            response.code to (if (response.isSuccessful) response.body.string() else null)
        }
    }

    /** One "watch": returns false if it didn't go through. Network calls; not on the main thread. */
    private suspend fun sendWatch(channelLogin: String): Boolean {
        return try {
            val mediaUrl = streamUrl ?: loadLowestQualityUrl(channelLogin)?.also { streamUrl = it } ?: return false
            val (code, playlist) = fetch(mediaUrl)
            if (code >= 400 || playlist == null) return false
            val segments = playlist.lineSequence().map { it.trim() }.filter { it.startsWith("http") }.toList()
            if (segments.isEmpty()) return false
            // A HEAD request for each segment counts as watching, without downloading the video
            segments.all { segment ->
                client.newCall(Request.Builder().url(segment).head().build()).execute().use { it.code == 200 }
            }
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun loadLowestQualityUrl(channelLogin: String): String? {
        val masterUrl = xtraModule.playerRepository.loadStreamPlaylistUrl(
            networkLibrary = networkLibrary(),
            gqlHeaders = gqlHeaders(),
            channelLogin = channelLogin,
            platform = "web",
            playerType = "site",
            supportedCodecs = context.prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
            enableIntegrity = false
        )
        val (code, master) = fetch(masterUrl)
        if (code >= 400 || master == null) return null
        return master.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("http") }
    }

    /** Claims every finished drop; returns their rewards. */
    private suspend fun claimFinishedDrops(): List<String> = withContext(Dispatchers.IO) {
        try {
            val campaigns = TwitchDrops.parseInventory(
                xtraModule.graphQLRepository.loadDropsInventory(networkLibrary(), gqlHeaders())
            ) ?: return@withContext emptyList()
            val userId = context.tokenPrefs().getString(C.USER_ID, null)
            campaigns.flatMap { campaign ->
                campaign.drops.filter { it.claimable }.mapNotNull { drop ->
                    val claimId = TwitchDrops.claimId(drop, campaign, userId) ?: return@mapNotNull null
                    val claimed = try {
                        TwitchDrops.isClaimSuccessful(
                            xtraModule.graphQLRepository.claimDropRewards(networkLibrary(), gqlHeaders(), claimId)
                        )
                    } catch (e: Exception) {
                        false
                    }
                    if (claimed) drop.rewards.ifBlank { drop.name } else null
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val WATCH_INTERVAL_MS = 20_000L
        private const val CLAIM_INTERVAL_MS = 5 * 60_000L
        private const val DROPS_CHECK_INTERVAL_MS = 15 * 60_000L
        private const val START_CHECK_TIMEOUT_MS = 3_000L
    }
}

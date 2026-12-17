package com.github.andreyasadchy.xtra.ui.player

import android.content.Context
import com.github.andreyasadchy.xtra.XtraModule
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.prefs
import com.github.andreyasadchy.xtra.util.tokenPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Xtra TV: collects channel points while a live stream is playing, without needing chat.
 *
 * Xtra's own collection runs in chat and needs a website login token, which the TV code login
 * doesn't create, so on a TV it never ran. While the stream plays, once a minute this:
 * - sends Twitch's "minute-watched" event, which earns the regular watch time points, and
 * - checks for the bonus chest and claims it.
 * Uses the "Collect points" setting (chat settings, on by default) and needs a login.
 *
 * @param isWatching whether this channel's live stream is playing right now (called on the main thread)
 * @param streamId the current broadcast's ID, once known
 * @param onClaimed called on the main thread after a bonus chest is claimed
 */
class PointsWatcher(
    private val context: Context,
    private val xtraModule: XtraModule,
    private val scope: CoroutineScope,
    private val isWatching: (channelLogin: String) -> Boolean,
    private val streamId: () -> String?,
    private val onClaimed: () -> Unit,
) {

    private var job: Job? = null
    private var watchedChannelId: String? = null

    private fun gqlHeaders() = TwitchApiHelper.getGQLHeaders(context, true)

    private fun isEnabled() = context.prefs().getBoolean(C.CHAT_POINTS_COLLECT, true) &&
            !gqlHeaders()[C.HEADER_TOKEN].isNullOrBlank()

    /** Starts collecting for this channel; replaces the channel collected for before. */
    fun start(channelId: String, channelLogin: String) {
        if (watchedChannelId == channelId && job?.isActive == true) return
        stop()
        if (!isEnabled()) return
        watchedChannelId = channelId
        job = scope.launch {
            while (isActive) {
                delay(INTERVAL_MS)
                if (!isWatching(channelLogin) || !isEnabled()) continue
                sendMinuteWatched(channelId, channelLogin)
                claimBonus(channelId, channelLogin)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        watchedChannelId = null
    }

    private fun networkLibrary() = context.prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)

    private suspend fun sendMinuteWatched(channelId: String, channelLogin: String) {
        val userId = context.tokenPrefs().getString(C.USER_ID, null)
        val streamId = streamId()
        if (userId.isNullOrBlank() || streamId.isNullOrBlank()) return
        try {
            xtraModule.playerRepository.sendMinuteWatched(networkLibrary(), userId, streamId, channelId, channelLogin)
        } catch (e: Exception) {

        }
    }

    private suspend fun claimBonus(channelId: String, channelLogin: String) {
        try {
            val headers = gqlHeaders()
            val claimId = xtraModule.graphQLRepository.loadChannelPointsContext(networkLibrary(), headers, channelLogin)
                .data?.community?.channel?.self?.communityPoints?.availableClaim?.id ?: return
            val response = xtraModule.graphQLRepository.loadClaimPoints(networkLibrary(), headers, channelId, claimId)
            if (response.errors.isNullOrEmpty()) {
                onClaimed()
            }
        } catch (e: Exception) {

        }
    }

    companion object {
        private const val INTERVAL_MS = 60_000L
    }
}

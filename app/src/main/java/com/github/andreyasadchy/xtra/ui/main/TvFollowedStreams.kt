package com.github.andreyasadchy.xtra.ui.main

import android.content.Context
import androidx.paging.PagingSource
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.model.ui.Stream
import com.github.andreyasadchy.xtra.repository.datasource.FollowedStreamsDataSource
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.prefs
import com.github.andreyasadchy.xtra.util.tokenPrefs

/**
 * Live followed channels, the same list as Following > Live (local and account follows,
 * sorted by viewers). Used by remote channel up/down and the Android TV home screen row.
 */
object TvFollowedStreams {

    /** The live followed channels, or null if they couldn't be loaded (no network, Twitch error). */
    suspend fun load(context: Context): List<Stream>? {
        val appContext = context.applicationContext
        val xtraModule = (appContext as XtraApp).xtraModule
        val dataSource = FollowedStreamsDataSource(
            userId = appContext.tokenPrefs().getString(C.USER_ID, null),
            localChannelFollowsRepository = xtraModule.localChannelFollowsRepository,
            gqlHeaders = TwitchApiHelper.getGQLHeaders(appContext, true),
            graphQLRepository = xtraModule.graphQLRepository,
            helixHeaders = TwitchApiHelper.getHelixHeaders(appContext),
            helixRepository = xtraModule.helixRepository,
            enableIntegrity = appContext.prefs().getBoolean(C.ENABLE_INTEGRITY, false),
            networkLibrary = appContext.prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
        )
        return try {
            val result = dataSource.load(PagingSource.LoadParams.Refresh(null, 100, false))
            (result as? PagingSource.LoadResult.Page)?.data?.filter { !it.channelId.isNullOrBlank() }
        } catch (e: Exception) {
            null
        }
    }
}

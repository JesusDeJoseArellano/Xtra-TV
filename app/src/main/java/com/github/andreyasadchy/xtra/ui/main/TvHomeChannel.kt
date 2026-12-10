package com.github.andreyasadchy.xtra.ui.main

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import androidx.tvprovider.media.tv.PreviewChannel
import androidx.tvprovider.media.tv.PreviewChannelHelper
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.model.ui.Stream
import com.github.andreyasadchy.xtra.util.isTv
import com.github.andreyasadchy.xtra.util.prefs
import java.util.concurrent.TimeUnit

/**
 * Android TV home screen row with the followed channels that are live.
 * Shown by the Android TV launcher (Android 8.0+). Refreshed every 15 minutes and on app start.
 */
object TvHomeChannel {

    private const val WORK_PERIODIC = "tv_home_channel"
    private const val WORK_NOW = "tv_home_channel_now"
    private const val KEY_CHANNEL_ID = "tv_home_channel_id"
    private const val KEY_PROGRAM_IDS = "tv_home_channel_program_ids"
    private const val MAX_PROGRAMS = 20

    fun schedule(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val workManager = WorkManager.getInstance(context)
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            workManager.enqueueUniquePeriodicWork(
                WORK_PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<TvHomeChannelWorker>(15, TimeUnit.MINUTES).setConstraints(constraints).build()
            )
            workManager.enqueueUniqueWork(
                WORK_NOW,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<TvHomeChannelWorker>().setConstraints(constraints).build()
            )
        } catch (e: Exception) {

        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun update(context: Context) {
        val helper = PreviewChannelHelper(context)
        val prefs = context.prefs()
        var channelId = prefs.getLong(KEY_CHANNEL_ID, -1L)
        if (channelId != -1L && (try { helper.getPreviewChannel(channelId) } catch (e: Exception) { null }) == null) {
            channelId = -1L
        }
        if (channelId == -1L) {
            val logo = ContextCompat.getDrawable(context, R.mipmap.ic_launcher)?.toBitmap(160, 160)
            val channel = PreviewChannel.Builder()
                .setDisplayName(context.getString(R.string.tv_home_channel_name))
                .setAppLinkIntentUri(Intent(context, MainActivity::class.java).toUri(Intent.URI_INTENT_SCHEME).toUri())
                .apply { if (logo != null) setLogo(logo) }
                .build()
            channelId = helper.publishDefaultChannel(channel)
            if (channelId == -1L) return
            prefs.edit { putLong(KEY_CHANNEL_ID, channelId) }
        }
        // If the list can't be loaded right now, keep the row as it is rather than emptying it
        val streams = TvFollowedStreams.load(context)?.take(MAX_PROGRAMS) ?: return
        prefs.getString(KEY_PROGRAM_IDS, null)?.split(',')?.mapNotNull { it.toLongOrNull() }?.forEach {
            try {
                helper.deletePreviewProgram(it)
            } catch (e: Exception) {

            }
        }
        // Thumbnails change while live: a new URL every refresh makes the launcher reload them
        val refreshTag = System.currentTimeMillis() / 60000
        val programIds = streams.mapNotNull { stream ->
            try {
                helper.publishPreviewProgram(buildProgram(context, channelId, stream, refreshTag)).takeIf { it != -1L }
            } catch (e: Exception) {
                null
            }
        }
        prefs.edit { putString(KEY_PROGRAM_IDS, programIds.joinToString(",")) }
    }

    // The builder setters are public API inherited from tvprovider's internal base classes,
    // which lint wrongly reports as restricted
    @SuppressLint("RestrictedApi")
    private fun buildProgram(context: Context, channelId: Long, stream: Stream, refreshTag: Long): PreviewProgram {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.INTENT_TV_HOME_STREAM
            putExtra(MainActivity.KEY_TV_STREAM_ID, stream.id)
            putExtra(MainActivity.KEY_TV_CHANNEL_ID, stream.channelId)
            putExtra(MainActivity.KEY_TV_CHANNEL_LOGIN, stream.channelLogin)
            putExtra(MainActivity.KEY_TV_CHANNEL_NAME, stream.channelName)
            putExtra(MainActivity.KEY_TV_CHANNEL_IMAGE, stream.channelImageURL)
            putExtra(MainActivity.KEY_TV_GAME_ID, stream.gameId)
            putExtra(MainActivity.KEY_TV_GAME_SLUG, stream.gameSlug)
            putExtra(MainActivity.KEY_TV_GAME_NAME, stream.gameName)
            putExtra(MainActivity.KEY_TV_TITLE, stream.title)
        }
        return PreviewProgram.Builder()
            .setChannelId(channelId)
            .setType(TvContractCompat.PreviewPrograms.TYPE_CLIP)
            .setLive(true)
            .setTitle(stream.channelName ?: stream.channelLogin)
            .setDescription(listOfNotNull(stream.gameName, stream.title).joinToString(" • "))
            .setPosterArtUri("${stream.thumbnail}?t=$refreshTag".toUri())
            .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
            .setIntentUri(intent.toUri(Intent.URI_INTENT_SCHEME).toUri())
            .setInternalProviderId(stream.channelId)
            .build()
    }
}

class TvHomeChannelWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && applicationContext.isTv()) {
            try {
                TvHomeChannel.update(applicationContext)
            } catch (e: Exception) {

            }
        }
        return Result.success()
    }
}

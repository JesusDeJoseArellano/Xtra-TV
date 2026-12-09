package com.github.andreyasadchy.xtra.ui.player

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.audiofx.DynamicsProcessing
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.ParsingLoadable
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.model.VideoPosition
import com.github.andreyasadchy.xtra.model.VideoQuality
import com.github.andreyasadchy.xtra.model.ui.Video
import com.github.andreyasadchy.xtra.graphql.type.BroadcastType
import com.github.andreyasadchy.xtra.graphql.type.VideoSort
import com.github.andreyasadchy.xtra.player.adfilter.AdFilterConfigStore
import com.github.andreyasadchy.xtra.player.adfilter.AdFilterDataSource
import com.github.andreyasadchy.xtra.player.adfilter.AdFilterLog
import com.github.andreyasadchy.xtra.player.adfilter.PlaylistFilter
import com.github.andreyasadchy.xtra.player.adblock.ConsensusAdBlocker
import com.github.andreyasadchy.xtra.player.adblock.TwitchPlaylist
import com.github.andreyasadchy.xtra.player.adfilter.PlaylistStitcher
import com.github.andreyasadchy.xtra.player.adfilter.TwitchAdFilter
import com.github.andreyasadchy.xtra.player.lowlatency.CronetDataSource
import com.github.andreyasadchy.xtra.player.lowlatency.HlsPlaylistParser
import com.github.andreyasadchy.xtra.player.lowlatency.HttpEngineDataSource
import com.github.andreyasadchy.xtra.player.lowlatency.OkHttpDataSource
import com.github.andreyasadchy.xtra.ui.main.MainActivity
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.MediaButtonReceiver
import com.github.andreyasadchy.xtra.util.NetworkUtils
import com.github.andreyasadchy.xtra.util.NetworkUtils.executeAsync
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.prefs
import com.github.andreyasadchy.xtra.util.tokenPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.util.Timer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.schedule
import kotlin.concurrent.scheduleAtFixedRate
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

@OptIn(UnstableApi::class)
class ExoPlayerService : BasePlaybackService() {

    var player: ExoPlayer? = null
    private var session: MediaSession? = null
    private var notificationManager: NotificationManager? = null
    private var artworkUri: String? = null
    private var cachedBitmap: Bitmap? = null
    private var bitmapLoadJob: Job? = null
    private var showStreamNotificationSeekbar = true

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var sleepTimer: Timer? = null
    private var sleepTimerEndTime = 0L
    private var lastSavedPosition: Long? = null
    private var savePositionTimer: Timer? = null
    private var stopServiceTimer: Timer? = null


    private var backupQualities: List<String>? = null
    private var updateQualities = false
    private var ignorePlaylistUpdate = false
    private var created = false

    interface Listener {
        fun started()
        fun loaded()
        fun changePlayerMode()
        fun toast(resId: Int, duration: Int)
        fun toast(text: CharSequence, duration: Int)
        fun updateVideoInfo()
    }

    var serviceListener: Listener? = null

    override fun onCreate() {
        super.onCreate()
        xtraModule = (application as XtraApp).xtraModule
    }

    private fun create(restorePauseState: Boolean) {
        if (!created) {
            created = true
            showStreamNotificationSeekbar = prefs().getBoolean(C.PLAYER_SHOW_STREAM_NOTIFICATION_SEEKBAR, true)
            val playerListener = object : Player.Listener {
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    dynamicsProcessing?.let {
                        it.release()
                        dynamicsProcessing = null
                    }
                    if (prefs().getBoolean(C.PLAYER_AUDIO_COMPRESSOR, false)) {
                        reinitializeDynamicsProcessing(audioSessionId)
                    }
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    updatePlaybackState()
                    updateMetadata()
                }

                override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) {
                    updateMetadata()
                    updateNotification()
                }

                override fun onTracksChanged(tracks: Tracks) {
                    if (!tracks.isEmpty) {
                        if (!loaded) {
                            loaded = true
                            serviceListener?.loaded()
                            toggleSubtitles(prefs().getBoolean(C.PLAYER_SUBTITLES_ENABLED, false))
                        }
                        if (qualities?.find { it.name == VideoQuality.AUTO_QUALITY } != null && quality?.name != VideoQuality.AUDIO_ONLY_QUALITY) {
                            changeQuality(quality)
                        }
                    }
                }

                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    updatePlaybackState()
                    updateMetadata()
                    updateNotification()
                    if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED && !timeline.isEmpty && qualities?.find { it.name == VideoQuality.AUTO_QUALITY } != null) {
                        if (ignorePlaylistUpdate) {
                            ignorePlaylistUpdate = false
                        } else {
                            if (type == STREAM) {
                                updateQualities = quality?.name != VideoQuality.AUDIO_ONLY_QUALITY
                            }
                        }
                    }
                    if (qualities.isNullOrEmpty() || updateQualities) {
                        val playlist = (player?.currentManifest as? HlsManifest)?.multivariantPlaylist
                        val list = playlist?.variants?.mapNotNull { variant ->
                            val name = variant.stableVariantId?.takeIf { it.isNotBlank() }
                                ?: playlist.videos.find { it.groupId == variant.videoGroupId }?.name?.takeIf { it.isNotBlank() }
                            if (name != null) {
                                VideoQuality(name, variant.format.height, variant.format.frameRate, variant.format.bitrate, variant.format.codecs, variant.url.toString())
                            } else null
                        }
                        if (!list.isNullOrEmpty()) {
                            qualities = list
                                .sortedByDescending { it.bitrate }
                                .sortedByDescending { it.frameRate }
                                .sortedByDescending { it.resolution }
                                .toMutableList().apply {
                                    add(0, VideoQuality(VideoQuality.AUTO_QUALITY))
                                    find { it.name.equals("source", true) }?.let { source ->
                                        remove(source)
                                        add(1, VideoQuality(VideoQuality.SOURCE_QUALITY, source.resolution, source.frameRate, source.bitrate, source.codecs, source.url))
                                    }
                                    val audio = find { it.name?.startsWith("audio", true) == true }
                                    audio?.let { remove(it) }
                                    add(VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY, audio?.resolution, audio?.frameRate, audio?.bitrate, audio?.codecs, audio?.url))
                                    if (type == STREAM) {
                                        add(VideoQuality(VideoQuality.CHAT_ONLY_QUALITY))
                                    }
                                }
                            setDefaultQuality()
                            serviceListener?.changePlayerMode()
                            if (quality?.name == VideoQuality.AUDIO_ONLY_QUALITY) {
                                changeQuality(quality)
                            }
                        }
                        if (reason == Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE) {
                            updateQualities = false
                        }
                    }
                }

                override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                    updatePlaybackState()
                }

                override fun onPlayerError(error: PlaybackException) {
                    updatePlaybackState()
                    when (type) {
                        STREAM -> {
                            val httpError = error.cause as? HttpDataSource.InvalidResponseCodeException
                            val responseCode = httpError?.responseCode ?: 0
                            // Only a playlist that's gone means the stream ended. A missing video segment can
                            // be an expired one, or one of a backup stream or archive used during an ad break.
                            val playlistFailed = httpError?.dataSpec?.uri?.path?.endsWith(".m3u8") == true
                            AdFilterLog.log("player error ${error.errorCodeName}" +
                                    (if (responseCode != 0) " (HTTP $responseCode on ${httpError?.dataSpec?.uri?.host}${httpError?.dataSpec?.uri?.path?.substringAfterLast('/')?.let { "/…/$it" } ?: ""})" else "") +
                                    (error.cause?.let { ": ${it.javaClass.simpleName} ${it.message?.take(150) ?: ""}" } ?: ""))
                            val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                            val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                            val isNetworkAvailable = networkCapabilities != null
                                    && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                    && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                            if (isNetworkAvailable) {
                                when {
                                    responseCode == 404 && playlistFailed -> {
                                        serviceListener?.toast(R.string.stream_ended, Toast.LENGTH_LONG)
                                    }
                                    canRecoverQuickly() -> {
                                        // Most stream errors (fell behind the live window, a segment that expired or
                                        // failed, a playlist that stopped updating) are fixed by jumping back to live
                                        // on the same stream: about a second, with the same quality and ad blocking
                                        // state, instead of reloading everything. A second error soon after does that.
                                        AdFilterLog.log("recovering: jumping back to live")
                                        player?.let {
                                            it.seekToDefaultPosition()
                                            it.prepare()
                                        }
                                    }
                                    else -> {
                                        AdFilterLog.log("recovering: restarting the player")
                                        serviceListener?.toast(R.string.player_error, Toast.LENGTH_SHORT)
                                        lifecycleScope.launch {
                                            delay(1500.milliseconds)
                                            restartPlayer()
                                        }
                                    }
                                }
                            }
                        }
                        VIDEO -> {
                            val responseCode = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode ?: 0
                            val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                            val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                            val isNetworkAvailable = networkCapabilities != null
                                    && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                    && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                            if (isNetworkAvailable) {
                                when {
                                    !skipAccessToken && responseCode != 0 && videoAnimatedPreviewURL != null -> {
                                        skipAccessToken = true
                                        videoAnimatedPreviewURL?.let { preview ->
                                            val backupQualities = backupQualities
                                            val list = (backupQualities ?: TwitchApiHelper.defaultQualityList).map { quality ->
                                                val split = quality.split("p")
                                                val resolution = split.getOrNull(0)?.takeWhile { it.isDigit() }?.toIntOrNull()
                                                val frameRate = split.getOrNull(1)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 30
                                                val url = preview
                                                    .replace("storyboards", quality)
                                                    .replaceAfterLast(
                                                        "/",
                                                        if (videoType?.lowercase() == "highlight") {
                                                            "highlight-${preview.substringAfterLast("/").substringBefore("-")}.m3u8"
                                                        } else {
                                                            "index-dvr.m3u8"
                                                        }
                                                    )
                                                val name = if (quality == "chunked") {
                                                    "source"
                                                } else {
                                                    quality
                                                }
                                                VideoQuality(name, resolution, frameRate.toFloat(), url = url)
                                            }
                                            qualities = list
                                                .sortedByDescending { it.bitrate }
                                                .sortedByDescending { it.frameRate }
                                                .sortedByDescending { it.resolution }
                                                .toMutableList().apply {
                                                    find { it.name.equals("source", true) }?.let { source ->
                                                        remove(source)
                                                        add(0, VideoQuality(VideoQuality.SOURCE_QUALITY, source.resolution, source.frameRate, source.bitrate, source.codecs, source.url))
                                                    }
                                                    val audio = find { it.name?.startsWith("audio", true) == true }
                                                    audio?.let { remove(it) }
                                                    add(VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY, audio?.resolution, audio?.frameRate, audio?.bitrate, audio?.codecs, audio?.url))
                                                }
                                            if (backupQualities != null) {
                                                setDefaultQuality()
                                            } else {
                                                quality = qualities?.firstOrNull()
                                            }
                                            serviceListener?.changePlayerMode()
                                            val url = quality?.url
                                            if (url != null) {
                                                player?.let { player ->
                                                    val playbackPosition = player.currentPosition
                                                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                                        setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                                                    }.build()
                                                    val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
                                                    player.setMediaSource(
                                                        HlsMediaSource.Factory(
                                                            DefaultDataSource.Factory(
                                                                this@ExoPlayerService,
                                                                when {
                                                                    networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                                                        HttpEngineDataSource.Factory(xtraModule.httpEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                                                    }
                                                                    networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                                                        CronetDataSource.Factory(xtraModule.cronetEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                                                    }
                                                                    else -> {
                                                                        OkHttpDataSource.Factory(xtraModule.okHttpClient.value, null, null, null, null) { false }
                                                                    }
                                                                }
                                                            )
                                                        ).apply {
                                                            setPlaylistParserFactory(CustomHlsPlaylistParserFactory())
                                                        }.createMediaSource(
                                                            MediaItem.fromUri(url)
                                                        )
                                                    )
                                                    player.volume = prefs().getInt(C.PLAYER_VOLUME, 100) / 100f
                                                    player.setPlaybackSpeed(prefs().getFloat(C.PLAYER_SPEED, 1f))
                                                    player.prepare()
                                                    player.playWhenReady = true
                                                    player.seekTo(playbackPosition)
                                                }
                                            }
                                        }
                                    }
                                    responseCode == 403 -> {
                                        serviceListener?.toast(R.string.video_subscribers_only, Toast.LENGTH_LONG)
                                    }
                                    else -> {
                                        serviceListener?.toast(R.string.player_error, Toast.LENGTH_SHORT)
                                        lifecycleScope.launch {
                                            delay(1500.milliseconds)
                                            player?.prepare()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    updatePlaybackState()
                    updateNotification()
                }

                override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                    updatePlaybackState()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    updatePlaybackState()
                    updateNotification()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updatePlaybackState()
                    if (isPlaying) {
                        if (savePositionTimer == null && type != STREAM) {
                            savePositionTimer = Timer().apply {
                                scheduleAtFixedRate(30000, 30000) {
                                    Handler(Looper.getMainLooper()).post {
                                        updateSavedPosition()
                                    }
                                }
                            }
                        }
                        stopServiceTimer?.cancel()
                        stopServiceTimer = null
                    } else {
                        savePositionTimer?.cancel()
                        savePositionTimer = null
                        updateSavedPosition()
                        if (stopServiceTimer == null && serviceListener == null) {
                            stopServiceTimer = Timer().apply {
                                schedule(600000) {
                                    Handler(Looper.getMainLooper()).post {
                                        stopSelf()
                                    }
                                }
                            }
                        }
                    }
                }

                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    updatePlaybackState()
                }

                override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                    updatePlaybackState()
                }
            }
            val sessionCallback = object : MediaSession.Callback() {
                override fun onPrepare() {
                    player?.prepare()
                }

                override fun onPlay() {
                    togglePause()
                }

                override fun onPause() {
                    pause()
                }

                override fun onSkipToNext() {
                    seekForward()
                }

                override fun onSkipToPrevious() {
                    seekBack()
                }

                override fun onFastForward() {
                    seekForward()
                }

                override fun onRewind() {
                    seekBack()
                }

                override fun onStop() {
                    stop()
                }

                override fun onSeekTo(pos: Long) {
                    seekTo(pos)
                }

                override fun onSetPlaybackSpeed(speed: Float) {
                    player?.setPlaybackSpeed(speed)
                }

                override fun onCustomAction(action: String, extras: Bundle?) {
                    when (action) {
                        INTENT_REWIND -> seekBack()
                        INTENT_FAST_FORWARD -> seekForward()
                    }
                }

                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val eventHandled = super.onMediaButtonEvent(mediaButtonIntent)
                    return if (eventHandled) {
                        true
                    } else {
                        if (mediaButtonIntent.action == Intent.ACTION_MEDIA_BUTTON) {
                            val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                            } else {
                                @Suppress("DEPRECATION")
                                mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                            }
                            if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                                when (keyEvent.keyCode) {
                                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                                        seekBack()
                                        true
                                    }
                                    KeyEvent.KEYCODE_MEDIA_NEXT -> {
                                        seekForward()
                                        true
                                    }
                                    else -> false
                                }
                            } else false
                        } else false
                    }
                }
            }
            val player = ExoPlayer.Builder(this).apply {
                setLoadControl(
                    DefaultLoadControl.Builder().apply {
                        setBufferDurationsMs(
                            prefs().getString(C.PLAYER_BUFFER_MIN, "15000")?.toIntOrNull() ?: 15000,
                            prefs().getString(C.PLAYER_BUFFER_MAX, "50000")?.toIntOrNull() ?: 50000,
                            prefs().getString(C.PLAYER_BUFFER_PLAYBACK, "2000")?.toIntOrNull() ?: 2000,
                            prefs().getString(C.PLAYER_BUFFER_REBUFFER, "2000")?.toIntOrNull() ?: 2000
                        )
                    }.build()
                )
                setAudioAttributes(AudioAttributes.DEFAULT, prefs().getBoolean(C.PLAYER_AUDIO_FOCUS, false))
                setHandleAudioBecomingNoisy(prefs().getBoolean(C.PLAYER_HANDLE_AUDIO_BECOMING_NOISY, true))
                setSeekBackIncrementMs((prefs().getString(C.PLAYER_REWIND, "10")?.toLongOrNull() ?: 10) * 1000)
                setSeekForwardIncrementMs((prefs().getString(C.PLAYER_FORWARD, "10")?.toLongOrNull() ?: 10) * 1000)
            }.build()
            this.player = player
            player.addListener(playerListener)
            // Auto quality: always play the best quality allowed instead of dropping it on bandwidth estimates
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setForceHighestSupportedBitrate(prefs().getBoolean(C.PLAYER_FORCE_HIGHEST_QUALITY, true))
                .build()
            // Lower the quality if this TV can't decode the stream in time (see onDroppedFrames)
            qualityCap()?.let { (height, fps) ->
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setMaxVideoSize(Int.MAX_VALUE, height)
                    .setMaxVideoFrameRate(fps)
                    .build()
            }
            player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                override fun onDroppedVideoFrames(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                    onDroppedFrames(droppedFrames, elapsedMs)
                }
            })
            val session = MediaSession(this, "ExoPlayerService")
            this.session = session
            session.setCallback(sessionCallback)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    session.setMediaButtonBroadcastReceiver(ComponentName(this, MediaButtonReceiver::class.java))
                } catch (e: IllegalArgumentException) {
                    // https://github.com/androidx/media/issues/1730
                }
            } else {
                @Suppress("DEPRECATION")
                session.setMediaButtonReceiver(
                    PendingIntent.getBroadcast(this, 0, Intent(Intent.ACTION_MEDIA_BUTTON).setClass(this, MediaButtonReceiver::class.java), PendingIntent.FLAG_MUTABLE)
                )
            }
            session.isActive = true
            notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channelId = getString(R.string.notification_playback_channel_id)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager?.getNotificationChannel(channelId) == null) {
                notificationManager?.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        ContextCompat.getString(this, R.string.notification_playback_channel_title),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                            setShowBadge(false)
                        }
                    }
                )
            }
            start(restorePauseState)
        }
    }

    private fun start(restorePauseState: Boolean) {
        lifecycleScope.launch {
            restorePlaybackState()
            when (type) {
                STREAM -> {
                    started = true
                    serviceListener?.started()
                    if (!qualities.isNullOrEmpty()) {
                        if (quality?.name == VideoQuality.AUDIO_ONLY_QUALITY) {
                            serviceListener?.changePlayerMode()
                            player?.let { player ->
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                                }.build()
                            }
                        }
                    }
                    loadStream(restorePauseState)
                }
                VIDEO -> {
                    started = true
                    serviceListener?.started()
                    if (videoId != null) {
                        if (!qualities.isNullOrEmpty() && quality?.name == VideoQuality.AUDIO_ONLY_QUALITY) {
                            serviceListener?.changePlayerMode()
                            player?.let { player ->
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                                }.build()
                            }
                        }
                        loadVideo(restorePauseState)
                        if (title == null) {
                            updateVideoInfo()
                        }
                    } else {
                        qualities?.let { list ->
                            qualities = list
                                .sortedByDescending { it.bitrate }
                                .sortedByDescending { it.frameRate }
                                .sortedByDescending { it.resolution }
                                .toMutableList().apply {
                                    find { it.name.equals("source", true) }?.let { source ->
                                        remove(source)
                                        add(0, VideoQuality(VideoQuality.SOURCE_QUALITY, source.resolution, source.frameRate, source.bitrate, source.codecs, source.url))
                                    }
                                    val audio = find { it.name?.startsWith("audio", true) == true }
                                    audio?.let { remove(it) }
                                    add(VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY, audio?.resolution, audio?.frameRate, audio?.bitrate, audio?.codecs, audio?.url))
                                }
                            setDefaultQuality()
                            serviceListener?.changePlayerMode()
                            val url = quality?.url
                            if (url != null) {
                                player?.let { player ->
                                    if (quality?.name == VideoQuality.AUDIO_ONLY_QUALITY) {
                                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                            setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                                        }.build()
                                    }
                                    val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
                                    player.setMediaSource(
                                        HlsMediaSource.Factory(
                                            DefaultDataSource.Factory(
                                                this@ExoPlayerService,
                                                when {
                                                    networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                                        HttpEngineDataSource.Factory(xtraModule.httpEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                                    }
                                                    networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                                        CronetDataSource.Factory(xtraModule.cronetEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                                    }
                                                    else -> {
                                                        OkHttpDataSource.Factory(xtraModule.okHttpClient.value, null, null, null, null) { false }
                                                    }
                                                }
                                            )
                                        ).apply {
                                            setPlaylistParserFactory(CustomHlsPlaylistParserFactory())
                                        }.createMediaSource(
                                            MediaItem.fromUri(url)
                                        )
                                    )
                                    player.volume = prefs().getInt(C.PLAYER_VOLUME, 100) / 100f
                                    player.setPlaybackSpeed(prefs().getFloat(C.PLAYER_SPEED, 1f))
                                    player.prepare()
                                    player.playWhenReady = !restorePauseState || !paused
                                    player.seekTo(savedPosition ?: 0)
                                }
                            }
                        }
                    }
                }
                CLIP -> {
                    started = true
                    serviceListener?.started()
                    loadClip(restorePauseState)
                }
                OFFLINE_VIDEO -> {
                    offlineVideoId?.let { id ->
                        val video = xtraModule.offlineVideosRepository.getById(id)
                        if (video != null) {
                            val playbackPosition = if (prefs().getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
                                video.lastWatchPosition
                            } else {
                                null
                            } ?: savedPosition ?: 0
                            chatUrl = video.chatUrl
                            started = true
                            serviceListener?.started()
                            if (qualities.isNullOrEmpty()) {
                                qualities = listOf(
                                    VideoQuality(VideoQuality.SOURCE_QUALITY, url = video.url),
                                    VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY),
                                )
                                setDefaultQuality()
                            }
                            serviceListener?.changePlayerMode()
                            val url = quality?.url ?: qualities?.firstOrNull()?.url
                            if (url != null) {
                                player?.let { player ->
                                    if (quality?.name == VideoQuality.AUDIO_ONLY_QUALITY) {
                                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                            setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                                        }.build()
                                    }
                                    player.setMediaItem(MediaItem.fromUri(url))
                                    player.volume = prefs().getInt(C.PLAYER_VOLUME, 100) / 100f
                                    player.setPlaybackSpeed(prefs().getFloat(C.PLAYER_SPEED, 1f))
                                    player.prepare()
                                    player.playWhenReady = true
                                    player.seekTo(playbackPosition)
                                }
                            }
                        }
                    }
                }
                else -> stopSelf()
            }
        }
    }

    private suspend fun loadStream(restorePauseState: Boolean = false, restart: Boolean = false) {
        if (isAdFilterEnabled()) {
            prepareAdFilter()
        }
        channelLogin?.let { channelLogin ->
            if (restart || qualities.isNullOrEmpty()) {
                playlistUrl = if (isAdFilterEnabled()) {
                    getAdFreeStreamPlaylistUrl(channelLogin) ?: getStreamPlaylistUrl(channelLogin)
                } else {
                    takePrefetched(channelLogin)?.get(configuredStartType()) ?: getStreamPlaylistUrl(channelLogin)
                }
            }
            val url = playlistUrl
            if (url != null) {
                player?.let { player ->
                    val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
                    val adFilter = if (isAdFilterEnabled()) createAdFilter(channelLogin) else null
                    val cushionMs = if (adFilter != null && prefs().getBoolean(C.PLAYER_AD_FILTER_CUSHION, false)) {
                        smootherBreaksCushionMs(channelLogin, adFilter, url)
                    } else 0L
                    player.setMediaSource(
                        HlsMediaSource.Factory(
                            DefaultDataSource.Factory(
                                this@ExoPlayerService,
                                when {
                                    networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                        HttpEngineDataSource.Factory(xtraModule.httpEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                    }
                                    networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                        CronetDataSource.Factory(xtraModule.cronetEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                    }
                                    else -> {
                                        OkHttpDataSource.Factory(xtraModule.okHttpClient.value, null, null, null, null) { false }
                                    }
                                }
                            ).let { factory ->
                                adFilter?.let { AdFilterDataSource.Factory(factory, it, url) } ?: factory
                            }
                        ).apply {
                            setPlaylistParserFactory(CustomHlsPlaylistParserFactory())
                            setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(6))
                            if (adFilter != null) {
                                // When no ad-free backup is found, the ad segments are cut out and the
                                // playlist doesn't grow until the break ends. Wait that out instead of
                                // failing with PlaylistStuckException and restarting the player.
                                setPlaylistTrackerFactory { dataSourceFactory, loadErrorHandlingPolicy, playlistParserFactory, cmcdConfiguration, downloadExecutorSupplier ->
                                    DefaultHlsPlaylistTracker(dataSourceFactory, loadErrorHandlingPolicy, playlistParserFactory, cmcdConfiguration, AD_BREAK_STUCK_COEFFICIENT, downloadExecutorSupplier)
                                }
                            }
                        }.createMediaSource(
                            MediaItem.Builder().apply {
                                setUri(url.toUri())
                                setMimeType(MimeTypes.APPLICATION_M3U8)
                                setLiveConfiguration(MediaItem.LiveConfiguration.Builder().apply {
                                    prefs().getString(C.PLAYER_LIVE_MIN_SPEED, "")?.toFloatOrNull()?.let { setMinPlaybackSpeed(it) }
                                    prefs().getString(C.PLAYER_LIVE_MAX_SPEED, "")?.toFloatOrNull()?.let { setMaxPlaybackSpeed(it) }
                                    prefs().getString(C.PLAYER_LIVE_TARGET_OFFSET, "2000")?.toLongOrNull()?.let { offset ->
                                        // "Smoother ad breaks": a few more seconds of stream in the buffer when an ad
                                        // break starts, so finding an ad-free backup doesn't freeze the picture.
                                        setTargetOffsetMs(offset + cushionMs)
                                    }
                                }.build())
                            }.build()
                        )
                    )
                    player.volume = prefs().getInt(C.PLAYER_VOLUME, 100) / 100f
                    player.setPlaybackSpeed(1f)
                    player.prepare()
                    player.playWhenReady = !restorePauseState || !paused
                }
            }
        }
    }

    /**
     * How much further behind live to play with "Smoother ad breaks" on. With the combined method
     * and the live archive on, it's how far Twitch's recording of the broadcast runs behind live
     * (measured now, plus 2 s), so the recording is ready when an ad starts and the break is filled
     * without waiting. At least the settings file's cushion, at most [MAX_CUSHION_MS].
     */
    private suspend fun smootherBreaksCushionMs(channelLogin: String, adFilter: PlaylistFilter, masterUrl: String): Long {
        val minimum = AdFilterConfigStore.current.cushionMs
        if (adFilter !is ConsensusAdBlocker || !prefs().getBoolean(C.PLAYER_AD_FILTER_ARCHIVE, true)) return minimum
        val delay = measureRecordingDelayMs(channelLogin, masterUrl)
        val cushion = delay?.let { (it + 2_000L).coerceIn(minimum, MAX_CUSHION_MS) } ?: minimum
        AdFilterLog.log(if (delay != null) "recording runs ${delay / 1000}s behind live: playing ${cushion / 1000}s further behind live" else "recording delay unknown (no recording?): playing ${cushion / 1000}s further behind live")
        return cushion
    }

    /** How far the broadcast's recording (archive video) runs behind the live stream, or null if unknown. */
    private suspend fun measureRecordingDelayMs(channelLogin: String, masterUrl: String): Long? = withContext(Dispatchers.IO) {
        val client = xtraModule.okHttpClient.value.newBuilder().callTimeout(2, TimeUnit.SECONDS).build()
        fun fetch(url: String): String? = try {
            client.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body.string() else null }
        } catch (e: Exception) {
            null
        }
        withTimeoutOrNull(6_000L) {
            val liveVariant = fetch(masterUrl)?.let { ConsensusAdBlocker.parseVariants(it, masterUrl) }
                ?.firstOrNull { !it.name.startsWith("audio", true) } ?: return@withTimeoutOrNull null
            val live = fetch(liveVariant.url)?.let { TwitchPlaylist.parse(it, liveVariant.url) } ?: return@withTimeoutOrNull null
            val liveEnd = (live.elapsedSecs ?: return@withTimeoutOrNull null) + live.segments.sumOf { it.durationSec }
            val archiveUrl = loadArchiveMasterUrl(channelLogin) ?: return@withTimeoutOrNull null
            val archiveVariant = fetch(archiveUrl)?.let { ConsensusAdBlocker.parseVariants(it, archiveUrl) }
                ?.firstOrNull { !it.name.startsWith("audio", true) } ?: return@withTimeoutOrNull null
            val recorded = fetch(archiveVariant.url)?.let { ConsensusAdBlocker.parseArchive(it, archiveVariant.url) }?.lastOrNull()
                ?: return@withTimeoutOrNull null
            (((liveEnd - (recorded.offsetSec + recorded.durationSec)) * 1000).toLong()).coerceAtLeast(0L)
        }
    }

    /** Blocks Twitch ads (see [createAdFilter]). */
    private fun isAdFilterEnabled(): Boolean {
        return prefs().getBoolean(C.PLAYER_AD_FILTER, true)
    }

    /**
     * Points the ad filter's log at `Android/data/<app>/files/adfilter-log.txt` and, in the
     * background, updates its settings from the config URL (at most every 6 hours).
     */
    private fun prepareAdFilter() {
        if (AdFilterLog.file == null) {
            AdFilterLog.file = File(getExternalFilesDir(null) ?: filesDir, "adfilter-log.txt")
        }
        val url = prefs().getString(C.PLAYER_AD_FILTER_CONFIG_URL, AdFilterConfigStore.DEFAULT_URL)
        val cacheFile = File(filesDir, "adfilter-config.json")
        val client = xtraModule.okHttpClient.value.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
        lifecycleScope.launch(Dispatchers.IO) {
            AdFilterConfigStore.refresh(url, cacheFile, { configUrl ->
                client.newCall(Request.Builder().url(configUrl).build()).execute().use { response ->
                    if (response.isSuccessful) response.body.string() else null
                }
            })
        }
    }

    /**
     * The multivariant playlist URL of the live archive (VOD) of the broadcast now live on this
     * channel, or null if there is none: the channel's newest archive video, if it started with
     * the stream. The access token comes from Twitch like for any video, so archives the user
     * can't watch (subscriber-only) aren't used.
     */
    private suspend fun loadArchiveMasterUrl(channelLogin: String): String? {
        return try {
            val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
            val headers = TwitchApiHelper.getGQLHeaders(this, prefs().getBoolean(C.TOKEN_INCLUDE_TOKEN_VIDEO, true))
            val stream = xtraModule.graphQLRepository.loadQueryUsersStream(networkLibrary, headers, logins = listOf(channelLogin))
                .data?.users?.firstOrNull()?.stream
            val streamStart = stream?.createdAt?.toString()?.let { PlaylistStitcher.parseDate(it) } ?: return null
            val video = xtraModule.graphQLRepository.loadQueryUserVideos(networkLibrary, headers, null, channelLogin, VideoSort.TIME, listOf(BroadcastType.ARCHIVE), 1, null)
                .data?.user?.videos?.edges?.firstOrNull()?.node ?: return null
            val videoStart = video.createdAt?.toString()?.let { PlaylistStitcher.parseDate(it) } ?: return null
            if (kotlin.math.abs(videoStart - streamStart) > 10 * 60 * 1000L) return null
            xtraModule.playerRepository.loadVideoPlaylistUrl(
                networkLibrary = networkLibrary,
                gqlHeaders = headers,
                videoId = video.id,
                supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                enableIntegrity = false,
            ).first
        } catch (e: Exception) {
            null
        }
    }

    /**
     * The ad blocker for a live stream: by default the consensus method ([ConsensusAdBlocker]),
     * or the classic one ([TwitchAdFilter]) if chosen in the settings.
     */
    private fun createAdFilter(channelLogin: String): PlaylistFilter {
        val method = prefs().getString(C.PLAYER_AD_FILTER_METHOD, C.AD_FILTER_METHOD_CONSENSUS)
        return if (method == C.AD_FILTER_METHOD_CLASSIC) createClassicAdFilter(channelLogin) else createConsensusAdBlocker(channelLogin)
    }

    private fun createConsensusAdBlocker(channelLogin: String): ConsensusAdBlocker {
        val client = xtraModule.okHttpClient.value.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
        val config = AdFilterConfigStore.current
        val archiveFill = prefs().getBoolean(C.PLAYER_AD_FILTER_ARCHIVE, true)
        AdFilterLog.log("stream started: $channelLogin (consensus ad blocking)")
        return ConsensusAdBlocker(
            fetchText = { url ->
                try {
                    client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        if (response.isSuccessful) response.body.string() else null
                    }
                } catch (e: Exception) {
                    null
                }
            },
            loadStandbyMasterUrl = { playerType, platform ->
                runBlocking {
                    loadSignedOutStreamPlaylistUrl(channelLogin, platform, playerType)
                        ?: loadStreamPlaylistUrlFor(channelLogin, platform, playerType)
                }
            },
            onAdBreak = { ads ->
                if (ads) {
                    lifecycleScope.launch {
                        serviceListener?.toast(R.string.blocking_ads, Toast.LENGTH_SHORT)
                    }
                }
            },
            settings = ConsensusAdBlocker.Settings(
                standbyTypes = config.consensusStandbyTypes,
                spareTypes = config.consensusSpareTypes,
                fetchBudgetMs = config.consensusFetchBudgetMs,
                maxWaitMs = config.consensusMaxWaitMs,
                extraSignifiers = config.adSignifiers,
            ),
            log = AdFilterLog::log,
            loadArchiveMasterUrl = if (archiveFill) ({ runBlocking { loadArchiveMasterUrl(channelLogin) } }) else null,
            // Only while every session has an ad; "$channel" in the address is the channel's login
            loadProxyMasterUrl = prefs().getString(C.PLAYER_AD_FILTER_PROXY, null)?.trim()?.takeIf { it.startsWith("http") }?.let { proxy ->
                { proxy.replace("\$channel", channelLogin.lowercase()) }
            },
        )
    }

    /**
     * The stream's playlist URL for a player type, from an access token requested signed out (only
     * the web client ID): Twitch gave signed-out popout sessions far fewer ads than signed-in ones
     * when measured (December 2026). Null on failure, e.g. for subscriber-only streams.
     */
    private suspend fun loadSignedOutStreamPlaylistUrl(channelLogin: String, platform: String, playerType: String): String? {
        val headers = mapOf(C.HEADER_CLIENT_ID to (prefs().getString(C.GQL_CLIENT_ID_WEB, null)?.takeIf { it.isNotBlank() } ?: WEB_CLIENT_ID))
        return loadStreamPlaylistUrlWith(headers, channelLogin, platform, playerType)
    }

    private fun createClassicAdFilter(channelLogin: String): TwitchAdFilter {
        val client = xtraModule.okHttpClient.value.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
        val archiveFill = prefs().getBoolean(C.PLAYER_AD_FILTER_ARCHIVE, true)
        AdFilterLog.log("stream started: $channelLogin")
        return TwitchAdFilter(
            fetchText = { url ->
                try {
                    client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        if (response.isSuccessful) response.body.string() else null
                    }
                } catch (e: Exception) {
                    null
                }
            },
            loadBackupMasterUrl = { platform, playerType ->
                runBlocking { loadStreamPlaylistUrlFor(channelLogin, platform, playerType) }
            },
            onAdBreak = { ads ->
                if (ads) {
                    lifecycleScope.launch {
                        serviceListener?.toast(R.string.blocking_ads, Toast.LENGTH_SHORT)
                    }
                }
            },
            config = AdFilterConfigStore.current.let { if (archiveFill) it else it.copy(archiveFill = false) },
            loadArchiveMasterUrl = { runBlocking { loadArchiveMasterUrl(channelLogin) } },
            log = AdFilterLog::log,
            // Only during ad breaks with nothing ad-free; "$channel" in the address is the channel's login
            loadProxyMasterUrl = {
                prefs().getString(C.PLAYER_AD_FILTER_PROXY, null)?.trim()?.takeIf { it.startsWith("http") }
                    ?.replace("\$channel", channelLogin.lowercase())
            },
        )
    }

    /**
     * The stream's playlist URL for another platform and player type, or null on failure.
     * Like vaft, the access token is requested the way Twitch's website does: with the web
     * client ID (and the web login, if there is one) and a new random device ID. If that fails,
     * the app's own GQL headers are used.
     */
    private suspend fun loadStreamPlaylistUrlFor(channelLogin: String, platform: String, playerType: String): String? {
        val includeToken = prefs().getBoolean(C.TOKEN_INCLUDE_TOKEN_STREAM, true)
        val webHeaders = buildMap {
            put(C.HEADER_CLIENT_ID, prefs().getString(C.GQL_CLIENT_ID_WEB, null)?.takeIf { it.isNotBlank() } ?: WEB_CLIENT_ID)
            if (includeToken) {
                tokenPrefs().getString(C.GQL_TOKEN_WEB, null)?.takeIf { it.isNotBlank() }?.let {
                    put(C.HEADER_TOKEN, TwitchApiHelper.addTokenPrefixGQL(it))
                }
            }
        }
        return loadStreamPlaylistUrlWith(webHeaders, channelLogin, platform, playerType)
            ?: loadStreamPlaylistUrlWith(TwitchApiHelper.getGQLHeaders(this, includeToken), channelLogin, platform, playerType)
    }

    private suspend fun loadStreamPlaylistUrlWith(gqlHeaders: Map<String, String>, channelLogin: String, platform: String, playerType: String): String? {
        return try {
            xtraModule.playerRepository.loadStreamPlaylistUrl(
                networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                gqlHeaders = gqlHeaders,
                channelLogin = channelLogin,
                platform = platform,
                playerType = playerType,
                supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                enableIntegrity = false
            ).takeIf { it.toUri().getQueryParameter("token") != null } // no token: the request failed
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Starts the stream with a player type that has no ads right now (which skips most
     * pre-roll ads). Like vaft, "popout" is used instead of the default "site" player type,
     * since it gets fewer ads; also the PlayStation player, the configured one and embed (the
     * list can be changed by the ad filter's config file). All are tried at the same time and the
     * first one found without ads is used, so opening a channel takes about as long as one try
     * instead of up to all of them in a row. If every one has ads, the first one in that order
     * that works is used (ads are then filtered while playing).
     */
    private suspend fun getAdFreeStreamPlaylistUrl(channelLogin: String): String? = withContext(Dispatchers.IO) {
        val client = xtraModule.okHttpClient.value.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
        fun fetch(url: String): String? {
            return try {
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (response.isSuccessful) response.body.string() else null
                }
            } catch (e: Exception) {
                null
            }
        }
        val attempts = startAttempts()
        val prefetchedUrls = takePrefetched(channelLogin)
        val working = arrayOfNulls<String>(attempts.size)
        val done = Channel<Pair<Int, Boolean>>(attempts.size)
        // Not children of this call: once one is found, the others finish (or time out) in the background.
        attempts.forEachIndexed { index, attempt ->
            lifecycleScope.launch(Dispatchers.IO) {
                var adFree = false
                try {
                    val url = prefetchedUrls?.get(attempt) ?: startUrl(channelLogin, attempt)
                    if (url != null) {
                        working[index] = url
                        val media = fetch(url)?.let { master -> TwitchAdFilter.parseVariants(master, url).firstOrNull()?.url }?.let { fetch(it) }
                        adFree = media != null && !TwitchAdFilter.analyze(media, AdFilterConfigStore.current).ads
                    }
                } catch (e: Exception) {
                } finally {
                    done.trySend(index to adFree)
                }
            }
        }
        val adFree = withTimeoutOrNull(START_SEARCH_TIMEOUT_MS) {
            repeat(attempts.size) {
                val (index, clean) = done.receive()
                if (clean) {
                    return@withTimeoutOrNull working[index]
                }
            }
            null
        }
        adFree ?: working.firstOrNull { it != null }
    }

    /** The configured player type (platform, player type), from the token settings. */
    private fun configuredStartType(): Pair<String, String> {
        return (prefs().getString(C.TOKEN_PLATFORM, "web")?.takeIf { it.isNotBlank() } ?: "web") to
                (prefs().getString(C.TOKEN_PLAYER_TYPE, "site")?.takeIf { it.isNotBlank() } ?: "site")
    }

    /**
     * Player types (platform, player type) tried when a stream starts: by default popout, then
     * Twitch's PlayStation player (measured without pre-rolls at full quality on 41 of 41 channels,
     * 2026-11-26, when every web player type got one), the configured one, then embed.
     */
    private fun startAttempts(): List<Pair<String, String>> {
        val configured = configuredStartType()
        val startTypes = AdFilterConfigStore.current.startTypes
        return if (configured == ("web" to "site")) {
            startTypes.take(2) + configured + startTypes.drop(2)
        } else {
            listOf(configured) + startTypes
        }.distinct()
    }

    private suspend fun startUrl(channelLogin: String, attempt: Pair<String, String>): String? {
        return if (attempt == configuredStartType()) {
            getStreamPlaylistUrl(channelLogin)
        } else {
            loadStreamPlaylistUrlFor(channelLogin, attempt.first, attempt.second)
        }
    }

    /**
     * Gets a channel's stream access tokens (playlist URLs) ahead of time, for Channel up / down:
     * the next/previous followed channel then starts without waiting for them. Only tokens: no
     * playlist is loaded, so the channel doesn't count you as watching it.
     */
    fun prefetchStream(channelLogin: String) {
        val login = channelLogin.lowercase()
        if (prefetched[login]?.let { android.os.SystemClock.elapsedRealtime() - it.first < PREFETCH_MAX_AGE_MS / 2 } == true) return
        lifecycleScope.launch(Dispatchers.IO) {
            val attempts = if (isAdFilterEnabled()) startAttempts() else listOf(configuredStartType())
            // Never through getStreamPlaylistUrl: its integrity check failing would restart the stream being watched
            val urls = attempts.map { attempt -> async { loadStreamPlaylistUrlFor(login, attempt.first, attempt.second)?.let { attempt to it } } }.awaitAll().filterNotNull().toMap()
            if (urls.isNotEmpty()) {
                prefetched[login] = android.os.SystemClock.elapsedRealtime() to urls
            }
        }
    }

    private fun takePrefetched(channelLogin: String): Map<Pair<String, String>, String>? {
        return prefetched.remove(channelLogin.lowercase())?.takeIf { android.os.SystemClock.elapsedRealtime() - it.first < PREFETCH_MAX_AGE_MS }?.second
    }

    private suspend fun getStreamPlaylistUrl(channelLogin: String): String? {
        return try {
            xtraModule.playerRepository.loadStreamPlaylistUrl(
                networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                gqlHeaders = TwitchApiHelper.getGQLHeaders(this, prefs().getBoolean(C.TOKEN_INCLUDE_TOKEN_STREAM, true)),
                channelLogin = channelLogin,
                platform = prefs().getString(C.TOKEN_PLATFORM, "web"),
                playerType = prefs().getString(C.TOKEN_PLAYER_TYPE, "site"),
                supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                enableIntegrity = prefs().getBoolean(C.ENABLE_INTEGRITY, false)
            )
        } catch (e: Exception) {
            if (e.message == C.FAILED_INTEGRITY_CHECK) {
                integrity.emit("refreshStream")
            }
            null
        }
    }

    private suspend fun loadVideo(restorePauseState: Boolean = false) {
        videoId?.let { videoId ->
            val playbackPosition = if (prefs().getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
                videoId.toLongOrNull()?.let { xtraModule.playerRepository.getVideoPosition(it)?.position }
            } else {
                null
            } ?: savedPosition ?: 0
            if (qualities.isNullOrEmpty()) {
                val result = try {
                    xtraModule.playerRepository.loadVideoPlaylistUrl(
                        networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                        gqlHeaders = TwitchApiHelper.getGQLHeaders(this@ExoPlayerService, prefs().getBoolean(C.TOKEN_INCLUDE_TOKEN_VIDEO, true)),
                        videoId = videoId,
                        supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                        enableIntegrity = prefs().getBoolean(C.ENABLE_INTEGRITY, false),
                    )
                } catch (e: Exception) {
                    if (e.message == C.FAILED_INTEGRITY_CHECK) {
                        integrity.emit("refreshVideo")
                    }
                    null
                }
                if (result != null) {
                    playlistUrl = result.first
                    backupQualities = result.second
                }
            }
            val url = if (skipAccessToken) {
                quality?.url
            } else {
                playlistUrl
            }
            if (url != null) {
                player?.let { player ->
                    val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
                    player.setMediaSource(
                        HlsMediaSource.Factory(
                            DefaultDataSource.Factory(
                                this@ExoPlayerService,
                                when {
                                    networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                        HttpEngineDataSource.Factory(xtraModule.httpEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                    }
                                    networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                        CronetDataSource.Factory(xtraModule.cronetEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                    }
                                    else -> {
                                        OkHttpDataSource.Factory(xtraModule.okHttpClient.value, null, null, null, null) { false }
                                    }
                                }
                            )
                        ).apply {
                            setPlaylistParserFactory(CustomHlsPlaylistParserFactory())
                        }.createMediaSource(
                            MediaItem.fromUri(url)
                        )
                    )
                    player.volume = prefs().getInt(C.PLAYER_VOLUME, 100) / 100f
                    player.setPlaybackSpeed(prefs().getFloat(C.PLAYER_SPEED, 1f))
                    player.prepare()
                    player.playWhenReady = !restorePauseState || !paused
                    player.seekTo(playbackPosition)
                }
            }
        }
    }

    private suspend fun updateVideoInfo() {
        val video = try {
            val response = xtraModule.graphQLRepository.loadQueryVideo(
                networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                headers = TwitchApiHelper.getGQLHeaders(this),
                id = videoId
            )
            if (prefs().getBoolean(C.ENABLE_INTEGRITY, false)) {
                response.errors?.find { it.message == C.FAILED_INTEGRITY_CHECK }?.let {
                    integrity.emit("refresh")
                    return
                }
            }
            response.data!!.let { item ->
                item.video?.let {
                    Video(
                        id = videoId,
                        channelId = it.owner?.id,
                        channelLogin = it.owner?.login,
                        channelName = it.owner?.displayName,
                        channelImageURL = it.owner?.profileImageURL,
                        gameId = it.game?.id,
                        gameSlug = it.game?.slug,
                        gameName = it.game?.displayName,
                        title = it.title,
                        thumbnailURL = it.previewThumbnailURL,
                        createdAt = it.createdAt?.toString(),
                        durationSeconds = it.lengthSeconds,
                        type = it.broadcastType?.toString(),
                        animatedPreviewURL = it.animatedPreviewURL,
                    )
                }
            }
        } catch (e: Exception) {
            val helixHeaders = TwitchApiHelper.getHelixHeaders(this)
            if (!helixHeaders[C.HEADER_TOKEN].isNullOrBlank()) {
                try {
                    xtraModule.helixRepository.getVideos(
                        networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                        headers = helixHeaders,
                        ids = videoId?.let { listOf(it) }
                    ).data.firstOrNull()?.let {
                        Video(
                            id = it.id,
                            channelId = it.channelId,
                            channelLogin = it.channelLogin,
                            channelName = it.channelName,
                            title = it.title,
                            thumbnailURL = it.thumbnailURL,
                            createdAt = it.createdAt,
                            viewCount = it.viewCount,
                            durationSeconds = it.duration?.let { duration -> TwitchApiHelper.getDuration(duration) },
                        )
                    }
                } catch (e: Exception) {
                    null
                }
            } else null
        }
        if (video != null) {
            channelId = video.channelId
            channelLogin = video.channelLogin
            channelName = video.channelName
            channelImage = video.channelImage
            gameId = video.gameId
            gameSlug = video.gameSlug
            gameName = video.gameName
            title = video.title
            thumbnail = video.thumbnail
            createdAt = video.createdAt
            durationSeconds = video.durationSeconds
            videoType = video.type
            videoAnimatedPreviewURL = video.animatedPreviewURL
            updateMetadata()
            updateNotification()
            serviceListener?.updateVideoInfo()
        }
    }

    private suspend fun loadClip(restorePauseState: Boolean = false) {
        clipId?.let { clipId ->
            val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
            if (qualities.isNullOrEmpty()) {
                val list = try {
                    xtraModule.playerRepository.loadClipQualities(
                        networkLibrary = networkLibrary,
                        gqlHeaders = TwitchApiHelper.getGQLHeaders(this@ExoPlayerService),
                        clipId = clipId,
                        supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                        enableIntegrity = prefs().getBoolean(C.ENABLE_INTEGRITY, false)
                    )
                } catch (e: Exception) {
                    if (e.message == C.FAILED_INTEGRITY_CHECK) {
                        integrity.emit("refreshClip")
                    }
                    null
                }
                if (list != null) {
                    val supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264")?.split(',') ?: emptyList()
                    val filtered = list.filterNot {
                        it.codecs?.substringBefore('.').let { codec ->
                            (codec == "av01" && !supportedCodecs.contains("av1")) || ((codec == "hev1" || codec == "hvc1") && !supportedCodecs.contains("h265"))
                        }
                    }
                    qualities = filtered
                        .sortedByDescending { it.bitrate }
                        .sortedByDescending { it.frameRate }
                        .sortedByDescending { it.resolution }
                        .toMutableList().apply {
                            add(VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY))
                        }
                    setDefaultQuality()
                }
            }
            serviceListener?.changePlayerMode()
            val url = quality?.url ?: qualities?.firstOrNull()?.url
            if (url != null) {
                player?.let { player ->
                    if (quality?.name == VideoQuality.AUDIO_ONLY_QUALITY) {
                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                            setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                        }.build()
                    }
                    player.setMediaSource(
                        ProgressiveMediaSource.Factory(
                            DefaultDataSource.Factory(
                                this@ExoPlayerService,
                                when {
                                    networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                        HttpEngineDataSource.Factory(xtraModule.httpEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                    }
                                    networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                        CronetDataSource.Factory(xtraModule.cronetEngine.value, xtraModule.cronetExecutor.value, null, 0, false, false, null, null, null) { false }
                                    }
                                    else -> {
                                        OkHttpDataSource.Factory(xtraModule.okHttpClient.value, null, null, null, null) { false }
                                    }
                                }
                            )
                        ).createMediaSource(
                            MediaItem.fromUri(url)
                        )
                    )
                    player.volume = prefs().getInt(C.PLAYER_VOLUME, 100) / 100f
                    player.setPlaybackSpeed(prefs().getFloat(C.PLAYER_SPEED, 1f))
                    player.prepare()
                    player.playWhenReady = !restorePauseState || !paused
                    player.seekTo(savedPosition ?: 0)
                }
            }
        }
    }

    fun retry(item: String) {
        when (item) {
            "refreshStream" -> {
                lifecycleScope.launch {
                    loadStream()
                }
            }
            "refreshVideo" -> {
                lifecycleScope.launch {
                    loadVideo()
                }
            }
            "refreshClip" -> {
                lifecycleScope.launch {
                    loadClip()
                }
            }
        }
    }

    fun changeQuality(selectedQuality: VideoQuality?) {
        previousQuality = quality
        quality = selectedQuality
        quality?.let { quality ->
            player?.let { player ->
                player.currentMediaItem?.let { mediaItem ->
                    when (quality.name) {
                        VideoQuality.AUTO_QUALITY -> {
                            if (restorePlaylist) {
                                restorePlaylist = false
                                playlistUrl?.let { uri ->
                                    if (mediaItem.localConfiguration?.uri != uri.toUri()) {
                                        ignorePlaylistUpdate = true
                                        val position = player.currentPosition
                                        player.setMediaItem(mediaItem.buildUpon().setUri(uri).build())
                                        player.prepare()
                                        player.seekTo(position)
                                    }
                                }
                            } else {
                                player.prepare()
                            }
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                                clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                            }.build()
                        }
                        VideoQuality.AUDIO_ONLY_QUALITY -> {
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                            }.build()
                            quality.url?.let {
                                val position = player.currentPosition
                                if (qualities?.find { it.name == VideoQuality.AUTO_QUALITY } != null) {
                                    restorePlaylist = true
                                    ignorePlaylistUpdate = true
                                }
                                player.setMediaItem(mediaItem.buildUpon().setUri(it).build())
                                player.prepare()
                                player.seekTo(position)
                            }
                        }
                        VideoQuality.CHAT_ONLY_QUALITY -> {
                            player.stop()
                        }
                        else -> {
                            if (qualities?.find { it.name == VideoQuality.AUTO_QUALITY } != null) {
                                if (restorePlaylist) {
                                    restorePlaylist = false
                                    playlistUrl?.let { uri ->
                                        ignorePlaylistUpdate = true
                                        val position = player.currentPosition
                                        player.setMediaItem(mediaItem.buildUpon().setUri(uri).build())
                                        player.prepare()
                                        player.seekTo(position)
                                    }
                                } else {
                                    player.prepare()
                                }
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                                    if (!player.currentTracks.isEmpty) {
                                        player.currentTracks.groups.find { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }?.let { trackGroup ->
                                            if (trackGroup.mediaTrackGroup.length > 0) {
                                                if (quality.resolution != null) {
                                                    val formats = mutableListOf<Pair<Int, Format>>()
                                                    for (i in 0 until trackGroup.mediaTrackGroup.length) {
                                                        formats.add(i to trackGroup.mediaTrackGroup.getFormat(i))
                                                    }
                                                    val list = formats
                                                        .sortedByDescending { it.second.bitrate }
                                                        .sortedByDescending { it.second.frameRate }
                                                        .sortedByDescending { it.second.height }
                                                    list.find {
                                                        (quality.resolution == it.second.height
                                                                && (quality.frameRate?.let { fps -> floor(fps) } ?: 30f) >= floor(it.second.frameRate)
                                                                && (quality.bitrate == null || quality.bitrate >= it.second.bitrate))
                                                                || quality.resolution > it.second.height
                                                                || it == list.last()
                                                    }?.first?.let { index ->
                                                        setOverrideForType(TrackSelectionOverride(trackGroup.mediaTrackGroup, index))
                                                    }
                                                } else {
                                                    setOverrideForType(TrackSelectionOverride(trackGroup.mediaTrackGroup, 0))
                                                }
                                            }
                                        }
                                    }
                                }.build()
                            } else {
                                player.currentMediaItem?.let {
                                    if (it.localConfiguration?.uri?.toString() != quality.url) {
                                        val position = player.currentPosition
                                        player.setMediaItem(it.buildUpon().setUri(quality.url).build())
                                        player.prepare()
                                        player.seekTo(position)
                                    }
                                }
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                                }.build()
                            }
                        }
                    }
                    val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                    val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                    val cellular = networkCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                    if ((!cellular && prefs().getString(C.PLAYER_DEFAULT_QUALITY, "saved") == "saved") || (cellular && prefs().getString(C.PLAYER_DEFAULT_CELLULAR_QUALITY, "saved") == "saved")) {
                        prefs().edit { putString(C.PLAYER_QUALITY, quality.name) }
                    }
                }
            }
        }
    }

    fun toggleSubtitles(enabled: Boolean) {
        player?.let { player ->
            if (enabled) {
                player.currentTracks.groups.find { it.type == androidx.media3.common.C.TRACK_TYPE_TEXT }?.let {
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(TrackSelectionOverride(it.mediaTrackGroup, 0))
                        .build()
                }
            } else {
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_TEXT)
                    .build()
            }
        }
    }

    fun getCurrentVolume() = player?.volume

    fun togglePause() {
        Util.handlePlayPauseButtonAction(player)
    }

    fun pause() {
        player?.pause()
    }

    fun stop() {
        player?.stop()
    }

    fun seekBack() {
        player?.seekBack()
    }

    fun seekForward() {
        player?.seekForward()
    }

    fun seekTo(position: Long) {
        player?.seekTo(position)
    }

    fun seekToDefaultPosition() {
        player?.seekToDefaultPosition()
    }

    fun changeVolume(volume: Float) {
        player?.volume = volume
    }

    fun getPlaylistTags(mediaPlaylist: Boolean): String? {
        return if (mediaPlaylist) {
            (player?.currentManifest as? HlsManifest)?.mediaPlaylist?.tags?.toTypedArray()
        } else {
            (player?.currentManifest as? HlsManifest)?.multivariantPlaylist?.tags?.toTypedArray()
        }?.joinToString("\n")
    }

    private var lastQuickRecovery = 0L

    /** When the last heavy burst of dropped frames was seen, and when the quality last changed. */
    private var lastDropBurst = 0L
    private var lastQualityStepDown = 0L

    /**
     * The quality limit remembered for this TV after it dropped frames, as (height, frame rate),
     * or null. Applied to Auto quality and to the default quality of new streams.
     */
    private fun qualityCap(): Pair<Int, Int>? {
        val cap = prefs().getString(C.PLAYER_QUALITY_CAP, null)?.takeIf { it.isNotBlank() } ?: return null
        val height = cap.substringBefore('p').toIntOrNull() ?: return null
        val fps = cap.substringAfter('p', "").toIntOrNull() ?: 60
        return height to fps
    }

    /**
     * ExoPlayer reports dropped frames in batches (every 50, and when playback stops). Two heavy
     * bursts (5+ frames dropped per second) within a minute, while playing normally and not just
     * after starting or switching quality, mean this TV can't decode the stream in time: step
     * down one quality, remember that limit for this TV, and say so. Settings can remove the limit.
     */
    private fun onDroppedFrames(droppedFrames: Int, elapsedMs: Long) {
        val player = player ?: return
        if (!prefs().getBoolean(C.PLAYER_LOWER_QUALITY_ON_DROPS, true)) return
        if (!player.isPlaying || elapsedMs <= 0 || droppedFrames * 1000L / elapsedMs < 5) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastQualityStepDown < 30_000L) return
        if (now - lastDropBurst > 60_000L) {
            lastDropBurst = now
            return
        }
        lastDropBurst = 0L
        val format = player.videoFormat ?: return
        val height = format.height.takeIf { it > 0 } ?: return
        val fps = format.frameRate.takeIf { it > 0f } ?: 30f
        val list = qualities ?: return
        // The next quality below the one playing: lower resolution, or the same at a lower frame rate
        val lower = list.firstOrNull { q ->
            val res = q.resolution ?: return@firstOrNull false
            q.name != VideoQuality.AUTO_QUALITY && q.name != VideoQuality.AUDIO_ONLY_QUALITY && q.name != VideoQuality.CHAT_ONLY_QUALITY &&
                    (res < height || (res == height && (q.frameRate ?: 30f) < fps - 1f))
        } ?: return
        lastQualityStepDown = now
        val capFps = (lower.frameRate ?: 30f).roundToInt()
        prefs().edit { putString(C.PLAYER_QUALITY_CAP, "${lower.resolution}p$capFps") }
        AdFilterLog.log("dropped frames at ${height}p${fps.roundToInt()}: lowering quality to ${lower.resolution}p$capFps and remembering that for this TV")
        if (quality?.name == VideoQuality.AUTO_QUALITY) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setMaxVideoSize(Int.MAX_VALUE, lower.resolution!!)
                .setMaxVideoFrameRate(capFps)
                .build()
        } else {
            changeQuality(lower)
        }
        serviceListener?.toast(getString(R.string.quality_lowered, "${lower.resolution}p$capFps"), Toast.LENGTH_LONG)
    }

    /** At most one quick recovery (jump back to live) per [QUICK_RECOVERY_INTERVAL_MS]; after that, a full restart. */
    private fun canRecoverQuickly(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastQuickRecovery != 0L && now - lastQuickRecovery < QUICK_RECOVERY_INTERVAL_MS) return false
        lastQuickRecovery = now
        return true
    }

    fun restartPlayer() {
        if (quality?.name != VideoQuality.CHAT_ONLY_QUALITY) {
            lifecycleScope.launch {
                loadStream(restart = true)
            }
        }
    }

    fun startAudioOnly() {
        player?.let { player ->
            if (quality?.name != VideoQuality.AUDIO_ONLY_QUALITY) {
                restoreQuality = true
                previousQuality = quality
                quality = qualities?.find { it.name == VideoQuality.AUDIO_ONLY_QUALITY }
                quality?.let { quality ->
                    player.currentMediaItem?.let { mediaItem ->
                        if (prefs().getBoolean(C.PLAYER_DISABLE_BACKGROUND_VIDEO, true)) {
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                            }.build()
                        }
                        if (prefs().getBoolean(C.PLAYER_USE_BACKGROUND_AUDIO_TRACK, false)) {
                            quality.url?.let { url ->
                                val position = player.currentPosition
                                if (qualities?.find { it.name == VideoQuality.AUTO_QUALITY } != null) {
                                    restorePlaylist = true
                                    ignorePlaylistUpdate = true
                                }
                                player.setMediaItem(mediaItem.buildUpon().setUri(url).build())
                                player.prepare()
                                player.seekTo(position)
                            }
                        }
                    }
                }
            }
        }
    }

    fun stop(isInPIPMode: Boolean) {
        player?.let { player ->
            val isInteractive = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
            if ((!isInPIPMode && isInteractive && prefs().getBoolean(C.PLAYER_BACKGROUND_AUDIO, true))
                || (!isInPIPMode && !isInteractive && prefs().getBoolean(C.PLAYER_BACKGROUND_AUDIO_LOCKED, true))
                || (isInPIPMode && isInteractive && prefs().getBoolean(C.PLAYER_BACKGROUND_AUDIO_PIP_CLOSED, false))
                || (isInPIPMode && !isInteractive && prefs().getBoolean(C.PLAYER_BACKGROUND_AUDIO_PIP_LOCKED, true))) {
                if (player.playWhenReady && quality?.name != VideoQuality.AUDIO_ONLY_QUALITY) {
                    restoreQuality = true
                    previousQuality = quality
                    quality = qualities?.find { it.name == VideoQuality.AUDIO_ONLY_QUALITY }
                    quality?.let { quality ->
                        player.currentMediaItem?.let { mediaItem ->
                            if (prefs().getBoolean(C.PLAYER_DISABLE_BACKGROUND_VIDEO, true)) {
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                                }.build()
                            }
                            if (prefs().getBoolean(C.PLAYER_USE_BACKGROUND_AUDIO_TRACK, false)) {
                                quality.url?.let { url ->
                                    val position = player.currentPosition
                                    if (qualities?.find { it.name == VideoQuality.AUTO_QUALITY } != null) {
                                        restorePlaylist = true
                                        ignorePlaylistUpdate = true
                                    }
                                    player.setMediaItem(mediaItem.buildUpon().setUri(url).build())
                                    player.prepare()
                                    player.seekTo(position)
                                }
                            }
                        }
                    }
                }
            } else {
                pause()
            }
        }
    }

    private fun updatePlaybackState() {
        player?.let { player ->
            val showSeekbar = showStreamNotificationSeekbar || !player.isCurrentMediaItemLive
            session?.setPlaybackState(
                PlaybackState.Builder().apply {
                    setState(
                        when (player.playbackState) {
                            Player.STATE_IDLE -> PlaybackState.STATE_NONE
                            Player.STATE_BUFFERING -> {
                                if (Util.shouldShowPlayButton(player)) {
                                    PlaybackState.STATE_PAUSED
                                } else {
                                    PlaybackState.STATE_BUFFERING
                                }
                            }
                            Player.STATE_READY -> {
                                if (Util.shouldShowPlayButton(player)) {
                                    PlaybackState.STATE_PAUSED
                                } else {
                                    PlaybackState.STATE_PLAYING
                                }
                            }
                            Player.STATE_ENDED -> PlaybackState.STATE_STOPPED
                            else -> PlaybackState.STATE_NONE
                        },
                        if (showSeekbar) {
                            player.currentPosition
                        } else {
                            -1
                        },
                        if (player.isPlaying && showSeekbar) {
                            player.playbackParameters.speed
                        } else {
                            0f
                        }
                    )
                    setBufferedPosition(
                        if (showSeekbar) {
                            player.bufferedPosition
                        } else {
                            -1
                        }
                    )
                    setActions(
                        (PlaybackState.ACTION_STOP
                                or PlaybackState.ACTION_PAUSE
                                or PlaybackState.ACTION_PLAY
                                or PlaybackState.ACTION_REWIND
                                or PlaybackState.ACTION_FAST_FORWARD
                                or PlaybackState.ACTION_SET_RATING
                                or PlaybackState.ACTION_PLAY_PAUSE
                                or PlaybackState.ACTION_PREPARE).let {
                            if (showSeekbar) {
                                it or PlaybackState.ACTION_SEEK_TO
                            } else {
                                it
                            }.let {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    it or PlaybackState.ACTION_SET_PLAYBACK_SPEED
                                } else {
                                    it
                                }
                            }
                        }
                    )
                    addCustomAction(INTENT_REWIND, ContextCompat.getString(this@ExoPlayerService, R.string.rewind), androidx.media3.session.R.drawable.media3_icon_rewind)
                    addCustomAction(INTENT_FAST_FORWARD, ContextCompat.getString(this@ExoPlayerService, R.string.forward), androidx.media3.session.R.drawable.media3_icon_fast_forward)
                }.build()
            )
        }
    }

    private fun updateMetadata() {
        val url = channelImage
        val bitmap = if (!url.isNullOrBlank()) {
            if (url == artworkUri && cachedBitmap != null) {
                cachedBitmap
            } else {
                val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
                artworkUri = url
                bitmapLoadJob?.cancel()
                bitmapLoadJob = lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val scheme = url.toUri().scheme
                        val response = if (scheme == "https" || scheme == "http") {
                            when {
                                networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.HttpEngineTimeout()
                                        val request = xtraModule.httpEngine.value!!.newUrlRequestBuilder(
                                            url,
                                            xtraModule.cronetExecutor.value,
                                            NetworkUtils.ByteArrayUrlCallback(continuation, timeout)
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body
                                    } else null
                                }
                                networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.CronetTimeout()
                                        val request = xtraModule.cronetEngine.value!!.newUrlRequestBuilder(
                                            url,
                                            NetworkUtils.ByteArrayCronetCallback(continuation, timeout),
                                            xtraModule.cronetExecutor.value
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body
                                    } else null
                                }
                                else -> {
                                    xtraModule.okHttpClient.value.newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                                        if (response.isSuccessful) {
                                            response.body.bytes()
                                        } else null
                                    }
                                }
                            }
                        } else {
                            FileInputStream(url).use {
                                it.readBytes()
                            }
                        }
                        if (response != null) {
                            val bitmap = BitmapFactory.decodeByteArray(response, 0, response.size)
                            if (bitmap != null) {
                                cachedBitmap = bitmap
                                withContext(Dispatchers.Main) {
                                    setMetadata(bitmap)
                                }
                            }
                        }
                    } catch (e: Exception) {

                    }
                }
                null
            }
        } else null
        setMetadata(bitmap)
    }

    private fun setMetadata(bitmap: Bitmap?) {
        player?.let { player ->
            session?.setMetadata(
                MediaMetadata.Builder().apply {
                    putText(MediaMetadata.METADATA_KEY_TITLE, title)
                    putText(MediaMetadata.METADATA_KEY_ARTIST, channelName)
                    if (bitmap != null) {
                        putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, bitmap)
                        putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bitmap)
                    }
                    putLong(
                        MediaMetadata.METADATA_KEY_DURATION,
                        if (showStreamNotificationSeekbar || !player.isCurrentMediaItemLive) {
                            player.duration
                        } else {
                            -1
                        }
                    )
                }.build()
            )
        }
    }

    private fun updateNotification() {
        val url = channelImage
        val bitmap = if (!url.isNullOrBlank()) {
            if (url == artworkUri && cachedBitmap != null) {
                cachedBitmap
            } else {
                val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
                artworkUri = url
                bitmapLoadJob?.cancel()
                bitmapLoadJob = lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val scheme = url.toUri().scheme
                        val response = if (scheme == "https" || scheme == "http") {
                            when {
                                networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.HttpEngineTimeout()
                                        val request = xtraModule.httpEngine.value!!.newUrlRequestBuilder(
                                            url,
                                            xtraModule.cronetExecutor.value,
                                            NetworkUtils.ByteArrayUrlCallback(continuation, timeout)
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body
                                    } else null
                                }
                                networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.CronetTimeout()
                                        val request = xtraModule.cronetEngine.value!!.newUrlRequestBuilder(
                                            url,
                                            NetworkUtils.ByteArrayCronetCallback(continuation, timeout),
                                            xtraModule.cronetExecutor.value
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body
                                    } else null
                                }
                                else -> {
                                    xtraModule.okHttpClient.value.newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                                        if (response.isSuccessful) {
                                            response.body.bytes()
                                        } else null
                                    }
                                }
                            }
                        } else {
                            FileInputStream(url).use {
                                it.readBytes()
                            }
                        }
                        if (response != null) {
                            val bitmap = BitmapFactory.decodeByteArray(response, 0, response.size)
                            if (bitmap != null) {
                                cachedBitmap = bitmap
                                withContext(Dispatchers.Main) {
                                    sendNotification(bitmap)
                                }
                            }
                        }
                    } catch (e: Exception) {

                    }
                }
                null
            }
        } else null
        sendNotification(bitmap)
    }

    private fun sendNotification(bitmap: Bitmap?) {
        player?.let { player ->
            val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, getString(R.string.notification_playback_channel_id))
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }.apply {
                setContentTitle(title)
                setContentText(channelName)
                setSmallIcon(R.drawable.notification_icon)
                if (bitmap != null) {
                    setLargeIcon(bitmap)
                }
                setGroup(GROUP_KEY)
                setVisibility(Notification.VISIBILITY_PUBLIC)
                setOngoing(false)
                setOnlyAlertOnce(true)
                if (player.isPlaying && player.playbackParameters.speed == 1f) {
                    setWhen(System.currentTimeMillis() - player.currentPosition)
                    setShowWhen(true)
                    setUsesChronometer(true)
                }
                setStyle(
                    Notification.MediaStyle()
                        .setMediaSession(session?.sessionToken)
                        .setShowActionsInCompactView(0, 1, 2)
                )
                setContentIntent(
                    PendingIntent.getActivity(
                        this@ExoPlayerService,
                        REQUEST_CODE_RESUME,
                        Intent(this@ExoPlayerService, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
                            action = MainActivity.INTENT_OPEN_PLAYER
                        },
                        PendingIntent.FLAG_IMMUTABLE
                    )
                )
                addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this@ExoPlayerService, androidx.media3.session.R.drawable.media3_icon_rewind),
                        ContextCompat.getString(this@ExoPlayerService, R.string.rewind),
                        PendingIntent.getService(
                            this@ExoPlayerService,
                            REQUEST_CODE_REWIND,
                            Intent(this@ExoPlayerService, ExoPlayerService::class.java).apply {
                                action = INTENT_REWIND
                            },
                            PendingIntent.FLAG_IMMUTABLE
                        )
                    ).build()
                )
                if (Util.shouldShowPlayButton(player)) {
                    addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(this@ExoPlayerService, androidx.media3.session.R.drawable.media3_icon_play),
                            ContextCompat.getString(this@ExoPlayerService, R.string.resume),
                            PendingIntent.getService(
                                this@ExoPlayerService,
                                REQUEST_CODE_PLAY_PAUSE,
                                Intent(this@ExoPlayerService, ExoPlayerService::class.java).apply {
                                    action = INTENT_PLAY_PAUSE
                                },
                                PendingIntent.FLAG_IMMUTABLE
                            )
                        ).build()
                    )
                } else {
                    addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(this@ExoPlayerService, androidx.media3.session.R.drawable.media3_icon_pause),
                            ContextCompat.getString(this@ExoPlayerService, R.string.pause),
                            PendingIntent.getService(
                                this@ExoPlayerService,
                                REQUEST_CODE_PLAY_PAUSE,
                                Intent(this@ExoPlayerService, ExoPlayerService::class.java).apply {
                                    action = INTENT_PLAY_PAUSE
                                },
                                PendingIntent.FLAG_IMMUTABLE
                            )
                        ).build()
                    )
                }
                addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this@ExoPlayerService, androidx.media3.session.R.drawable.media3_icon_fast_forward),
                        ContextCompat.getString(this@ExoPlayerService, R.string.forward),
                        PendingIntent.getService(
                            this@ExoPlayerService,
                            REQUEST_CODE_FAST_FORWARD,
                            Intent(this@ExoPlayerService, ExoPlayerService::class.java).apply {
                                action = INTENT_FAST_FORWARD
                            },
                            PendingIntent.FLAG_IMMUTABLE
                        )
                    ).build()
                )
            }.build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
    }

    fun setSleepTimer(duration: Long): Long {
        val endTime = sleepTimerEndTime
        sleepTimer?.cancel()
        sleepTimerEndTime = 0L
        if (duration > 0L) {
            sleepTimer = Timer().apply {
                schedule(duration) {
                    Handler(Looper.getMainLooper()).post {
                        savePosition()
                        player?.clearMediaItems()
                        player?.playWhenReady = false
                        stopSelf()
                    }
                }
            }
            sleepTimerEndTime = System.currentTimeMillis() + duration
        }
        return endTime
    }

    fun setStopServiceTimer(start: Boolean) {
        if (start) {
            if (stopServiceTimer == null && player?.isPlaying == false) {
                stopServiceTimer = Timer().apply {
                    schedule(600000) {
                        Handler(Looper.getMainLooper()).post {
                            stopSelf()
                        }
                    }
                }
            }
        } else {
            stopServiceTimer?.cancel()
            stopServiceTimer = null
        }
    }

    fun toggleDynamicsProcessing(): Boolean {
        if (dynamicsProcessing?.enabled == true) {
            dynamicsProcessing?.enabled = false
        } else {
            if (dynamicsProcessing == null) {
                player?.audioSessionId?.let { reinitializeDynamicsProcessing(it) }
            } else {
                dynamicsProcessing?.enabled = true
            }
        }
        val enabled = dynamicsProcessing?.enabled == true
        prefs().edit { putBoolean(C.PLAYER_AUDIO_COMPRESSOR, enabled) }
        return enabled
    }

    private fun reinitializeDynamicsProcessing(audioSessionId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dynamicsProcessing = DynamicsProcessing(0, audioSessionId, null).apply {
                for (channelIdx in 0 until channelCount) {
                    for (bandIdx in 0 until getMbcByChannelIndex(channelIdx).bandCount) {
                        setMbcBandByChannelIndex(
                            channelIdx,
                            bandIdx,
                            getMbcBandByChannelIndex(channelIdx, bandIdx).apply {
                                attackTime = 0f
                                releaseTime = 0.25f
                                ratio = 1.6f
                                threshold = -50f
                                kneeWidth = 40f
                                preGain = 0f
                                postGain = 10f
                            }
                        )
                    }
                }
                enabled = true
            }
        }
    }

    private fun savePosition() {
        player?.let { player ->
            if (!player.currentTracks.isEmpty) {
                if (prefs().getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
                    when (type) {
                        VIDEO -> {
                            videoId?.toLongOrNull()?.let {
                                runBlocking {
                                    xtraModule.playerRepository.saveVideoPosition(VideoPosition(it, player.currentPosition))
                                }
                            }
                        }
                        OFFLINE_VIDEO -> {
                            offlineVideoId?.let {
                                runBlocking {
                                    xtraModule.offlineVideosRepository.updatePosition(it, player.currentPosition)
                                }
                            }
                        }
                    }
                }
                runBlocking {
                    xtraModule.playerRepository.deletePlaybackStates()
                }
            }
        }
    }

    private fun updateSavedPosition() {
        player?.let { player ->
            if (!player.currentTracks.isEmpty) {
                val currentPosition = player.currentPosition
                val savedPosition = lastSavedPosition
                if (savedPosition == null || currentPosition - savedPosition !in 0..2000) {
                    lastSavedPosition = currentPosition
                    if (prefs().getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
                        when (type) {
                            VIDEO -> {
                                videoId?.toLongOrNull()?.let {
                                    runBlocking {
                                        xtraModule.playerRepository.saveVideoPosition(VideoPosition(it, currentPosition))
                                    }
                                }
                            }
                            OFFLINE_VIDEO -> {
                                offlineVideoId?.let {
                                    runBlocking {
                                        xtraModule.offlineVideosRepository.updatePosition(it, currentPosition)
                                    }
                                }
                            }
                        }
                    }
                    runBlocking {
                        savePlaybackState(currentPosition, !player.playWhenReady)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            INTENT_REWIND -> seekBack()
            INTENT_PLAY_PAUSE -> togglePause()
            INTENT_FAST_FORWARD -> seekForward()
            INTENT_START -> create(restorePauseState = true)
            Intent.ACTION_MEDIA_BUTTON -> create(restorePauseState = false)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return ServiceBinder()
    }

    inner class ServiceBinder : Binder() {
        fun getService() = this@ExoPlayerService
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        savePosition()
        player?.playWhenReady = false
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        player?.release()
        session?.release()
        bitmapLoadJob?.cancel()
        notificationManager?.cancel(NOTIFICATION_ID)
    }

    class CustomHlsPlaylistParserFactory: HlsPlaylistParserFactory {
        override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> {
            return HlsPlaylistParser()
        }

        override fun createPlaylistParser(multivariantPlaylist: HlsMultivariantPlaylist, previousMediaPlaylist: HlsMediaPlaylist?): ParsingLoadable.Parser<HlsPlaylist> {
            return HlsPlaylistParser(multivariantPlaylist, previousMediaPlaylist)
        }
    }

    companion object {
        const val MULTIVARIANT_PLAYLIST_REGEX = "^usher\\.ttvnw\\.net$"
        const val MEDIA_PLAYLIST_REGEX = "^(?:[a-z0-9-]+\\.playlist\\.(?:live-video|ttvnw)\\.net|video-weaver\\.[a-z0-9-]+\\.hls\\.ttvnw\\.net)$"

        private const val NOTIFICATION_ID = 1001
        private const val WEB_CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"

        /**
         * With the ad filter on, how many target durations a live playlist may go without new
         * segments before the player gives up (media3's default is 3.5). Xtra's playlist parser
         * makes Twitch's target duration 2 s, so 90 is 3 minutes, enough for most ad breaks.
         */
        private const val AD_BREAK_STUCK_COEFFICIENT = 90.0

        /** "Smoother ad breaks" plays at most this much further behind live. */
        private const val MAX_CUSHION_MS = 30_000L

        private const val QUICK_RECOVERY_INTERVAL_MS = 20_000L

        /** Tokens fetched ahead for Channel up / down are used for this long. */
        private const val PREFETCH_MAX_AGE_MS = 5 * 60 * 1000L

        /** Followed channels' stream access tokens fetched ahead (login to time and URLs by player type). */
        private val prefetched = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Map<Pair<String, String>, String>>>()

        /** How long opening a channel waits for an ad-free stream before taking one with ads. */
        private const val START_SEARCH_TIMEOUT_MS = 8_000L
        private const val GROUP_KEY = "com.github.andreyasadchy.xtra.PLAYBACK_NOTIFICATIONS"

        private const val REQUEST_CODE_RESUME = 0
        private const val REQUEST_CODE_REWIND = 1
        private const val REQUEST_CODE_PLAY_PAUSE = 2
        private const val REQUEST_CODE_FAST_FORWARD = 3

        private const val INTENT_REWIND = "com.github.andreyasadchy.xtra.REWIND"
        private const val INTENT_PLAY_PAUSE = "com.github.andreyasadchy.xtra.PLAY_PAUSE"
        private const val INTENT_FAST_FORWARD = "com.github.andreyasadchy.xtra.FAST_FORWARD"
        const val INTENT_START = "com.github.andreyasadchy.xtra.START_PLAYBACK_SERVICE"
    }
}
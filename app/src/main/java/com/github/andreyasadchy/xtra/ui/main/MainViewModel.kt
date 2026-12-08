package com.github.andreyasadchy.xtra.ui.main

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.net.http.HttpEngine
import android.widget.Toast
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.model.PlaybackState
import com.github.andreyasadchy.xtra.model.VideoPosition
import com.github.andreyasadchy.xtra.model.ui.Clip
import com.github.andreyasadchy.xtra.model.ui.Game
import com.github.andreyasadchy.xtra.model.ui.Tag
import com.github.andreyasadchy.xtra.model.ui.User
import com.github.andreyasadchy.xtra.model.ui.Video
import com.github.andreyasadchy.xtra.repository.AuthRepository
import com.github.andreyasadchy.xtra.repository.GraphQLRepository
import com.github.andreyasadchy.xtra.repository.HelixRepository
import com.github.andreyasadchy.xtra.repository.LocalChannelFollowsRepository
import com.github.andreyasadchy.xtra.repository.OfflineVideosRepository
import com.github.andreyasadchy.xtra.repository.PlayerRepository
import com.github.andreyasadchy.xtra.ui.login.LoginActivity
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.NetworkUtils
import com.github.andreyasadchy.xtra.util.NetworkUtils.executeAsync
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.tokenPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.chromium.net.CronetEngine
import java.util.Timer
import java.util.concurrent.ExecutorService
import kotlin.math.max
import kotlin.time.Instant

class MainViewModel(
    private val applicationContext: Context,
    private val graphQLRepository: GraphQLRepository,
    private val helixRepository: HelixRepository,
    private val playerRepository: PlayerRepository,
    private val offlineVideosRepository: OfflineVideosRepository,
    private val localChannelFollowsRepository: LocalChannelFollowsRepository,
    private val authRepository: AuthRepository,
    private val httpEngine: Lazy<HttpEngine?>,
    private val cronetEngine: Lazy<CronetEngine?>,
    private val cronetExecutor: Lazy<ExecutorService>,
    private val okHttpClient: Lazy<OkHttpClient>,
    private val json: Json,
) : ViewModel() {

    val integrity = MutableSharedFlow<String?>()
    var loadingIntegrityToken = false

    val checkNetworkStatus = MutableStateFlow(false)
    val isNetworkAvailable = MutableStateFlow<Boolean?>(null)

    var isPlayerOpened = false
    val playbackStates = MutableSharedFlow<List<PlaybackState>>()
    var loadingPlaybackStates = false

    var sleepTimer: Timer? = null
    var sleepTimerEndTime = 0L

    val video = MutableStateFlow<Pair<Video?, Long?>?>(null)
    val clip = MutableStateFlow<Clip?>(null)
    val user = MutableStateFlow<User?>(null)
    val game = MutableStateFlow<Pair<Game?, String?>?>(null)
    val tag = MutableStateFlow<Tag?>(null)

    val updateUrl = MutableSharedFlow<String?>()
    var updateSize: Long? = null

    /** What changed in the update, from the release notes. */
    var updateNotes: String? = null
    var updateJob: Job? = null
    val updateProgress = MutableSharedFlow<Int>()
    val closeUpdateDialog = MutableSharedFlow<Boolean>()

    fun savePlaybackState(item: PlaybackState) {
        viewModelScope.launch {
            playerRepository.savePlaybackStates(listOf(item))
        }
    }

    fun getPlaybackStates() {
        if (!loadingPlaybackStates) {
            loadingPlaybackStates = true
            viewModelScope.launch {
                playbackStates.emit(playerRepository.getPlaybackStates())
            }.invokeOnCompletion {
                loadingPlaybackStates = false
            }
        }
    }

    fun loadVideo(videoId: String?, offset: Long?, networkLibrary: String?, gqlHeaders: Map<String, String>, helixHeaders: Map<String, String>, enableIntegrity: Boolean) {
        if (video.value == null) {
            viewModelScope.launch {
                val item = try {
                    val response = graphQLRepository.loadQueryVideo(networkLibrary, gqlHeaders, videoId)
                    if (enableIntegrity) {
                        response.errors?.find { it.message == C.FAILED_INTEGRITY_CHECK }?.let {
                            integrity.emit("refresh")
                            return@launch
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
                    if (!helixHeaders[C.HEADER_TOKEN].isNullOrBlank()) {
                        try {
                            helixRepository.getVideos(
                                networkLibrary = networkLibrary,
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
                video.value = item to offset
            }
        }
    }

    fun saveVideoPosition(id: Long, position: Long) {
        viewModelScope.launch {
            playerRepository.saveVideoPosition(VideoPosition(id, position))
        }
    }

    suspend fun savePosition(id: Long, position: Long) {
        playerRepository.saveVideoPosition(VideoPosition(id, position))
    }

    fun saveOfflineVideoPosition(id: Int, position: Long) {
        viewModelScope.launch {
            offlineVideosRepository.updatePosition(id, position)
        }
    }

    fun loadClip(clipId: String?, networkLibrary: String?, gqlHeaders: Map<String, String>, helixHeaders: Map<String, String>, enableIntegrity: Boolean) {
        if (clip.value == null) {
            viewModelScope.launch {
                clip.value = try {
                    val response = graphQLRepository.loadQueryClip(networkLibrary, gqlHeaders, clipId!!)
                    if (enableIntegrity) {
                        response.errors?.find { it.message == C.FAILED_INTEGRITY_CHECK }?.let {
                            integrity.emit("refresh")
                            return@launch
                        }
                    }
                    response.data!!.clip?.let {
                        Clip(
                            id = clipId,
                            channelId = it.broadcaster?.id,
                            channelLogin = it.broadcaster?.login,
                            channelName = it.broadcaster?.displayName,
                            channelImageURL = it.broadcaster?.profileImageURL,
                            gameId = it.game?.id,
                            gameSlug = it.game?.slug,
                            gameName = it.game?.displayName,
                            title = it.title,
                            thumbnailURL = it.thumbnailURL,
                            createdAt = it.createdAt?.toString(),
                            durationSeconds = it.durationSeconds,
                            videoId = it.video?.id,
                            videoOffsetSeconds = if (it.videoOffsetSeconds != null && it.durationSeconds != null) {
                                max(it.videoOffsetSeconds - it.durationSeconds, 0)
                            } else {
                                it.videoOffsetSeconds
                            },
                            videoCreatedAt = it.video?.createdAt?.toString(),
                            videoAnimatedPreviewURL = it.video?.animatedPreviewURL,
                        )
                    }
                } catch (e: Exception) {
                    try {
                        val user = try {
                            graphQLRepository.loadClipData(networkLibrary, gqlHeaders, clipId).data?.clip
                        } catch (e: Exception) {
                            null
                        }
                        val clip = graphQLRepository.loadClipVideo(networkLibrary, gqlHeaders, clipId).also { response ->
                            if (enableIntegrity) {
                                response.errors?.find { it.message == C.FAILED_INTEGRITY_CHECK }?.let {
                                    integrity.emit("refresh")
                                    return@launch
                                }
                            }
                        }.data?.clip
                        Clip(
                            id = clipId,
                            channelId = user?.broadcaster?.id,
                            channelLogin = user?.broadcaster?.login,
                            channelName = user?.broadcaster?.displayName,
                            channelImageURL = user?.broadcaster?.profileImageURL,
                            durationSeconds = clip?.durationSeconds,
                            videoId = clip?.video?.id,
                            videoOffsetSeconds = (clip?.videoOffsetSeconds ?: user?.videoOffsetSeconds).let {
                                if (it != null && clip?.durationSeconds != null) {
                                    max(it - clip.durationSeconds, 0)
                                } else {
                                    it
                                }
                            },
                        )
                    } catch (e: Exception) {
                        if (!helixHeaders[C.HEADER_TOKEN].isNullOrBlank()) {
                            try {
                                helixRepository.getClips(
                                    networkLibrary = networkLibrary,
                                    headers = helixHeaders,
                                    ids = clipId?.let { listOf(it) }
                                ).data.firstOrNull()?.let {
                                    Clip(
                                        id = it.id,
                                        channelId = it.channelId,
                                        channelName = it.channelName,
                                        gameId = it.gameId,
                                        title = it.title,
                                        thumbnailURL = it.thumbnailURL,
                                        createdAt = it.createdAt,
                                        viewCount = it.viewCount,
                                        durationSeconds = it.duration?.toInt(),
                                        videoId = it.videoId,
                                        videoOffsetSeconds = if (it.vodOffset != null && it.duration != null) {
                                            max(it.vodOffset - it.duration.toInt(), 0)
                                        } else {
                                            it.vodOffset
                                        },
                                    )
                                }
                            } catch (e: Exception) {
                                null
                            }
                        } else null
                    }
                }
            }
        }
    }

    fun loadUser(login: String?, networkLibrary: String?, gqlHeaders: Map<String, String>, helixHeaders: Map<String, String>, enableIntegrity: Boolean) {
        if (user.value == null) {
            viewModelScope.launch {
                user.value = try {
                    val response = graphQLRepository.loadQueryUser(networkLibrary, gqlHeaders, login = login)
                    if (enableIntegrity) {
                        response.errors?.find { it.message == C.FAILED_INTEGRITY_CHECK }?.let {
                            integrity.emit("refresh")
                            return@launch
                        }
                    }
                    response.data!!.user?.let {
                        User(
                            id = it.id,
                            login = it.login,
                            name = it.displayName,
                            profileImageURL = it.profileImageURL,
                        )
                    }
                } catch (e: Exception) {
                    if (!helixHeaders[C.HEADER_TOKEN].isNullOrBlank()) {
                        try {
                            helixRepository.getUsers(
                                networkLibrary = networkLibrary,
                                headers = helixHeaders,
                                logins = login?.let { listOf(it) }
                            ).data.firstOrNull()?.let {
                                User(
                                    id = it.id,
                                    login = it.login,
                                    name = it.displayName,
                                    profileImageURL = it.profileImageURL,
                                    type = it.type,
                                    broadcasterType = it.broadcasterType,
                                    createdAt = it.createdAt,
                                )
                            }
                        } catch (e: Exception) {
                            null
                        }
                    } else null
                }
            }
        }
    }

    fun loadGame(gameSlug: String? = null, gameName: String? = null, tag: String?, networkLibrary: String?, gqlHeaders: Map<String, String>, helixHeaders: Map<String, String>, enableIntegrity: Boolean) {
        if (game.value == null) {
            viewModelScope.launch {
                game.value = try {
                    val response = graphQLRepository.loadQueryGame(
                        networkLibrary = networkLibrary,
                        headers = gqlHeaders,
                        slug = gameSlug,
                        name = gameName.takeIf { gameSlug.isNullOrBlank() },
                    )
                    if (enableIntegrity) {
                        response.errors?.find { it.message == C.FAILED_INTEGRITY_CHECK }?.let {
                            integrity.emit("refresh")
                            return@launch
                        }
                    }
                    response.data!!.game?.let {
                        Game(
                            id = it.id,
                            slug = it.slug,
                            name = it.displayName,
                            boxArtURL = it.boxArtURL,
                        )
                    }
                } catch (e: Exception) {
                    if (!helixHeaders[C.HEADER_TOKEN].isNullOrBlank() && !gameName.isNullOrBlank()) {
                        try {
                            helixRepository.getGames(
                                networkLibrary = networkLibrary,
                                headers = helixHeaders,
                                names = listOf(gameName)
                            ).data.firstOrNull()?.let {
                                Game(
                                    id = it.id,
                                    name = it.name,
                                    boxArtURL = it.boxArtURL,
                                )
                            }
                        } catch (e: Exception) {
                            null
                        }
                    } else null
                } to tag
            }
        }
    }

    fun loadTag(tagId: String, networkLibrary: String?, gqlHeaders: Map<String, String>, enableIntegrity: Boolean) {
        if (tag.value == null) {
            viewModelScope.launch {
                tag.value = try {
                    val response = graphQLRepository.loadQueryTag(networkLibrary, gqlHeaders, tagId)
                    if (enableIntegrity) {
                        response.errors?.find { it.message == C.FAILED_INTEGRITY_CHECK }?.let {
                            integrity.emit("refresh")
                            return@launch
                        }
                    }
                    response.data!!.contentTag?.let {
                        Tag(
                            id = tagId,
                            name = it.localizedName,
                        )
                    }
                } catch (e: Exception) {
                    try {
                        val response = graphQLRepository.loadTag(networkLibrary, gqlHeaders, tagId)
                        if (enableIntegrity) {
                            response.errors?.find { it.message == C.FAILED_INTEGRITY_CHECK }?.let {
                                integrity.emit("refresh")
                                return@launch
                            }
                        }
                        response.data!!.contentTag.let {
                            Tag(
                                id = tagId,
                                name = it.localizedName,
                            )
                        }
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }
    }

    fun validate(networkLibrary: String?, gqlHeaders: Map<String, String>, gqlWebClientId: String?, gqlWebToken: String?, helixHeaders: Map<String, String>, accountId: String?, accountLogin: String?, activity: Activity) {
        viewModelScope.launch {
            try {
                val helixToken = helixHeaders[C.HEADER_TOKEN]
                if (!helixToken.isNullOrBlank()) {
                    val response = authRepository.validate(networkLibrary, helixToken)
                    if (response.clientId.isNotBlank() && response.clientId == helixHeaders[C.HEADER_CLIENT_ID]) {
                        if ((!response.userId.isNullOrBlank() && response.userId != accountId) || (!response.login.isNullOrBlank() && response.login != accountLogin)) {
                            activity.tokenPrefs().edit {
                                putString(C.USER_ID, response.userId?.takeIf { it.isNotBlank() } ?: accountId)
                                putString(C.USERNAME, response.login?.takeIf { it.isNotBlank() } ?: accountLogin)
                            }
                        }
                    } else {
                        throw IllegalStateException("401")
                    }
                }
                val gqlToken = gqlHeaders[C.HEADER_TOKEN]
                if (!gqlToken.isNullOrBlank()) {
                    val response = authRepository.validate(networkLibrary, gqlToken)
                    if (response.clientId.isNotBlank() && (response.clientId == gqlHeaders[C.HEADER_CLIENT_ID] || response.clientId == gqlWebClientId)) {
                        if ((!response.userId.isNullOrBlank() && response.userId != accountId) || (!response.login.isNullOrBlank() && response.login != accountLogin)) {
                            activity.tokenPrefs().edit {
                                putString(C.USER_ID, response.userId?.takeIf { it.isNotBlank() } ?: accountId)
                                putString(C.USERNAME, response.login?.takeIf { it.isNotBlank() } ?: accountLogin)
                            }
                        }
                    } else {
                        throw IllegalStateException("401")
                    }
                }
                if (!gqlWebToken.isNullOrBlank() && gqlWebToken != gqlToken) {
                    val response = authRepository.validate(networkLibrary, gqlWebToken)
                    if (response.clientId.isNotBlank() && response.clientId == gqlWebClientId) {
                        if ((!response.userId.isNullOrBlank() && response.userId != accountId) || (!response.login.isNullOrBlank() && response.login != accountLogin)) {
                            activity.tokenPrefs().edit {
                                putString(C.USER_ID, response.userId?.takeIf { it.isNotBlank() } ?: accountId)
                                putString(C.USERNAME, response.login?.takeIf { it.isNotBlank() } ?: accountLogin)
                            }
                        }
                    } else {
                        throw IllegalStateException("401")
                    }
                }
            } catch (e: Exception) {
                if (e is IllegalStateException && e.message == "401") {
                    Toast.makeText(activity, R.string.token_expired, Toast.LENGTH_LONG).show()
                    (activity as? MainActivity)?.logoutResultLauncher?.launch(Intent(activity, LoginActivity::class.java))
                }
            }
        }
        TwitchApiHelper.checkedValidation = true
    }

    fun checkUpdates(networkLibrary: String?, url: String, lastChecked: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            updateUrl.emit(
                try {
                    val response = when {
                        networkLibrary == C.HTTP_ENGINE && httpEngine.value != null -> @SuppressLint("NewApi") {
                            val response = suspendCancellableCoroutine { continuation ->
                                val timeout = NetworkUtils.HttpEngineTimeout()
                                val request = httpEngine.value!!.newUrlRequestBuilder(
                                    url,
                                    cronetExecutor.value,
                                    NetworkUtils.ByteArrayUrlCallback(continuation, timeout)
                                ).build()
                                timeout.start(request, continuation)
                                request.start()
                                continuation.invokeOnCancellation {
                                    request.cancel()
                                    timeout.stop()
                                }
                            }
                            json.decodeFromString<JsonObject>(response.body.decodeToString())
                        }
                        networkLibrary == C.CRONET && cronetEngine.value != null -> {
                            val response = suspendCancellableCoroutine { continuation ->
                                val timeout = NetworkUtils.CronetTimeout()
                                val request = cronetEngine.value!!.newUrlRequestBuilder(
                                    url,
                                    NetworkUtils.ByteArrayCronetCallback(continuation, timeout),
                                    cronetExecutor.value
                                ).build()
                                timeout.start(request, continuation)
                                request.start()
                                continuation.invokeOnCancellation {
                                    request.cancel()
                                    timeout.stop()
                                }
                            }
                            json.decodeFromString<JsonObject>(response.body.decodeToString())
                        }
                        else -> {
                            okHttpClient.value.newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                                json.decodeFromString<JsonObject>(response.body.string())
                            }
                        }
                    }
                    response["assets"]?.jsonArray?.find {
                        it.jsonObject.getValue("content_type").jsonPrimitive.contentOrNull == "application/vnd.android.package-archive"
                    }?.jsonObject?.let { obj ->
                        obj.getValue("updated_at").jsonPrimitive.contentOrNull?.let {
                            Instant.parseOrNull(it)?.toEpochMilliseconds()?.takeIf { ms -> ms > 0 }
                        }?.let {
                            if (it > lastChecked) {
                                updateSize = obj["size"]?.jsonPrimitive?.longOrNull
                                updateNotes = response["body"]?.jsonPrimitive?.contentOrNull
                                obj.getValue("browser_download_url").jsonPrimitive.contentOrNull
                            } else null
                        }
                    }
                } catch (e: Exception) {
                    null
                }
            )
        }
        TwitchApiHelper.checkedUpdates = true
    }

    fun downloadUpdate(networkLibrary: String?, url: String) {
        updateJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val progressListener = NetworkUtils.ProgressListener { bytesRead ->
                    runBlocking {
                        updateProgress.emit(bytesRead)
                    }
                }
                val response = when {
                    networkLibrary == C.HTTP_ENGINE && httpEngine.value != null -> @SuppressLint("NewApi") {
                        val response = suspendCancellableCoroutine { continuation ->
                            val timeout = NetworkUtils.HttpEngineTimeout()
                            val request = httpEngine.value!!.newUrlRequestBuilder(
                                url,
                                cronetExecutor.value,
                                NetworkUtils.ByteArrayUrlCallback(continuation, timeout, progressListener)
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
                    networkLibrary == C.CRONET && cronetEngine.value != null -> {
                        val response = suspendCancellableCoroutine { continuation ->
                            val timeout = NetworkUtils.CronetTimeout()
                            val request = cronetEngine.value!!.newUrlRequestBuilder(
                                url,
                                NetworkUtils.ByteArrayCronetCallback(continuation, timeout, progressListener),
                                cronetExecutor.value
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
                        okHttpClient.value.newBuilder().apply {
                            addNetworkInterceptor(NetworkUtils.ProgressInterceptor(progressListener))
                        }.build().newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                            if (response.isSuccessful) {
                                response.body.bytes()
                            } else null
                        }
                    }
                }
                if (response != null && response.isNotEmpty()) {
                    val packageInstaller = applicationContext.packageManager.packageInstaller
                    val sessionId = packageInstaller.createSession(
                        PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                            // Android 12+: once Xtra TV has installed an update itself, later updates
                            // install without asking (the first one still asks).
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                            }
                        }
                    )
                    val session = packageInstaller.openSession(sessionId)
                    session.openWrite("package", 0, response.size.toLong()).use {
                        it.write(response)
                    }
                    session.commit(
                        PendingIntent.getActivity(
                            applicationContext,
                            0,
                            Intent(applicationContext, MainActivity::class.java).apply {
                                setAction(MainActivity.INTENT_INSTALL_UPDATE)
                            },
                            PendingIntent.FLAG_MUTABLE
                        ).intentSender
                    )
                    session.close()
                }
            } catch (e: Exception) {

            }
            closeUpdateDialog.emit(true)
        }
    }

    fun deleteOldImages() {
        viewModelScope.launch(Dispatchers.IO) {
            localChannelFollowsRepository.deleteOldImages()
        }
    }

    companion object {
        val MainViewModelFactory = viewModelFactory {
            initializer {
                val application = (this[APPLICATION_KEY] as XtraApp)
                val xtraModule = application.xtraModule
                MainViewModel(application.applicationContext, xtraModule.graphQLRepository, xtraModule.helixRepository, xtraModule.playerRepository, xtraModule.offlineVideosRepository, xtraModule.localChannelFollowsRepository, xtraModule.authRepository, xtraModule.httpEngine, xtraModule.cronetEngine, xtraModule.cronetExecutor, xtraModule.okHttpClient, xtraModule.json)
            }
        }
    }
}
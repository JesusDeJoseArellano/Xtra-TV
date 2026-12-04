package com.github.andreyasadchy.xtra.tv

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

/**
 * Answers the app's network requests during the TV tests, so they need neither Twitch nor a
 * login: every followed channel (see [TvRemoteTest]) is live with a made-up stream. Everything
 * else Twitch would answer fails like an unreachable server would, which the app has to handle
 * anyway (no stream actually plays).
 */
object FakeTwitch : Interceptor {

    const val CHANNELS = 30
    fun channelId(index: Int) = (1000 + index).toString()
    fun channelName(index: Int) = "Test Channel $index"

    /** Requests seen, for failure messages. */
    val seen: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val body = request.body?.let { requestBody -> Buffer().also { requestBody.writeTo(it) }.readUtf8() }.orEmpty()
        seen.add("${request.url.host}${request.url.encodedPath} ${if (isUsersStream(body)) "[UsersStream]" else body.take(80)}")
        val json = when {
            // The app sends queries without their name ("query null(...)"), so they're recognised by content
            request.url.host == "gql.twitch.tv" && isUsersStream(body) -> usersStream(body)
            request.url.host == "gql.twitch.tv" -> """{"data":null,"errors":[{"message":"not available in tests"}]}"""
            else -> null
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(if (json != null) 200 else 404)
            .message(if (json != null) "OK" else "Not Found")
            .body((json ?: "").toResponseBody("application/json".toMediaType()))
            .build()
    }

    private fun isUsersStream(body: String): Boolean {
        return body.contains("users(ids:") && body.contains("viewersCount") && body.contains("broadcastSettings")
    }

    /** The UsersStream query for the followed channels: all of them live. */
    private fun usersStream(body: String): String {
        val ids = Regex("\"ids\"\\s*:\\s*\\[([^\\]]*)]").find(body)?.groupValues?.get(1)
            ?.split(',')?.map { it.trim().trim('"') }?.filter { it.isNotEmpty() }
            .orEmpty()
        val users = ids.joinToString(",") { id ->
            val index = (id.toIntOrNull() ?: 1000) - 1000
            """{"displayName":"${channelName(index)}","id":"$id","login":"testchannel$index","profileImageURL":null,""" +
                """"stream":{"broadcaster":{"broadcastSettings":{"title":"Test stream $index"}},"createdAt":"2026-12-03T00:00:00Z",""" +
                """"freeformTags":[],"game":{"displayName":"Test Game","id":"1","slug":"test-game"},"id":"s$id","previewImageURL":null,""" +
                """"viewersCount":${10_000 - index}}}"""
        }
        return """{"data":{"users":[$users]}}"""
    }
}

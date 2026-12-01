package com.github.andreyasadchy.xtra.player.adfilter

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayOutputStream

/**
 * Passes Twitch live playlists through [TwitchAdFilter]; everything else (video segments)
 * goes straight to [upstream]. If filtering fails, the original playlist is used.
 */
@OptIn(UnstableApi::class)
class AdFilterDataSource(
    private val upstream: DataSource,
    private val filter: TwitchAdFilter,
) : DataSource {

    private var data: ByteArray? = null
    private var readPosition = 0
    private var uri: Uri? = null
    private var headers: Map<String, List<String>> = emptyMap()
    private var passThrough = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val kind = playlistKind(dataSpec.uri)
        if (kind == NONE || dataSpec.position != 0L || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) {
            passThrough = true
            return upstream.open(dataSpec)
        }
        passThrough = false
        val bytes = try {
            upstream.open(dataSpec)
            headers = upstream.responseHeaders
            uri = upstream.uri ?: dataSpec.uri
            readAll()
        } finally {
            upstream.close()
        }
        val url = dataSpec.uri.toString()
        val output = try {
            val text = String(bytes, Charsets.UTF_8)
            if (kind == MULTIVARIANT) {
                filter.onMultivariantPlaylist(text, url)
                bytes
            } else {
                filter.onMediaPlaylist(text, url).toByteArray(Charsets.UTF_8)
            }
        } catch (e: Exception) {
            bytes
        }
        data = output
        readPosition = 0
        return output.size.toLong()
    }

    private fun readAll(): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = upstream.read(buffer, 0, buffer.size)
            if (read == C.RESULT_END_OF_INPUT) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (passThrough) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        val bytes = data ?: return C.RESULT_END_OF_INPUT
        val remaining = bytes.size - readPosition
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val count = minOf(length, remaining)
        System.arraycopy(bytes, readPosition, buffer, offset, count)
        readPosition += count
        return count
    }

    override fun getUri(): Uri? = if (passThrough) upstream.uri else uri

    override fun getResponseHeaders(): Map<String, List<String>> = if (passThrough) upstream.responseHeaders else headers

    override fun close() {
        if (passThrough) {
            passThrough = false
            upstream.close()
        }
        data = null
        uri = null
        headers = emptyMap()
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val filter: TwitchAdFilter,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = AdFilterDataSource(upstreamFactory.createDataSource(), filter)
    }

    companion object {
        private const val NONE = 0
        private const val MULTIVARIANT = 1
        private const val MEDIA = 2

        private fun playlistKind(uri: Uri): Int {
            val host = uri.host ?: return NONE
            val path = uri.path ?: return NONE
            if (!host.endsWith("ttvnw.net") || !path.endsWith(".m3u8")) return NONE
            return if (host.startsWith("usher.")) MULTIVARIANT else MEDIA
        }
    }
}

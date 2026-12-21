package com.github.andreyasadchy.xtra.player.adfilter

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.github.andreyasadchy.xtra.player.adblock.ReplayPlaylists
import java.io.ByteArrayOutputStream

/**
 * Loads a replay's multivariant playlist through [removeAds]; everything else goes straight to
 * [upstream]. If [removeAds] returns null or fails, Twitch's playlist is used as it is.
 *
 * @param removeAds only called for a playlist with ads stitched into the video, on a loader thread
 */
@OptIn(UnstableApi::class)
class ReplayDataSource(
    private val upstream: DataSource,
    private val removeAds: (master: String) -> String?,
) : DataSource {

    private var data: ByteArray? = null
    private var readPosition = 0
    private var uri: Uri? = null
    private var headers: Map<String, List<String>> = emptyMap()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        data = null
        if (!ReplayPlaylists.isReplayMaster(dataSpec.uri.host, dataSpec.uri.path) || dataSpec.position != 0L) {
            return upstream.open(dataSpec)
        }
        val bytes = try {
            upstream.open(dataSpec)
            headers = upstream.responseHeaders
            uri = upstream.uri ?: dataSpec.uri
            readAll()
        } finally {
            upstream.close()
        }
        val output = try {
            val text = String(bytes, Charsets.UTF_8)
            if (ReplayPlaylists.hasStitchedAds(text)) removeAds(text)?.toByteArray(Charsets.UTF_8) else null
        } catch (e: Exception) {
            null
        } ?: bytes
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
        val bytes = data ?: return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        val count = minOf(length, bytes.size - readPosition)
        if (count <= 0) return C.RESULT_END_OF_INPUT
        System.arraycopy(bytes, readPosition, buffer, offset, count)
        readPosition += count
        return count
    }

    override fun getUri(): Uri? = if (data == null) upstream.uri else uri

    override fun getResponseHeaders(): Map<String, List<String>> = if (data == null) upstream.responseHeaders else headers

    override fun close() {
        if (data == null) upstream.close()
        data = null
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val removeAds: (master: String) -> String?,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = ReplayDataSource(upstreamFactory.createDataSource(), removeAds)
    }
}

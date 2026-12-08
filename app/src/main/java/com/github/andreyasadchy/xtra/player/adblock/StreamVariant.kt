package com.github.andreyasadchy.xtra.player.adblock

/**
 * One quality listed in a multivariant (master) playlist. Shared by both ad blocking methods,
 * so a change in how Twitch lists its qualities only needs handling here.
 */
class StreamVariant(
    /** Twitch's name for the quality (`VIDEO`), e.g. "1080p60", "chunked", "audio_only"; may be empty. */
    val name: String,
    val bandwidth: Long,
    /** "1920x1080", or null for audio only. */
    val resolution: String?,
    val frameRate: String?,
    val codecs: String?,
    /** The media playlist's absolute URL. */
    val url: String,
) {
    /** Width × height, or 0 if unknown. */
    val pixels: Int = resolution?.split('x')?.takeIf { it.size == 2 }?.let { (w, h) -> (w.toIntOrNull() ?: 0) * (h.toIntOrNull() ?: 0) } ?: 0

    /** "avc", "hevc" or "av1", from [codecs]; null if unknown. */
    val codecFamily: String? = codecFamily(codecs)

    /** Identifies the quality across sessions: name and codec (an H.264 and an HEVC variant can share a name). */
    val key: String get() = name.ifEmpty { resolution ?: url.substringBefore('?') } + "/" + (codecFamily ?: "")

    companion object {
        /** The qualities of a multivariant playlist, in its order, with URLs resolved against [baseUrl]. */
        fun parse(text: String, baseUrl: String): List<StreamVariant> {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val result = ArrayList<StreamVariant>()
            lines.forEachIndexed { index, line ->
                if (!line.startsWith("#EXT-X-STREAM-INF:")) return@forEachIndexed
                val uri = lines.getOrNull(index + 1)?.takeUnless { it.startsWith("#") } ?: return@forEachIndexed
                result.add(
                    StreamVariant(
                        name = TwitchPlaylist.attribute(line, "VIDEO").orEmpty(),
                        bandwidth = TwitchPlaylist.attribute(line, "BANDWIDTH")?.toLongOrNull() ?: 0L,
                        resolution = TwitchPlaylist.attribute(line, "RESOLUTION"),
                        frameRate = TwitchPlaylist.attribute(line, "FRAME-RATE"),
                        codecs = TwitchPlaylist.attribute(line, "CODECS"),
                        url = TwitchPlaylist.resolve(baseUrl, uri),
                    )
                )
            }
            return result
        }

        /** "avc", "hevc" or "av1" for an HLS `CODECS` value; null if none of them. */
        fun codecFamily(codecs: String?): String? {
            codecs ?: return null
            for (codec in codecs.split(',')) {
                val c = codec.trim().lowercase()
                when {
                    c.startsWith("avc1") || c.startsWith("avc3") -> return "avc"
                    c.startsWith("hvc1") || c.startsWith("hev1") -> return "hevc"
                    c.startsWith("av01") -> return "av1"
                }
            }
            return null
        }
    }
}

package com.github.andreyasadchy.xtra.ui.player

import android.content.Context
import android.os.SystemClock
import com.github.andreyasadchy.xtra.model.ui.Stream
import com.github.andreyasadchy.xtra.ui.main.TvFollowedStreams

/**
 * Channel up / down on the TV remote: steps through the live followed channels, in the same
 * order as Following › Live.
 */
object FollowedChannelSwitcher {

    private const val CACHE_MS = 60_000L

    /** The list, kept briefly across player instances so repeated presses don't reload it. */
    @Volatile
    private var cache: Pair<Long, List<Stream>>? = null

    /**
     * The live followed channels, from the cache if it's recent. If loading fails, the last list
     * (however old) is used and nothing is cached, so the next press tries again.
     */
    suspend fun liveFollowed(context: Context): List<Stream> {
        val cached = cache
        cached?.takeIf { SystemClock.elapsedRealtime() - it.first < CACHE_MS }?.let { return it.second }
        val loaded = TvFollowedStreams.load(context) ?: return cached?.second ?: emptyList()
        cache = SystemClock.elapsedRealtime() to loaded
        return loaded
    }

    /**
     * The channel [step] places after the one playing (negative: before), wrapping around. If the
     * one playing isn't in the list, the first (up) or last (down). Null if there is no other.
     */
    fun <T> next(items: List<T>, isPlaying: (T) -> Boolean, step: Int): T? {
        val index = items.indexOfFirst(isPlaying)
        return when {
            items.isEmpty() -> null
            index == -1 -> if (step > 0) items.first() else items.last()
            items.size == 1 -> null
            else -> items[(index + step).mod(items.size)]
        }
    }

    /** The channels Channel up and Channel down would switch to, without repeats, to get ready ahead. */
    fun <T> neighbours(items: List<T>, isPlaying: (T) -> Boolean): List<T> {
        if (items.size < 2) return emptyList()
        return listOfNotNull(next(items, isPlaying, 1), next(items, isPlaying, -1)).distinct()
    }
}

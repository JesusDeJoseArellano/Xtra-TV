package com.github.andreyasadchy.xtra.ui.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * Keeps live chat in step with the video, so chat doesn't spoil what's about to happen on screen.
 *
 * The video runs behind the broadcast (Twitch's own delay, the buffer, ad blocking), while chat
 * arrives as it's sent. The player reports how far behind live it is ([videoBehindMs]), and chat
 * is held back by that much, minus [CHATTER_LEAD_MS]: chatters watch with a delay of their own,
 * so a message about something is never sent the instant it happens.
 */
object ChatSync {
    /** Chatters on Twitch's low latency player see the stream about this far behind the broadcast. */
    const val CHATTER_LEAD_MS = 2_000L

    /** Never hold chat back longer than this (a long pause, or a wrong clock on the TV). */
    const val MAX_DELAY_MS = 30_000L

    /** How far the video playing now is behind the broadcast, in ms; 0 when nothing live is playing. */
    @Volatile
    var videoBehindMs: Long = 0L

    /** How long to hold chat back for a video this far behind live. */
    fun chatDelayFor(videoBehindMs: Long): Long {
        if (videoBehindMs <= 0L) return 0L
        return (videoBehindMs - CHATTER_LEAD_MS).coerceIn(0L, MAX_DELAY_MS)
    }

    /** The delay for chat right now. */
    fun currentChatDelay(): Long = chatDelayFor(videoBehindMs)
}

/**
 * Runs live chat events in the order they arrived, each once [delayMs] has passed since it arrived.
 * The delay is read again while waiting, so jumping back to live releases held messages straight away.
 */
class ChatDelayQueue(
    scope: CoroutineScope,
    private val delayMs: () -> Long,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private class Item(val receivedAt: Long, val block: suspend () -> Unit)

    private val items = Channel<Item>(Channel.UNLIMITED)

    private val job: Job = scope.launch(dispatcher) {
        for (item in items) {
            while (true) {
                val wait = item.receivedAt + delayMs() - clock()
                if (wait <= 0L) break
                delay(min(wait, RECHECK_MS))
            }
            try {
                item.block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
            }
        }
    }

    fun post(block: suspend () -> Unit) {
        items.trySend(Item(clock(), block))
    }

    /** Drops everything still waiting (the chat was closed or the channel changed). */
    fun close() {
        items.close()
        job.cancel()
    }

    private companion object {
        const val RECHECK_MS = 250L
    }
}

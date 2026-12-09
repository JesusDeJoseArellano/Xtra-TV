package com.github.andreyasadchy.xtra.ui.chat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

class ChatSyncTest {

    @Test
    fun chatWaitsForTheVideoMinusTheChattersOwnDelay() {
        assertEquals(0L, ChatSync.chatDelayFor(0L))
        assertEquals(0L, ChatSync.chatDelayFor(-500L))
        assertEquals(0L, ChatSync.chatDelayFor(1_500L)) // video nearly live: no wait
        assertEquals(6_000L, ChatSync.chatDelayFor(8_000L))
        assertEquals(ChatSync.MAX_DELAY_MS, ChatSync.chatDelayFor(10 * 60_000L)) // long pause or wrong clock
    }

    @Test
    fun eventsRunInOrderOnceTheirDelayHasPassed() = runBlocking {
        val clock = AtomicLong(0L)
        var delayMs = 5_000L
        val ran = Collections.synchronizedList(mutableListOf<String>())
        val queue = ChatDelayQueue(this, { delayMs }, { clock.get() }, Dispatchers.Default)
        queue.post { ran.add("a") }
        clock.set(1_000L)
        queue.post { ran.add("b") }
        delay(300)
        assertTrue(ran.isEmpty())

        clock.set(5_000L) // "a" is due, "b" isn't yet
        delay(600)
        assertEquals(listOf("a"), ran.toList())

        clock.set(6_000L)
        delay(600)
        assertEquals(listOf("a", "b"), ran.toList())
        queue.close()
    }

    @Test
    fun jumpingBackToLiveReleasesHeldMessages() = runBlocking {
        val clock = AtomicLong(0L)
        var delayMs = 20_000L
        val ran = Collections.synchronizedList(mutableListOf<Int>())
        val queue = ChatDelayQueue(this, { delayMs }, { clock.get() }, Dispatchers.Default)
        repeat(3) { i -> queue.post { ran.add(i) } }
        delay(300)
        assertTrue(ran.isEmpty())
        delayMs = 0L
        delay(600)
        assertEquals(listOf(0, 1, 2), ran.toList())
        queue.close()
    }

    @Test
    fun closingDropsWhatIsStillWaiting() = runBlocking {
        val ran = Collections.synchronizedList(mutableListOf<Int>())
        val queue = ChatDelayQueue(this, { 60_000L }, { 0L }, Dispatchers.Default)
        queue.post { ran.add(1) }
        queue.close()
        delay(400)
        assertTrue(ran.isEmpty())
    }

    @Test
    fun aFailingEventDoesNotStopTheOthers() = runBlocking {
        val ran = Collections.synchronizedList(mutableListOf<Int>())
        val queue = ChatDelayQueue(this, { 0L }, { 0L }, Dispatchers.Default)
        queue.post { error("bad message") }
        queue.post { ran.add(2) }
        delay(400)
        assertEquals(listOf(2), ran.toList())
        queue.close()
    }
}

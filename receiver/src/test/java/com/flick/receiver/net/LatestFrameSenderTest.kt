package com.flick.receiver.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class LatestFrameSenderTest {

    /** A socket whose sends complete only while [open]; a closed gate is a phone that stopped reading. */
    private class Socket {
        val sent = mutableListOf<String>()
        val inFlight = AtomicInteger()
        var open = true
        private var gate = CompletableDeferred<Unit>()

        suspend fun send(frame: String) {
            inFlight.incrementAndGet()
            try {
                while (!open) gate.await()
                sent += frame
            } finally {
                inFlight.decrementAndGet()
            }
        }

        fun stall() {
            open = false
            gate = CompletableDeferred()
        }

        fun drain() {
            open = true
            gate.complete(Unit)
        }
    }

    @Test
    fun `a healthy socket gets every frame in order`() = runTest {
        val socket = Socket()
        val sender = LatestFrameSender(this) { socket.send(it) }
        repeat(5) {
            sender.offer("s$it")
            runCurrent()
        }
        sender.close()
        advanceUntilIdle()
        assertEquals(listOf("s0", "s1", "s2", "s3", "s4"), socket.sent)
    }

    @Test
    fun `a stalled socket holds one frame in flight and only the newest waiting`() = runTest {
        val socket = Socket()
        val sender = LatestFrameSender(this) { socket.send(it) }
        socket.stall()
        sender.offer("first")
        runCurrent()
        // Ten minutes of a 10 Hz feed into a phone that stopped reading.
        repeat(6_000) {
            sender.offer("s$it")
            runCurrent()
            assertTrue(socket.inFlight.get() <= 1)
        }
        socket.drain()
        sender.close()
        advanceUntilIdle()
        assertEquals(listOf("first", "s5999"), socket.sent)
    }

    @Test
    fun `offering never suspends the feed`() = runTest {
        val socket = Socket()
        val sender = LatestFrameSender(this) { socket.send(it) }
        socket.stall()
        var offered = 0
        val feed = launch {
            repeat(1_000) {
                sender.offer("s$it")
                offered++
            }
        }
        runCurrent()
        assertTrue(feed.isCompleted)
        assertEquals(1_000, offered)
        socket.drain()
        sender.close()
        advanceUntilIdle()
    }

    @Test
    fun `cancelling the scope ends a writer stuck on a dead socket`() {
        val scope = TestScope(StandardTestDispatcher())
        val socket = Socket()
        val sender = LatestFrameSender(scope) { socket.send(it) }
        socket.stall()
        sender.offer("stuck")
        scope.runCurrent()
        assertEquals(1, socket.inFlight.get())
        scope.cancel()
        scope.runCurrent()
        assertEquals(0, socket.inFlight.get())
        assertTrue(socket.sent.isEmpty())
    }

    @Test
    fun `close lets the writer finish what it holds and end`() = runTest {
        val socket = Socket()
        val sender = LatestFrameSender(this) { socket.send(it) }
        socket.stall()
        sender.offer("a")
        runCurrent()
        sender.offer("b")
        sender.close()
        sender.offer("after close")
        socket.drain()
        advanceUntilIdle()
        assertEquals(listOf("a", "b"), socket.sent)
    }
}

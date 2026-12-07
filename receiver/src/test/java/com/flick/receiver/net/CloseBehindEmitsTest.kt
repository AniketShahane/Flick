package com.flick.receiver.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * The lease's `GOING_AWAY` close against the frames sent on the same socket, through the
 * primitives [ControlServer] builds its connection's terminal emit and close from. The emit
 * here has the production shape: a send under the per-connection lock.
 */
class CloseBehindEmitsTest {

    @Test fun theCloseWaitsForATerminalFrameStillBeingSent() = runTest {
        val lock = Mutex()
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val socketTakesIt = CompletableDeferred<Unit>()
        val emit: suspend (String) -> Unit = { payload -> lock.withLock { socketTakesIt.await(); sent += payload } }

        val terminal = launchInCallOrder { emit("stopped") }
        val close = launchBehindEmits(lock) { sent += "close" }
        testScheduler.advanceUntilIdle()
        assertTrue("the close overtook a frame still being sent", sent.isEmpty())
        assertFalse(close.isCompleted)

        socketTakesIt.complete(Unit)
        joinAll(terminal, close)
        assertEquals(listOf("stopped", "close"), sent)
    }

    @Test fun aFrameSentAfterTheCloseWaitsBehindIt() = runTest {
        val lock = Mutex()
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val socketTakesIt = CompletableDeferred<Unit>()
        val emit: suspend (String) -> Unit = { payload -> lock.withLock { socketTakesIt.await(); sent += payload } }

        val first = launchInCallOrder { emit("stopped") }
        val close = launchBehindEmits(lock) { sent += "close" }
        val late = launchInCallOrder { emit("state") }
        socketTakesIt.complete(Unit)
        joinAll(first, close, late)
        assertEquals(listOf("stopped", "close", "state"), sent)
    }

    /** Started from one thread onto a pool, as a terminal emit and a revoke are; never reordered. */
    @Test fun callOrderHoldsOnAThreadPool() = runBlocking {
        val pool = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            repeat(ROUNDS) { round ->
                val lock = Mutex()
                val sent = Collections.synchronizedList(mutableListOf<String>())
                val emit: suspend (String) -> Unit = { payload -> lock.withLock { yield(); sent += payload } }
                val terminal = pool.launchInCallOrder { emit("stopped") }
                val close = pool.launchBehindEmits(lock) { sent += "close" }
                joinAll(terminal, close)
                assertEquals("round $round", listOf("stopped", "close"), sent)
            }
        } finally {
            pool.cancel()
        }
    }

    /** What stopLocked does: a peer that stopped reading holds the lock, and the stop still moves on. */
    @Test fun aStalledSendCannotHoldTheStopPastTheHandoff() = runTest {
        val lock = Mutex()
        val emit: suspend (String) -> Unit = { lock.withLock { CompletableDeferred<Unit>().await() } }

        val stalled = launchInCallOrder { emit("stopped") }
        val close = launchBehindEmits(lock) { error("a close was sent behind a send that never finished") }
        val startMs = testScheduler.currentTime
        assertNull(withTimeoutOrNull(CLOSE_HANDOFF_MS) { close.join() })
        assertEquals(CLOSE_HANDOFF_MS, testScheduler.currentTime - startMs)

        // The engine stop cancels the session, and with it both.
        stalled.cancel()
        close.cancel()
        joinAll(stalled, close)
        assertFalse(lock.isLocked)
    }

    private companion object {
        const val ROUNDS = 2_000
    }
}

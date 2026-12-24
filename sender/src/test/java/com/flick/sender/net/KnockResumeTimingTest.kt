package com.flick.sender.net

import com.flick.sender.library.SilentResumeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A knock's dial-back must land inside the TV's grace (library contract §13.3). */
class KnockResumeTimingTest {
    private val tvId = "ABEiM0RVZneImaq7zN3u_w"

    private fun knock(knockHost: String?, knockFirst: Boolean) =
        ResumeCandidates.forKnock("10.0.0.88", 42421, tvId, knockHost, knockFirst).map { it.host to it.port }

    @Test fun aKnocksOwnResumeDialsWhereTheKnockCameFromFirst() {
        assertEquals(listOf("10.0.0.95" to 42421, "10.0.0.88" to 42421), knock("10.0.0.95", knockFirst = true))
        // The same host as stored is dialed once.
        assertEquals(listOf("10.0.0.88" to 42421), knock("10.0.0.88", knockFirst = true))
        assertEquals(listOf("10.0.0.88" to 42421), knock(null, knockFirst = true))
        // Not a private IPv4: never a candidate, whatever the order.
        assertEquals(listOf("10.0.0.88" to 42421), knock("8.8.8.8", knockFirst = true))
    }

    @Test fun otherResumesKeepTheStoredEndpointFirst() {
        assertEquals(listOf("10.0.0.88" to 42421, "10.0.0.95" to 42421), knock("10.0.0.95", knockFirst = false))
        assertTrue(SilentResumeRetry.knockFirst(SilentResumeKind.KNOCK))
        assertFalse(SilentResumeRetry.knockFirst(SilentResumeKind.PROMPT))
        assertFalse(SilentResumeRetry.knockFirst(SilentResumeKind.OPEN))
    }

    @Test fun onlyAKnocksResumeDialsOnTheShortWindowWithNoPause() {
        assertEquals(3_000L, SilentResumeRetry.openTimeoutMs(SilentResumeKind.KNOCK))
        assertEquals(0L, SilentResumeRetry.pauseMs(SilentResumeKind.KNOCK))
        for (kind in listOf(SilentResumeKind.OPEN, SilentResumeKind.PROMPT)) {
            assertEquals(ControlClient.OPEN_TIMEOUT_MS, SilentResumeRetry.openTimeoutMs(kind))
            assertEquals(ResumeRetryPolicy.RETRY_DELAY_MS, SilentResumeRetry.pauseMs(kind))
        }
    }

    @Test fun theWorstCaseKnockAnswerFitsTheTvsGrace() {
        // Liveness ping, two sweeps of two candidates, then the library handshake.
        val kind = SilentResumeKind.KNOCK
        val worstMs = ControlLiveness.PONG_TIMEOUT_MS +
            2 * 2 * SilentResumeRetry.openTimeoutMs(kind) + SilentResumeRetry.pauseMs(kind) +
            com.flick.sender.library.LibraryLink.HANDSHAKE_MS
        assertTrue("worst=$worstMs", worstMs < 30_000L)
    }
}

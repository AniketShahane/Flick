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

    @Test fun onlyAKnocksResumeConnectsOnTheShortWindow() {
        assertEquals(3_000L, SilentResumeRetry.connectTimeoutMs(SilentResumeKind.KNOCK))
        for (kind in listOf(SilentResumeKind.OPEN, SilentResumeKind.PROMPT)) {
            assertEquals(ControlClient.OPEN_TIMEOUT_MS, SilentResumeRetry.connectTimeoutMs(kind))
        }
    }

    @Test fun aKnocksResumePausesOnlyToLetAReleasedLinkSettle() {
        assertEquals(0L, SilentResumeRetry.pauseMs(SilentResumeKind.KNOCK, released = false))
        assertEquals(750L, SilentResumeRetry.pauseMs(SilentResumeKind.KNOCK, released = true))
        for (kind in listOf(SilentResumeKind.OPEN, SilentResumeKind.PROMPT)) {
            for (released in listOf(false, true)) {
                assertEquals(ResumeRetryPolicy.RETRY_DELAY_MS, SilentResumeRetry.pauseMs(kind, released))
            }
        }
    }

    @Test fun aTimeoutAfterTheTvAnsweredIsNotSilence() {
        assertTrue(PhoneDirectLink.provesUnheard(ControlClient.Result.TimedOut()))
        assertFalse(PhoneDirectLink.provesUnheard(ControlClient.Result.TimedOut(upgraded = true)))
    }

    // Two candidates a sweep (the knock's address and the stored one), two sweeps, the liveness
    // ping before them and the library handshake after. The TV's grace runs from its knock.
    private val kind = SilentResumeKind.KNOCK
    private val libraryMs = com.flick.sender.library.LibraryLink.HANDSHAKE_MS

    @Test fun aTvThatNeverAnswersIsGivenUpOnInsideACurrentTvsGrace() {
        // Every dial is silence, so each is cut at the connect window, and the first sweep's
        // silence releases the direct link (the settle pause). Not guaranteed: a TV that answers
        // every upgrade and then stalls every handshake, which costs up to OPEN_TIMEOUT_MS a dial.
        val worstMs = ControlLiveness.PONG_TIMEOUT_MS +
            2 * 2 * SilentResumeRetry.connectTimeoutMs(kind) + SilentResumeRetry.pauseMs(kind, released = true)
        assertTrue("worst=$worstMs", worstMs < 30_000L)
    }

    @Test fun aSecondSweepThatLinksStillLandsInsideACurrentTvsGrace() {
        // Sweep 1 all silence, then the second sweep's first dial answers and uses its whole
        // window, then the library handshake uses all of its own.
        val worstMs = ControlLiveness.PONG_TIMEOUT_MS +
            2 * SilentResumeRetry.connectTimeoutMs(kind) + SilentResumeRetry.pauseMs(kind, released = true) +
            ControlClient.OPEN_TIMEOUT_MS + libraryMs
        assertTrue("worst=$worstMs", worstMs < 30_000L)
    }

    @Test fun anOldTvsFifteenSecondGraceIsMetOnlyWhenTheKnocksAddressAnswers() {
        // An older TV grants only 15 s: enough for the first dial (to where the knock came from)
        // and the library, even each at its whole window, but not for a dial that is silence first.
        val firstDialMs = ControlLiveness.PONG_TIMEOUT_MS + ControlClient.OPEN_TIMEOUT_MS + libraryMs
        assertTrue("first=$firstDialMs", firstDialMs < 15_000L)
        val afterSilenceMs = firstDialMs + SilentResumeRetry.connectTimeoutMs(kind)
        assertTrue("afterSilence=$afterSilenceMs", afterSilenceMs > 15_000L)
    }
}

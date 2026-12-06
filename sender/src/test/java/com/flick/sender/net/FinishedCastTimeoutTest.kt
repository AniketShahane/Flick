package com.flick.sender.net

import com.flick.sender.model.PlaybackPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A film the TV has shown finished for ten unbroken minutes ends its cast, once. */
class FinishedCastTimeoutTest {
    private val minute = 60L * 1000L
    private val timeout = FinishedCastTimeout.TIMEOUT_MS
    private val endedAt = 1_000_000L

    private fun endedOn(castId: String = "a", atMs: Long = endedAt) =
        FinishedCastTimeout().apply { onConfirmed(castId, PlaybackPhase.ENDED, atMs) }

    @Test fun theTuningIsTenMinutes() {
        assertEquals(10 * minute, timeout)
    }

    @Test fun aFilmThatHasNotFinishedHasNoDeadline() {
        val policy = FinishedCastTimeout()
        for (phase in PlaybackPhase.entries.filter { it != PlaybackPhase.ENDED }) {
            policy.onConfirmed("a", phase, endedAt)
            assertNull(policy.deadlineMs("a"))
            assertNull(policy.takeExpiry("a", endedAt + 2 * timeout))
        }
    }

    @Test fun aFinishedFilmStartsTheCountdown() {
        assertEquals(endedAt + timeout, endedOn().deadlineMs("a"))
    }

    @Test fun moreFinishedFramesDoNotMoveTheDeadline() {
        val policy = endedOn()
        policy.onConfirmed("a", PlaybackPhase.ENDED, endedAt + 5 * minute)
        assertEquals(endedAt + timeout, policy.deadlineMs("a"))
    }

    @Test fun itExpiresAtExactlyTenMinutesAndNotBefore() {
        val policy = endedOn()
        assertNull(policy.takeExpiry("a", endedAt + timeout - 1))
        assertEquals(timeout, policy.takeExpiry("a", endedAt + timeout))
    }

    @Test fun aLateLookReportsHowLongTheFilmSatFinished() {
        assertEquals(timeout + 7 * minute, endedOn().takeExpiry("a", endedAt + timeout + 7 * minute))
    }

    @Test fun aReplayOrASeekBackResetsTheCountdown() {
        val policy = endedOn()
        policy.onConfirmed("a", PlaybackPhase.PLAYING, endedAt + 9 * minute)
        assertNull(policy.deadlineMs("a"))
        assertNull(policy.takeExpiry("a", endedAt + timeout))
    }

    @Test fun aSecondFinishStartsAFreshTenMinutes() {
        val policy = endedOn()
        policy.onConfirmed("a", PlaybackPhase.BUFFERING, endedAt + 9 * minute)
        val againAt = endedAt + 9 * minute + 30_000L
        policy.onConfirmed("a", PlaybackPhase.ENDED, againAt)
        assertEquals(againAt + timeout, policy.deadlineMs("a"))
        assertNull(policy.takeExpiry("a", endedAt + timeout))
        assertEquals(timeout, policy.takeExpiry("a", againAt + timeout))
    }

    @Test fun anotherCastDoesNotInheritTheCount() {
        val policy = endedOn("a")
        assertNull(policy.deadlineMs("b"))
        assertNull(policy.takeExpiry("b", endedAt + timeout))
        policy.onConfirmed("b", PlaybackPhase.ENDED, endedAt + 9 * minute)
        assertNull(policy.deadlineMs("a"))
        assertNull(policy.takeExpiry("b", endedAt + timeout))
        assertEquals(endedAt + 9 * minute + timeout, policy.deadlineMs("b"))
    }

    @Test fun clearingForgetsTheCount() {
        val policy = endedOn()
        policy.clear()
        assertNull(policy.deadlineMs("a"))
        assertNull(policy.takeExpiry("a", endedAt + timeout))
    }

    @Test fun itReportsExpiryOnce() {
        val policy = endedOn()
        assertEquals(timeout, policy.takeExpiry("a", endedAt + timeout))
        assertNull(policy.takeExpiry("a", endedAt + timeout + 1))
        assertNull(policy.deadlineMs("a"))
        policy.onConfirmed("a", PlaybackPhase.PLAYING, endedAt + timeout + minute)
        policy.onConfirmed("a", PlaybackPhase.ENDED, endedAt + timeout + 2 * minute)
        assertNull(policy.takeExpiry("a", endedAt + 3 * timeout))
    }
}

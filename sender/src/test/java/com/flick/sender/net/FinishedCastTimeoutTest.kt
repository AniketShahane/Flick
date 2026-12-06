package com.flick.sender.net

import com.flick.sender.model.PlaybackPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A film the TV keeps confirming finished for ten unbroken minutes ends its cast, once. */
class FinishedCastTimeoutTest {
    private val second = 1000L
    private val minute = 60L * second
    private val timeout = FinishedCastTimeout.TIMEOUT_MS
    private val gap = FinishedCastTimeout.GAP_MS
    private val t0 = 1_000_000L
    private val notEnded = PlaybackPhase.entries.filter { it != PlaybackPhase.ENDED }

    /** Confirms ENDED every [stepMs] from [fromMs] through [toMs], both included. */
    private fun FinishedCastTimeout.endedFrom(fromMs: Long, toMs: Long, castId: String = "a", stepMs: Long = second) {
        var atMs = fromMs
        while (atMs < toMs) {
            onConfirmed(castId, PlaybackPhase.ENDED, atMs)
            atMs += stepMs
        }
        onConfirmed(castId, PlaybackPhase.ENDED, toMs)
    }

    @Test fun theTuningIsTenMinutes() {
        assertEquals(10 * minute, timeout)
    }

    /** A TV resting in ENDED repeats it every ten seconds; that rhythm is never an outage. */
    @Test fun aRestingTvsEndedRhythmStillExpires() {
        assertEquals(true, gap >= 3 * RestPolicy.TV_RESTING_INTERVAL_MS)
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + minute)
        policy.endedFrom(t0 + minute, t0 + timeout, stepMs = RestPolicy.TV_RESTING_INTERVAL_MS)
        assertEquals(timeout, policy.takeExpiry("a", t0 + timeout))
    }

    @Test fun noPhaseButEndedEverExpires() {
        val policy = FinishedCastTimeout()
        var atMs = t0
        while (atMs <= t0 + 2 * timeout) {
            for (phase in notEnded) policy.onConfirmed("a", phase, atMs)
            assertNull(policy.takeExpiry("a", atMs))
            atMs += second
        }
    }

    @Test fun itExpiresAtExactlyTenMinutesAndNotOneMillisecondBefore() {
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + timeout - second)
        assertNull(policy.takeExpiry("a", t0 + timeout - 1))
        policy.onConfirmed("a", PlaybackPhase.ENDED, t0 + timeout)
        assertEquals(timeout, policy.takeExpiry("a", t0 + timeout))
    }

    @Test fun aLateLookReportsHowLongTheFilmSatEnded() {
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + timeout + 7 * minute)
        assertEquals(timeout + 7 * minute, policy.takeExpiry("a", t0 + timeout + 7 * minute))
    }

    @Test fun everyOtherPhaseAfterEndedStartsTheCountAfresh() {
        for (phase in notEnded) {
            val policy = FinishedCastTimeout()
            policy.endedFrom(t0, t0 + 9 * minute)
            policy.onConfirmed("a", phase, t0 + 9 * minute + second)
            val againAt = t0 + 9 * minute + 2 * second
            policy.endedFrom(againAt, t0 + timeout)
            assertNull(phase.name, policy.takeExpiry("a", t0 + timeout))
            policy.endedFrom(t0 + timeout + second, againAt + timeout)
            assertEquals(phase.name, timeout, policy.takeExpiry("a", againAt + timeout))
        }
    }

    @Test fun aSilenceLongerThanTheGapStartsTheCountAfresh() {
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + 5 * minute)
        val againAt = t0 + 5 * minute + gap + 1
        policy.endedFrom(againAt, t0 + timeout)
        assertNull(policy.takeExpiry("a", t0 + timeout))
        policy.endedFrom(t0 + timeout + second, againAt + timeout)
        assertEquals(timeout, policy.takeExpiry("a", againAt + timeout))
    }

    @Test fun aSilenceOfExactlyTheGapDoesNot() {
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + 5 * minute)
        policy.endedFrom(t0 + 5 * minute + gap, t0 + timeout)
        assertEquals(timeout, policy.takeExpiry("a", t0 + timeout))
    }

    @Test fun aStaleAskAnswersNothingAndDoesNotUseUpTheExpiry() {
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + timeout - second)
        val staleAt = t0 + timeout - second + gap + 1
        assertNull(policy.takeExpiry("a", staleAt))
        policy.endedFrom(staleAt, staleAt + timeout)
        assertEquals(timeout, policy.takeExpiry("a", staleAt + timeout))
    }

    @Test fun anotherCastDoesNotInheritTheCountNorUseUpItsExpiry() {
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + timeout)
        assertNull(policy.takeExpiry("b", t0 + timeout))
        assertEquals(timeout, policy.takeExpiry("a", t0 + timeout))

        val other = FinishedCastTimeout()
        other.endedFrom(t0, t0 + 9 * minute, castId = "a")
        other.endedFrom(t0 + 9 * minute + second, t0 + timeout, castId = "b")
        assertNull(other.takeExpiry("b", t0 + timeout))
        assertNull(other.takeExpiry("a", t0 + timeout))
        other.endedFrom(t0 + timeout + second, t0 + 9 * minute + second + timeout, castId = "b")
        assertEquals(timeout, other.takeExpiry("b", t0 + 9 * minute + second + timeout))
    }

    @Test fun itReportsExpiryOnce() {
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + timeout)
        assertEquals(timeout, policy.takeExpiry("a", t0 + timeout))
        policy.onConfirmed("a", PlaybackPhase.ENDED, t0 + timeout + second)
        assertNull(policy.takeExpiry("a", t0 + timeout + second))
        policy.onConfirmed("a", PlaybackPhase.PLAYING, t0 + timeout + 2 * second)
        policy.endedFrom(t0 + timeout + 3 * second, t0 + 3 * timeout)
        assertNull(policy.takeExpiry("a", t0 + 3 * timeout))
    }

    @Test fun afterAnExpiryClearingLetsTheSameCastExpireAgain() {
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + timeout)
        assertEquals(timeout, policy.takeExpiry("a", t0 + timeout))
        policy.clear()
        val againAt = t0 + timeout + second
        policy.endedFrom(againAt, againAt + timeout)
        assertEquals(timeout, policy.takeExpiry("a", againAt + timeout))
    }

    @Test fun afterAnExpiryANewCastCanExpire() {
        val policy = FinishedCastTimeout()
        policy.endedFrom(t0, t0 + timeout)
        assertEquals(timeout, policy.takeExpiry("a", t0 + timeout))
        val nextAt = t0 + timeout + second
        policy.endedFrom(nextAt, nextAt + timeout, castId = "b")
        assertEquals(timeout, policy.takeExpiry("b", nextAt + timeout))
    }
}

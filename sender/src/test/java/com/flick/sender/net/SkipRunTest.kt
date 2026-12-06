package com.flick.sender.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A ±10s run's leading edge, on virtual time.
 *
 * [Taps] composes [SkipRun], [SkipBurstTimer] and [SeekPolicy.skipTarget] exactly the way
 * [PlaybackSession] does — `skip`, `commitSkipBurst`, `scrubStart` and `loadMedia` — because
 * the session itself reads `SystemClock` and cannot run on a plain JVM. Each recorded seek
 * carries the virtual time it left at, so "at once" and "after the window" are asserted
 * rather than inferred.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SkipRunTest {

    @Test fun aSingleForwardTapSeeksAtOnceAndNothingFollows() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(+10_000L)
        runCurrent()
        assertEquals(listOf(0L to 610_000L), taps.seeks)

        letTheWindowElapse()

        assertEquals(listOf(0L to 610_000L), taps.seeks)
        assertFalse(taps.skipping)
    }

    @Test fun aForwardBurstLeadsAtOnceThenTrailsOnceForWhereTheTappingStopped() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        repeat(3) {
            taps.tap(+10_000L)
            advanceTimeBy(120L)
            runCurrent()
        }
        assertEquals(listOf(0L to 610_000L), taps.seeks)

        letTheWindowElapse()

        assertEquals(2, taps.seeks.size)
        assertEquals(630_000L, taps.seeks[1].second)
        // The trailing seek waits for the window measured from the LAST tap.
        assertEquals(240L + SeekPolicy.QUIET_WINDOW_MS, taps.seeks[1].first)
    }

    @Test fun aSingleBackTapStillWaitsTheWindowOut() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(-10_000L)
        advanceTimeBy(SeekPolicy.QUIET_WINDOW_MS - 1L)
        runCurrent()
        assertTrue(taps.seeks.isEmpty())

        advanceTimeBy(2L)
        runCurrent()

        assertEquals(listOf(SeekPolicy.QUIET_WINDOW_MS to 590_000L), taps.seeks)
    }

    @Test fun aBackBurstIsStillExactlyOneSeek() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        repeat(3) {
            taps.tap(-10_000L)
            advanceTimeBy(120L)
            runCurrent()
        }
        letTheWindowElapse()

        assertEquals(listOf(570_000L), taps.seeks.map { it.second })
    }

    /** Forward then back again: the head is back on the leading target, so nothing trails. */
    @Test fun aMixedRunThatReturnsToTheLeadingTargetSendsNoTrailingSeek() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(+10_000L)
        taps.tap(+10_000L)
        taps.tap(-10_000L)
        letTheWindowElapse()

        assertEquals(listOf(610_000L), taps.seeks.map { it.second })
    }

    @Test fun aMixedRunThatEndsElsewhereTrailsToWhereItEnded() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(+10_000L)
        taps.tap(-10_000L)
        taps.tap(-10_000L)
        letTheWindowElapse()

        assertEquals(listOf(610_000L, 590_000L), taps.seeks.map { it.second })
    }

    /** A back-opened run never leads, even when forward taps follow. */
    @Test fun aRunOpenedBackwardStaysCoalescedWhateverFollows() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(-10_000L)
        taps.tap(+10_000L)
        taps.tap(+10_000L)
        runCurrent()
        assertTrue(taps.seeks.isEmpty())

        letTheWindowElapse()

        assertEquals(listOf(610_000L), taps.seeks.map { it.second })
    }

    @Test fun aSecondForwardRunAfterTheFirstCommittedLeadsAgain() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(+10_000L)
        letTheWindowElapse()
        taps.tap(+10_000L)
        runCurrent()

        assertEquals(listOf(610_000L, 620_000L), taps.seeks.map { it.second })
    }

    @Test fun aTapUnderADragNeverLeads() = runTest {
        val taps = Taps(backgroundScope) { currentTime }
        taps.scrubStart()

        taps.tap(+10_000L)
        runCurrent()

        assertTrue(taps.seeks.isEmpty())
    }

    /** The leading seek already carries the head, so the drag's release owes nothing for it. */
    @Test fun aDragStartingAfterALeadingSeekOwesNothingForTheRun() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(+10_000L)
        assertFalse(taps.scrubStart())
        letTheWindowElapse()

        assertEquals(listOf(610_000L), taps.seeks.map { it.second })
    }

    @Test fun aDragStartingAfterTheHeadMovedOffTheLeadingSeekStillOwesTheSeek() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(+10_000L)
        taps.tap(+10_000L)

        assertTrue(taps.scrubStart())
        letTheWindowElapse()
        assertEquals(listOf(610_000L), taps.seeks.map { it.second })
    }

    @Test fun aDragStartingMidBackRunOwesTheSeekAsBefore() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(-10_000L)

        assertTrue(taps.scrubStart())
    }

    /** A run's trailing seek must never land against the next cast, and the next cast leads afresh. */
    @Test fun aNewCastDropsTheTrailingSeekAndItsFirstForwardTapLeads() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(+10_000L)
        taps.tap(+10_000L)
        taps.newCast(startMs = 0L)
        letTheWindowElapse()
        assertEquals(listOf(610_000L), taps.seeks.map { it.second })

        taps.tap(+10_000L)
        runCurrent()

        assertEquals(listOf(610_000L, 10_000L), taps.seeks.map { it.second })
    }

    @Test fun theLeadingSeekLandsOnceWithinReconcileAndNotOnTheBufferingFromPosition() {
        val run = SkipRun()
        run.tap(opensRun = true, deltaMs = 10_000L, targetMs = 610_000L, scrubbing = false)

        // A BUFFERING frame still carries the position the TV is seeking FROM.
        assertFalse(run.landedBy(600_000L))
        assertTrue(run.landedBy(610_000L + SeekPolicy.RECONCILE_MS))
        // Once per run: the caller settles its pending seek exactly once.
        assertFalse(run.landedBy(610_100L))
        assertTrue(run.leadingLanded)
    }

    @Test fun aBackRunHasNoLeadingSeekToLand() {
        val run = SkipRun()
        assertNull(run.tap(opensRun = true, deltaMs = -10_000L, targetMs = 590_000L, scrubbing = false))

        assertFalse(run.landedBy(590_000L))
        assertTrue(run.owes(590_000L))
    }

    @Test fun aTapThatDoesNotOpenARunNeverLeadsOrReplacesTheLeadingTarget() {
        val run = SkipRun()
        run.tap(opensRun = true, deltaMs = 10_000L, targetMs = 610_000L, scrubbing = false)

        assertNull(run.tap(opensRun = false, deltaMs = 10_000L, targetMs = 620_000L, scrubbing = false))
        assertEquals(610_000L, run.leadingTargetMs)
    }

    @Test fun closingTheRunForgetsTheLeadingSeek() {
        val run = SkipRun()
        run.tap(opensRun = true, deltaMs = 10_000L, targetMs = 610_000L, scrubbing = false)
        run.close()

        assertNull(run.leadingTargetMs)
        assertFalse(run.landedBy(610_000L))
    }

    private fun TestScope.letTheWindowElapse() {
        advanceTimeBy(SeekPolicy.QUIET_WINDOW_MS + 1L)
        runCurrent()
    }

    /** The session's composition of the three pieces, with the wire as a list. */
    private class Taps(scope: CoroutineScope, private val clock: () -> Long) {
        var head = 600_000L
        var skipping = false
        var scrubbing = false
        val seeks = mutableListOf<Pair<Long, Long>>()
        private val run = SkipRun()
        private val burst = SkipBurstTimer(scope) { commit() }

        fun tap(deltaMs: Long) {
            val opens = !skipping
            head = SeekPolicy.skipTarget(head, deltaMs, DURATION_MS)
            skipping = true
            run.tap(opens, deltaMs, head, scrubbing)?.let { seeks += clock() to it }
            burst.arm()
        }

        /** Returns whether the release owes the TV the run's seek. */
        fun scrubStart(): Boolean {
            burst.cancel()
            val owed = skipping && run.owes(head)
            run.close()
            skipping = false
            scrubbing = true
            return owed
        }

        fun newCast(startMs: Long) {
            burst.cancel()
            run.close()
            skipping = false
            scrubbing = false
            head = startMs
        }

        private fun commit() {
            if (!skipping) return
            skipping = false
            val owed = run.owes(head)
            run.close()
            if (owed) seeks += clock() to head
        }
    }

    private companion object {
        const val DURATION_MS = 7_200_000L
    }
}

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
        letTheSpacingElapse()
        taps.tap(+10_000L)
        runCurrent()

        assertEquals(listOf(610_000L, 620_000L), taps.seeks.map { it.second })
        assertEquals(taps.seeks[1].first, currentTime)
    }

    /** The TV reads two seeks inside its drag window as a drag, so a run never leads right after one. */
    @Test fun aForwardTapRightAfterATrailingSeekWaitsTheWindowOut() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.tap(-10_000L)
        letTheWindowElapse()
        val trailedAt = taps.seeks.single().first
        advanceTimeBy(100L)
        taps.tap(+10_000L)
        runCurrent()
        assertEquals(1, taps.seeks.size)

        letTheWindowElapse()

        assertEquals(listOf(590_000L, 600_000L), taps.seeks.map { it.second })
        assertTrue(taps.seeks[1].first - trailedAt >= SeekPolicy.QUIET_WINDOW_MS)
    }

    @Test fun aForwardTapRightAfterAnotherSeekDoesNotLead() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.otherSeek(300_000L)
        advanceTimeBy(SeekPolicy.LEADING_SEEK_SPACING_MS - 2L)
        taps.tap(+10_000L)
        runCurrent()
        assertEquals(listOf(300_000L), taps.seeks.map { it.second })

        letTheWindowElapse()
        assertEquals(listOf(300_000L, 310_000L), taps.seeks.map { it.second })
    }

    @Test fun aForwardTapOnceTheSpacingHasPassedLeads() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.otherSeek(300_000L)
        advanceTimeBy(SeekPolicy.LEADING_SEEK_SPACING_MS)
        taps.tap(+10_000L)
        runCurrent()

        assertEquals(listOf(0L to 300_000L, SeekPolicy.LEADING_SEEK_SPACING_MS to 310_000L), taps.seeks)
    }

    @Test fun backTapsAfterASeekStillWaitTheWindowOut() = runTest {
        val taps = Taps(backgroundScope) { currentTime }

        taps.otherSeek(300_000L)
        advanceTimeBy(100L)
        taps.tap(-10_000L)
        advanceTimeBy(SeekPolicy.QUIET_WINDOW_MS - 1L)
        runCurrent()
        assertEquals(1, taps.seeks.size)

        advanceTimeBy(2L)
        runCurrent()
        assertEquals(listOf(300_000L, 290_000L), taps.seeks.map { it.second })
    }

    @Test fun theSpacingIsTwoOfTheTvsDragWindows() {
        // receiver ScrubCadence.DRAG_WINDOW_MS, mirrored because the two apps share no code.
        assertEquals(2L * 250L, SeekPolicy.LEADING_SEEK_SPACING_MS)
        assertFalse(SeekPolicy.seekedRecently(lastSeekAtMs = 0L, nowMs = 100L))
        assertTrue(SeekPolicy.seekedRecently(lastSeekAtMs = 1_000L, nowMs = 1_499L))
        assertFalse(SeekPolicy.seekedRecently(lastSeekAtMs = 1_000L, nowMs = 1_500L))
    }

    @Test fun aRecentSeekKeepsTheRunFromLeadingButItStillOwesTheSeek() {
        val run = SkipRun()
        assertNull(run.tap(opensRun = true, deltaMs = 10_000L, targetMs = 610_000L, scrubbing = false, seekedRecently = true))
        assertNull(run.leadingTargetMs)
        assertTrue(run.owes(610_000L))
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
        letTheSpacingElapse()

        taps.tap(+10_000L)
        runCurrent()

        assertEquals(listOf(610_000L, 10_000L), taps.seeks.map { it.second })
    }

    @Test fun theLeadingSeekLandsOnceWithinReconcileAndNotOnTheBufferingFromPosition() {
        val run = SkipRun()
        run.tap(opensRun = true, deltaMs = 10_000L, targetMs = 610_000L, scrubbing = false, seekedRecently = false)

        // A BUFFERING frame still carries the position the TV is seeking FROM.
        assertFalse(run.landedBy(600_000L))
        assertTrue(run.landedBy(610_000L + SeekPolicy.RECONCILE_MS))
        // Once per run: the caller settles its pending seek exactly once.
        assertFalse(run.landedBy(610_100L))
        assertTrue(run.leadingLanded)
    }

    @Test fun aBackRunHasNoLeadingSeekToLand() {
        val run = SkipRun()
        assertNull(run.tap(opensRun = true, deltaMs = -10_000L, targetMs = 590_000L, scrubbing = false, seekedRecently = false))

        assertFalse(run.landedBy(590_000L))
        assertTrue(run.owes(590_000L))
    }

    @Test fun aTapThatDoesNotOpenARunNeverLeadsOrReplacesTheLeadingTarget() {
        val run = SkipRun()
        run.tap(opensRun = true, deltaMs = 10_000L, targetMs = 610_000L, scrubbing = false, seekedRecently = false)

        assertNull(run.tap(opensRun = false, deltaMs = 10_000L, targetMs = 620_000L, scrubbing = false, seekedRecently = false))
        assertEquals(610_000L, run.leadingTargetMs)
    }

    @Test fun closingTheRunForgetsTheLeadingSeek() {
        val run = SkipRun()
        run.tap(opensRun = true, deltaMs = 10_000L, targetMs = 610_000L, scrubbing = false, seekedRecently = false)
        run.close()

        assertNull(run.leadingTargetMs)
        assertFalse(run.landedBy(610_000L))
    }

    private fun TestScope.letTheSpacingElapse() {
        advanceTimeBy(SeekPolicy.LEADING_SEEK_SPACING_MS + 1L)
        runCurrent()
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
        private var lastSeekAtMs = 0L
        private val run = SkipRun()
        private val burst = SkipBurstTimer(scope) { commit() }

        fun tap(deltaMs: Long) {
            val opens = !skipping
            head = SeekPolicy.skipTarget(head, deltaMs, DURATION_MS)
            skipping = true
            val recent = SeekPolicy.seekedRecently(lastSeekAtMs, clock() + EPOCH_MS)
            run.tap(opens, deltaMs, head, scrubbing, recent)?.let { send(it) }
            burst.arm()
        }

        /** A seek from another path: a drag's move or release, or a one-shot seek. */
        fun otherSeek(targetMs: Long) {
            burst.cancel()
            run.close()
            skipping = false
            head = targetMs
            send(targetMs)
        }

        private fun send(targetMs: Long) {
            // The virtual clock starts at 0, which the policy reads as "no seek yet".
            lastSeekAtMs = clock() + EPOCH_MS
            seeks += clock() to targetMs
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
            if (owed) send(head)
        }
    }

    private companion object {
        const val DURATION_MS = 7_200_000L
        const val EPOCH_MS = 1_000_000L
    }
}

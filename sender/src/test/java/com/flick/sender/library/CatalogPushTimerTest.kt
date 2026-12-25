package com.flick.sender.library

import com.flick.sender.media.VideoStamp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How long the TV waits for a change the phone already has. Every time below is on the phone's
 * own clock from the moment of the change; the TV gets the push one network hop later.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CatalogPushTimerTest {

    /**
     * The library channel as the timer sees it, with TvLibrary's own [CatalogFreshness]: a push
     * clears only the changes made before its build began.
     */
    private class Rig(val test: TestScope) {
        val freshness = CatalogFreshness().also { it.built(it.buildStarting()) }
        var castLive = false
        var socketUp = true
        val pushedAtMs = mutableListOf<Long>()

        /** When set, a push builds until this completes. */
        var building: CompletableDeferred<Unit>? = null

        val timer = CatalogPushTimer(
            scope = test.backgroundScope,
            nowMs = { test.testScheduler.currentTime },
            due = { freshness.dirty && socketUp && !castLive },
            push = {
                if (!castLive) {
                    val token = freshness.buildStarting()
                    building?.await()
                    pushedAtMs += test.testScheduler.currentTime
                    freshness.built(token)
                }
                socketUp
            },
        )

        fun change() {
            freshness.changed()
            timer.schedule()
        }
    }

    private fun TestScope.at(ms: Long) {
        advanceTimeBy(ms - testScheduler.currentTime)
        runCurrent()
    }

    /** advanceUntilIdle ignores backgroundScope's work, which is where the timer runs. */
    private fun TestScope.idle() = at(testScheduler.currentTime + 60_000L)

    @Test
    fun anOrdinaryChangeIsBatchedForTwoSeconds() = runTest {
        val rig = Rig(this)
        rig.change()
        at(1_999L)
        assertEquals(emptyList<Long>(), rig.pushedAtMs)
        at(2_000L)
        assertEquals(listOf(2_000L), rig.pushedAtMs)
    }

    @Test
    fun changesWhileABatchSettlesGoInThatOnePush() = runTest {
        val rig = Rig(this)
        rig.change()
        at(500L)
        rig.change()
        at(1_500L)
        rig.change()
        idle()
        assertEquals(listOf(2_000L), rig.pushedAtMs)
    }

    @Test
    fun theEndOfACastReachesTheTvAQuarterSecondLaterNotTwo() = runTest {
        val rig = Rig(this)
        // The film's own checkpoints left the catalog dirty, held back while the cast was live.
        rig.castLive = true
        rig.change()
        at(10_000L)
        assertEquals(emptyList<Long>(), rig.pushedAtMs)
        // The cast ends: hurried, then asked a dispatch later, as TvLibrary.onCastCleanup does.
        rig.castLive = false
        rig.timer.hurry()
        rig.timer.schedule()
        at(10_000L + PushPace.URGENT_SETTLE_MS)
        assertEquals(listOf(10_250L), rig.pushedAtMs)
    }

    @Test
    fun aLastWriteLandingAfterTheHurriedPushIsSentJustAsQuickly() = runTest {
        val rig = Rig(this)
        rig.timer.hurry()
        rig.change()
        at(250L)
        // The cast's final checkpoint lands after the first push was built.
        at(400L)
        rig.change()
        at(650L)
        assertEquals(listOf(250L, 650L), rig.pushedAtMs)
        // The hurry is spent: anything after this batches again.
        at(900L)
        rig.change()
        idle()
        assertEquals(listOf(250L, 650L, 2_900L), rig.pushedAtMs)
    }

    @Test
    fun aHurryCutsShortABatchStillSettling() = runTest {
        val rig = Rig(this)
        rig.change()
        at(300L)
        rig.timer.hurry()
        rig.change()
        idle()
        // Once, at 300 + 250, and not again at 2 000.
        assertEquals(listOf(550L), rig.pushedAtMs)
    }

    @Test
    fun aHurryNeverPushesLaterThanTheBatchItFound() = runTest {
        val rig = Rig(this)
        rig.change()
        at(1_900L)
        rig.timer.hurry()
        rig.change()
        idle()
        assertEquals(listOf(2_000L), rig.pushedAtMs)
    }

    @Test
    fun aPushAlreadyBuildingIsNeverCutAndAsksAgainWhenDone() = runTest {
        val rig = Rig(this)
        val build = CompletableDeferred<Unit>()
        rig.building = build
        rig.timer.hurry()
        rig.change()
        at(250L)
        // Building now. A change and another hurry arrive mid-build.
        at(300L)
        rig.timer.hurry()
        rig.change()
        at(1_000L)
        assertEquals(emptyList<Long>(), rig.pushedAtMs)
        rig.building = null
        build.complete(Unit)
        runCurrent()
        assertEquals(listOf(1_000L), rig.pushedAtMs)
        // The change made mid-build is still owed, and goes by itself, hurried.
        idle()
        assertEquals(listOf(1_000L, 1_250L), rig.pushedAtMs)
    }

    @Test
    fun aHurryLapsesAfterItsWindow() = runTest {
        val rig = Rig(this)
        rig.timer.hurry()
        at(PushPace.URGENT_WINDOW_MS)
        rig.change()
        idle()
        assertEquals(listOf(PushPace.URGENT_WINDOW_MS + PushPace.BATCH_MS), rig.pushedAtMs)
    }

    @Test
    fun nothingIsPushedWhileACastIsLiveOrTheSocketIsDown() = runTest {
        val rig = Rig(this)
        rig.castLive = true
        rig.timer.hurry()
        rig.change()
        idle()
        rig.castLive = false
        rig.socketUp = false
        rig.change()
        idle()
        assertEquals(emptyList<Long>(), rig.pushedAtMs)
    }

    @Test
    fun cancelDropsTheSettlingPush() = runTest {
        val rig = Rig(this)
        rig.timer.hurry()
        rig.change()
        at(100L)
        rig.timer.cancel()
        idle()
        assertEquals(emptyList<Long>(), rig.pushedAtMs)
        // And the timer still works for the next socket.
        rig.change()
        idle()
        assertTrue(rig.pushedAtMs.single() > 100L)
    }

    @Test
    fun aCastStartingInsideTheSettleHoldsThePushBackAsBefore() = runTest {
        val rig = Rig(this)
        rig.timer.hurry()
        rig.change()
        at(100L)
        // Up next started the following episode before the settle ran out.
        rig.castLive = true
        idle()
        assertEquals(emptyList<Long>(), rig.pushedAtMs)
    }

    @Test
    fun aHurryGivesExactlyTwoQuickPushes() {
        val pace = PushPace()
        pace.hurry(nowMs = 0L)
        assertEquals(PushPace.URGENT_SETTLE_MS, pace.settleMs(10L))
        pace.spent()
        assertEquals(PushPace.URGENT_SETTLE_MS, pace.settleMs(20L))
        pace.spent()
        assertEquals(PushPace.BATCH_MS, pace.settleMs(30L))
        pace.spent()
        pace.hurry(nowMs = 40L)
        assertEquals(PushPace.URGENT_SETTLE_MS, pace.settleMs(50L))
    }

    @Test
    fun theVideoStampMovesOnAnAddADeleteOrAChangedRow() {
        val read = VideoStamp.of("v1", listOf(7L, 9L, 12L))
        assertEquals(read, VideoStamp.of("v1", listOf(7L, 9L, 12L)))
        // Added, deleted, a row's metadata rewritten, and MediaStore rebuilt.
        assertTrue(read != VideoStamp.of("v1", listOf(7L, 9L, 12L, 13L)))
        assertTrue(read != VideoStamp.of("v1", listOf(7L, 12L)))
        assertTrue(read != VideoStamp.of("v1", listOf(7L, 14L, 12L)))
        assertTrue(read != VideoStamp.of("v2", listOf(7L, 9L, 12L)))
        // One file swapped for another in the same look still moves the sum.
        assertTrue(read != VideoStamp.of("v1", listOf(7L, 12L, 13L)))
    }
}

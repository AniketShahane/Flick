package com.flick.sender.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A cast lets its CPU and Wi-Fi locks go only in a settled pause, and takes them back on the
 * first sign it is needed. Paused casts are never ended; finished ones never rest.
 */
class CastRestTest {

    private val rest = CastRest()
    private val t0 = 10_000_000L
    private val minute = 60_000L

    @Test fun theTuning() {
        assertEquals(15L * minute, RestPolicy.REST_AFTER_MS)
        assertEquals(30_000L, RestPolicy.PAUSED_REPORT_FRESH_MS)
    }

    /**
     * The receiver's resting rule, mirrored: `StateFeedCadence` on the TV slows to one frame
     * per ten seconds after sixty seconds paused or ended with no command but `ping`.
     */
    @Test fun theTvsRestingRuleIsMirrored() {
        assertEquals(60_000L, RestPolicy.TV_RESTING_AFTER_MS)
        assertEquals(10_000L, RestPolicy.TV_RESTING_INTERVAL_MS)
        // Three resting frames fit in the freshness the rest needs, so the TV's own resting
        // rhythm never reads as a feed in trouble.
        assertTrue(RestPolicy.PAUSED_REPORT_FRESH_MS >= 3 * RestPolicy.TV_RESTING_INTERVAL_MS)
        // The TV has long since slowed by the time the phone rests.
        assertTrue(RestPolicy.REST_AFTER_MS > RestPolicy.TV_RESTING_AFTER_MS)
    }

    @Test fun restsAfterFifteenMinutesPaused() {
        rest.begin(t0)
        pausedFrames(from = t0, untilMs = t0 + 15L * minute - 1L)
        assertNull(rest.enterIfDue(t0 + 15L * minute - 1L))

        rest.onTvPhase(paused = true, nowMs = t0 + 15L * minute)
        assertEquals(15L * minute, rest.enterIfDue(t0 + 15L * minute))
        assertTrue(rest.resting)
        // Entered once.
        assertNull(rest.enterIfDue(t0 + 16L * minute))
    }

    /** An old TV keeps its 1 Hz rhythm through a pause; the phone still rests. */
    @Test fun restsOnAnOldTvsOneSecondRhythmToo() {
        rest.begin(t0)
        pausedFrames(from = t0, untilMs = t0 + 15L * minute, everyMs = 1_000L)
        assertEquals(15L * minute, rest.enterIfDue(t0 + 15L * minute))
    }

    @Test fun aServedByteRestartsTheFifteenMinutes() {
        rest.begin(t0)
        pausedFrames(from = t0, untilMs = t0 + 20L * minute)
        rest.onActivity(WakeReason.SERVING, t0 + 10L * minute)
        assertNull(rest.enterIfDue(t0 + 20L * minute))
        pausedFrames(from = t0 + 20L * minute, untilMs = t0 + 25L * minute)
        // Reported as the whole pause, which the served byte did not break.
        assertEquals(25L * minute, rest.enterIfDue(t0 + 25L * minute))
    }

    @Test fun aCommandRestartsTheFifteenMinutes() {
        rest.begin(t0)
        rest.onTvPhase(paused = true, nowMs = t0)
        rest.onActivity(WakeReason.COMMAND, t0 + 14L * minute)
        pausedFrames(from = t0, untilMs = t0 + 28L * minute)
        assertNull(rest.enterIfDue(t0 + 28L * minute))
        pausedFrames(from = t0 + 28L * minute, untilMs = t0 + 29L * minute)
        assertEquals(29L * minute, rest.enterIfDue(t0 + 29L * minute))
    }

    @Test fun theCastStartCountsAsActivity() {
        rest.begin(t0)
        rest.onTvPhase(paused = true, nowMs = t0 - 30L * minute)
        pausedFrames(from = t0, untilMs = t0 + 14L * minute)
        assertNull(rest.enterIfDue(t0 + 14L * minute))
    }

    /** A finished film has its own ten-minute end and never rests. */
    @Test fun endedNeverRests() {
        rest.begin(t0)
        var now = t0
        while (now <= t0 + 60L * minute) {
            rest.onTvPhase(paused = false, nowMs = now)
            now += RestPolicy.TV_RESTING_INTERVAL_MS
        }
        assertNull(rest.enterIfDue(t0 + 60L * minute))
    }

    @Test fun aBriefPlayInsideThePauseRestartsIt() {
        rest.begin(t0)
        pausedFrames(from = t0, untilMs = t0 + 10L * minute)
        rest.onTvPhase(paused = false, nowMs = t0 + 10L * minute + 1L)
        pausedFrames(from = t0 + 10L * minute + 2L, untilMs = t0 + 20L * minute)
        assertNull(rest.enterIfDue(t0 + 20L * minute))
    }

    /** A feed that went quiet is not a settled pause; a phone asleep through it would notice late. */
    @Test fun aStaleFeedNeverRests() {
        rest.begin(t0)
        pausedFrames(from = t0, untilMs = t0 + 15L * minute)
        assertNull(rest.enterIfDue(t0 + 15L * minute + RestPolicy.PAUSED_REPORT_FRESH_MS + 1L))
    }

    @Test fun nothingBeforeTheCastBeginsOrAfterItEndsCounts() {
        pausedFrames(from = t0, untilMs = t0 + 20L * minute)
        assertNull(rest.enterIfDue(t0 + 20L * minute))
        assertFalse(rest.active)

        enterRest()
        assertEquals(WakeReason.CAST_ENDED, rest.end())
        assertNull(rest.end())
        pausedFrames(from = t0 + 20L * minute, untilMs = t0 + 60L * minute)
        assertNull(rest.enterIfDue(t0 + 60L * minute))
    }

    @Test fun aPlayingFrameWakes() {
        val at = enterRest()
        assertEquals(WakeReason.TV_PHASE, rest.onTvPhase(paused = false, nowMs = at + 1L))
        assertFalse(rest.resting)
    }

    @Test fun aPausedFrameKeepsTheRest() {
        val at = enterRest()
        assertNull(rest.onTvPhase(paused = true, nowMs = at + RestPolicy.TV_RESTING_INTERVAL_MS))
        assertTrue(rest.resting)
    }

    @Test fun aCommandWakes() {
        val at = enterRest()
        assertEquals(WakeReason.COMMAND, rest.onActivity(WakeReason.COMMAND, at + 1L))
        assertFalse(rest.resting)
        // And the fifteen minutes start again from it.
        pausedFrames(from = at, untilMs = at + 14L * minute)
        assertNull(rest.enterIfDue(at + 14L * minute))
    }

    @Test fun servedBytesWake() {
        val at = enterRest()
        assertEquals(WakeReason.SERVING, rest.onActivity(WakeReason.SERVING, at + 1L))
    }

    @Test fun aLostControlSocketWakesAndForgetsThePause() {
        val at = enterRest()
        assertEquals(WakeReason.CONTROL_LOST, rest.onActivity(WakeReason.CONTROL_LOST, at + 1L))
        // Reports from after the reconnect start the pause afresh.
        pausedFrames(from = at + 2L * minute, untilMs = at + 20L * minute)
        assertNull(rest.enterIfDue(at + 17L * minute - 1L))
        assertEquals(15L * minute, rest.enterIfDue(at + 17L * minute))
    }

    /** Only the transition out of a rest is a wake; the listener is not called for every command. */
    @Test fun activityWhileAwakeIsNoWake() {
        rest.begin(t0)
        assertNull(rest.onActivity(WakeReason.COMMAND, t0 + 1L))
        assertNull(rest.onTvPhase(paused = false, nowMs = t0 + 2L))
        val at = enterRest()
        assertEquals(WakeReason.COMMAND, rest.onActivity(WakeReason.COMMAND, at + 1L))
        assertNull(rest.onActivity(WakeReason.COMMAND, at + 2L))
    }

    @Test fun theWatchdogAllowsThreeMissedRestingFrames() {
        assertEquals(30_000L, RestPolicy.TV_QUIET_AFTER_MS)
        assertEquals("tv_quiet", WakeReason.TV_QUIET.journalName)
    }

    @Test fun aQuietTvWakesARest() {
        val at = enterRest()
        assertEquals(WakeReason.TV_QUIET, rest.onTvQuiet(at + RestPolicy.TV_QUIET_AFTER_MS))
        assertFalse(rest.resting)
        // The wake counts as activity: the fifteen minutes start again from it.
        pausedFrames(from = at, untilMs = at + RestPolicy.TV_QUIET_AFTER_MS + 14L * minute)
        assertNull(rest.enterIfDue(at + RestPolicy.TV_QUIET_AFTER_MS + 14L * minute))
    }

    /** A subtitle search or download from the TV wakes a rest and restarts its fifteen minutes. */
    @Test fun aTvSubtitleRequestWakesARest() {
        assertEquals("tv_subtitles", WakeReason.TV_SUBTITLES.journalName)
        val at = enterRest()
        assertEquals(WakeReason.TV_SUBTITLES, rest.onActivity(WakeReason.TV_SUBTITLES, at + 1L))
        assertFalse(rest.resting)
        // The request's end marks activity again: a rest stays fifteen minutes away from it.
        val done = at + 45_000L
        assertNull(rest.onActivity(WakeReason.TV_SUBTITLES, done))
        pausedFrames(from = at, untilMs = done + 15L * minute - 1L)
        assertNull(rest.enterIfDue(done + 15L * minute - 1L))
        rest.onTvPhase(paused = true, nowMs = done + 15L * minute)
        assertEquals(done + 15L * minute - t0, rest.enterIfDue(done + 15L * minute))
    }

    /** An alarm that outlived its rest neither wakes nor pushes the next rest back. */
    @Test fun aQuietTvIsNothingWhenNotResting() {
        assertNull(rest.onTvQuiet(t0))
        assertFalse(rest.active)

        rest.begin(t0)
        pausedFrames(from = t0, untilMs = t0 + 10L * minute)
        assertNull(rest.onTvQuiet(t0 + 10L * minute))
        assertFalse(rest.resting)
        pausedFrames(from = t0 + 10L * minute, untilMs = t0 + 15L * minute)
        assertEquals(15L * minute, rest.enterIfDue(t0 + 15L * minute))

        assertEquals(WakeReason.COMMAND, rest.onActivity(WakeReason.COMMAND, t0 + 16L * minute))
        assertNull(rest.onTvQuiet(t0 + 16L * minute + 1L))
        assertFalse(rest.resting)
    }

    @Test fun aNewCastStartsAwake() {
        enterRest()
        rest.begin(t0 + 90L * minute)
        assertFalse(rest.resting)
        assertTrue(rest.active)
    }

    /**
     * A TV from before the resting rule sends a paused frame every second: the watchdog is
     * pushed at most once per spacing, and a frame the spacing swallowed still leaves the
     * alarm inside the quiet limit of it.
     */
    @Test fun aOneSecondFeedPushesTheWatchdogOnlyEverySpacing() {
        var setAt = 0L
        var pushes = 0
        for (now in t0..t0 + minute step 1_000L) {
            if (RestPolicy.watchdogPushDue(setAt, now)) {
                setAt = now
                pushes++
            }
            assertTrue(setAt + RestPolicy.TV_QUIET_AFTER_MS - now > RestPolicy.TV_QUIET_AFTER_MS - RestPolicy.WATCHDOG_PUSH_SPACING_MS)
        }
        assertEquals(13, pushes)
    }

    @Test fun aRestingFeedPushesTheWatchdogOnEveryFrame() {
        var setAt = 0L
        for (now in t0..t0 + minute step RestPolicy.TV_RESTING_INTERVAL_MS) {
            assertTrue(RestPolicy.watchdogPushDue(setAt, now))
            setAt = now
        }
    }

    /** Begin a cast at [t0], pause it for fifteen minutes and rest; answers the rest's start. */
    private fun enterRest(): Long {
        rest.begin(t0)
        pausedFrames(from = t0, untilMs = t0 + 15L * minute)
        val at = t0 + 15L * minute
        assertEquals(15L * minute, rest.enterIfDue(at))
        return at
    }

    /** `paused` reports from [from] through [untilMs], on the TV's resting rhythm unless told otherwise. */
    private fun pausedFrames(from: Long, untilMs: Long, everyMs: Long = RestPolicy.TV_RESTING_INTERVAL_MS) {
        var now = from
        while (now < untilMs) {
            rest.onTvPhase(paused = true, nowMs = now)
            now += everyMs
        }
        rest.onTvPhase(paused = true, nowMs = untilMs)
    }
}

package com.flick.receiver.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

private const val MS = 1_000_000L

class IdleDriftCadenceTest {

    @Test fun theStepsFollowTheInfiniteTransitionsOwnCurve() {
        // 34 s out on Breathe, 34 s back: the same ping-pong the infinite transition drew.
        val curve = idleDriftCurve()
        assertEquals(-1f, curve.getValueFromNanos(0L), 1e-4f)
        assertEquals(0f, curve.getValueFromNanos(17_000L * MS), 1e-3f)
        assertEquals(1f, curve.getValueFromNanos(34_000L * MS), 1e-4f)
        assertEquals(0f, curve.getValueFromNanos(51_000L * MS), 1e-3f)
        assertEquals(-1f, curve.getValueFromNanos(68_000L * MS), 1e-4f)
    }

    @Test fun aStepMovesTheWashByAFractionOfOneEightBitLevel() {
        // A step is IDLE_DRIFT_STEP_MS plus up to a frame of waiting for the next one.
        val curve = idleDriftCurve()
        val stepNanos = (IDLE_DRIFT_STEP_MS + 17L) * MS
        var worst = 0f
        var t = 0L
        while (t < 68_000L * MS) {
            worst = maxOf(worst, abs(curve.getValueFromNanos(t + stepNanos) - curve.getValueFromNanos(t)))
            t += 10L * MS
        }
        assertTrue("phase step $worst", worst < 0.0105f)

        // Theme.kt's wash at 1920 x 1080: centre drifts 0.06 of each axis and the radius
        // 0.08 of the long side per unit of phase, over a radius of at least 0.57 of it;
        // brand blue against either room's canvas is at most 224 levels in one channel,
        // and the wash is drawn at 0.10 alpha.
        val falloffPerPhase = (0.06 * hypot(1920.0, 1080.0) + 0.08 * 1920.0) / (0.57 * 1920.0)
        val levelsPerPhase = 224 * 0.10 * falloffPerPhase
        val levelsPerStep = levelsPerPhase * worst
        assertTrue("levels per step $levelsPerStep", levelsPerStep < 0.1)
    }

    @Test fun playTimeAdvancesByTheFrameGapOnTheAnimatorScale() {
        assertEquals(100L * MS, idleDriftPlayNanos(0L, 100L * MS, durationScale = 1f))
        assertEquals(200L * MS, idleDriftPlayNanos(0L, 100L * MS, durationScale = 0.5f))
        assertEquals(1_100L * MS, idleDriftPlayNanos(1_000L * MS, 100L * MS, durationScale = 0f))
    }

    @Test fun aPauseIsResumedFromRatherThanSkipped() {
        // A stopped window holds its frames; the bed must not leap a minute of drift.
        assertEquals(250L * MS, idleDriftPlayNanos(0L, 60_000L * MS, durationScale = 1f))
        assertEquals(5L * MS, idleDriftPlayNanos(5L * MS, -3L * MS, durationScale = 1f))
    }
}

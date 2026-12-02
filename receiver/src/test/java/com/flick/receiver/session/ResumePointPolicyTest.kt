package com.flick.receiver.session

import com.flick.receiver.player.bufferBudgetFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whose position a cast starts from: the phone's ask, or where this TV's picture stopped. */
class ResumePointPolicyTest {

    @Test fun aStartNearWhatThePhoneHeardBecomesWhereThePictureStopped() {
        assertEquals(POINT.positionMs, ResumePointPolicy.startMs(HEARD_MS - 800L, POINT, NOW))
        assertEquals(POINT.positionMs, ResumePointPolicy.startMs(HEARD_MS, POINT, NOW))
    }

    /** Zero is the viewer starting over, and no kept point may argue with that. */
    @Test fun startingOverIsNeverMoved() {
        assertEquals(0L, ResumePointPolicy.startMs(0L, POINT, NOW))
    }

    @Test fun aFilmWithNoPointStartsWhereItWasAsked() {
        assertEquals(HEARD_MS, ResumePointPolicy.startMs(HEARD_MS, null, NOW))
    }

    /** The window's two edges are inside it; one millisecond past either is not. */
    @Test fun theWindowIsClosedAtBothEdges() {
        val behind = HEARD_MS - ResumePointPolicy.HEARD_BEHIND_MS
        val ahead = HEARD_MS + ResumePointPolicy.HEARD_AHEAD_MS

        assertEquals(POINT.positionMs, ResumePointPolicy.startMs(behind, POINT, NOW))
        assertEquals(behind - 1L, ResumePointPolicy.startMs(behind - 1L, POINT, NOW))
        assertEquals(POINT.positionMs, ResumePointPolicy.startMs(ahead, POINT, NOW))
        assertEquals(ahead + 1L, ResumePointPolicy.startMs(ahead + 1L, POINT, NOW))
    }

    /** A position from further on is the film having been watched on somewhere else. */
    @Test fun aStartFromFurtherOnIsNewerThanThePoint() {
        assertEquals(HEARD_MS + 600_000L, ResumePointPolicy.startMs(HEARD_MS + 600_000L, POINT, NOW))
    }

    /** The window hangs off what the phone heard, not off where the picture went after. */
    @Test fun aPictureThatMovedFarAfterTheLossIsStillFound() {
        val rewound = POINT.copy(positionMs = 60_000L)
        val playedOn = POINT.copy(positionMs = HEARD_MS + 170_000L)

        assertEquals(60_000L, ResumePointPolicy.startMs(HEARD_MS - 800L, rewound, NOW))
        assertEquals(HEARD_MS + 170_000L, ResumePointPolicy.startMs(HEARD_MS - 800L, playedOn, NOW))
    }

    @Test fun anOldPointIsNotUsed() {
        val lastUsable = SAVED_AT + ResumePointPolicy.MAX_AGE_MS

        assertEquals(POINT.positionMs, ResumePointPolicy.startMs(HEARD_MS, POINT, lastUsable))
        assertEquals(HEARD_MS, ResumePointPolicy.startMs(HEARD_MS, POINT, lastUsable + 1L))
    }

    @Test fun aFilmAtItsStartOrItsEndKeepsNoPoint() {
        assertFalse(ResumePointPolicy.keeps(0L, DURATION_MS))
        assertFalse(ResumePointPolicy.keeps(DURATION_MS, DURATION_MS))
        assertFalse(ResumePointPolicy.keeps(DURATION_MS - ResumePointPolicy.END_GUARD_MS, DURATION_MS))
        assertTrue(ResumePointPolicy.keeps(DURATION_MS - ResumePointPolicy.END_GUARD_MS - 1L, DURATION_MS))
        assertTrue(ResumePointPolicy.keeps(1L, DURATION_MS))
    }

    @Test fun aFilmOfUnknownLengthKeepsItsPoint() {
        assertTrue(ResumePointPolicy.keeps(600_000L, durationMs = 0L))
    }

    /**
     * What the phone last heard can trail this TV's reading of the loss by everything
     * the buffer held, so the window has to be longer than any buffer this app builds.
     */
    @Test fun theWindowIsLongerThanTheLongestBuffer() {
        for (heapMb in longArrayOf(96L, 192L, 256L, 512L, 1_024L)) {
            val budget = bufferBudgetFor(heapMb * 1024L * 1024L)
            assertTrue(ResumePointPolicy.HEARD_BEHIND_MS > budget.maxBufferMs + PHONE_SLACK_MS)
        }
    }

    private companion object {
        const val HEARD_MS = 1_800_000L
        const val SAVED_AT = 1_000_000_000_000L
        const val NOW = SAVED_AT + 60_000L
        const val DURATION_MS = 7_200_000L
        /** The feed's resting gap plus the phone's checkpoint spacing, rounded up. */
        const val PHONE_SLACK_MS = 7_000L
        val POINT = ResumePoint(heardMs = HEARD_MS, positionMs = HEARD_MS + 14_000L, savedAtEpochMs = SAVED_AT)
    }
}

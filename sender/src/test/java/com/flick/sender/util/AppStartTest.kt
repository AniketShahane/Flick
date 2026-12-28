package com.flick.sender.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppStartTest {

    @Test fun aLaunchThatStartedTheProcessIsColdAndTimedFromTheProcessStart() {
        assertEquals(AppStart.Classified(AppStart.COLD, 900L, 600L), AppStart.classify(1_000L, 1_300L, 1_900L))
    }

    @Test fun aProcessStartedForSomethingElseHasNoFirstFrameTime() {
        val created = 1_000L + AppStart.COLD_CREATE_LIMIT_MS + 1
        val start = AppStart.classify(1_000L, created, created + 400)
        assertEquals(AppStart.Classified(AppStart.PROCESS_REUSED, null, 400L), start)
        assertEquals(
            listOf("kind" to "process_reused", "create_to_frame_ms" to 400L, "version_code" to 7),
            start.fields(7).toList(),
        )
    }

    @Test fun aColdStartWritesBothTimes() {
        assertEquals(
            listOf("kind" to "cold", "first_frame_ms" to 900L, "create_to_frame_ms" to 600L, "version_code" to 7),
            AppStart.classify(1_000L, 1_300L, 1_900L).fields(7).toList(),
        )
    }

    @Test fun anUnknownProcessStartIsNeverReadAsCold() {
        assertEquals(AppStart.PROCESS_REUSED, AppStart.classify(0L, 500L, 800L).kind)
        assertNull(AppStart.classify(2_000L, 1_000L, 1_500L).firstFrameMs)
    }

    @Test fun aClockThatRunsBackwardsGivesZeroNotANegativeTime() {
        assertEquals(0L, AppStart.classify(1_000L, 1_200L, 900L).firstFrameMs)
        assertEquals(0L, AppStart.classify(1_000L, 1_200L, 900L).createToFrameMs)
    }
}

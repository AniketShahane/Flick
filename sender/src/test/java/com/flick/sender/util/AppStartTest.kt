package com.flick.sender.util

import org.junit.Assert.assertEquals
import org.junit.Test

class AppStartTest {

    @Test fun aLaunchThatStartedTheProcessIsColdAndTimedFromTheProcessStart() {
        assertEquals(AppStart.Classified(AppStart.COLD, 900L), AppStart.classify(1_000L, 1_300L, 1_900L))
    }

    @Test fun aProcessStartedForSomethingElseIsReusedAndTimedFromTheActivity() {
        val start = AppStart.classify(1_000L, 1_000L + AppStart.COLD_CREATE_LIMIT_MS + 1, 1_000L + AppStart.COLD_CREATE_LIMIT_MS + 401)
        assertEquals(AppStart.Classified(AppStart.PROCESS_REUSED, 400L), start)
    }

    @Test fun anUnknownProcessStartIsNeverReadAsCold() {
        assertEquals(AppStart.PROCESS_REUSED, AppStart.classify(0L, 500L, 800L).kind)
        assertEquals(AppStart.PROCESS_REUSED, AppStart.classify(2_000L, 1_000L, 1_500L).kind)
    }

    @Test fun aClockThatRunsBackwardsGivesZeroNotANegativeTime() {
        assertEquals(0L, AppStart.classify(1_000L, 1_200L, 900L).firstFrameMs)
    }
}

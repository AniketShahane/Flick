package com.flick.sender.ui.components

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Test

class HiddenUiTrimTimerTest {

    private val posted = mutableListOf<Pair<Runnable, Long>>()
    private val cancelled = mutableListOf<Runnable>()
    private var trims = 0
    private val timer = HiddenUiTrimTimer(
        post = { task, delay -> posted += task to delay },
        cancel = { cancelled += it },
        trim = { trims++ },
    )

    @Test fun aHiddenUiSchedulesOneTrimAMinuteLater() {
        timer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(1, posted.size)
        assertEquals(60_000L, posted.single().second)
        assertEquals(0, trims)
        posted.single().first.run()
        assertEquals(1, trims)
    }

    @Test fun runningLevelsDoNothing() {
        timer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        timer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertEquals(0, posted.size)
    }

    @Test fun laterLevelsDoNotPushTheTrimBack() {
        timer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        timer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(1, posted.size)
    }

    @Test fun theUiComingBackCancelsThePendingTrim() {
        timer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        timer.onUiStarted()
        assertEquals(listOf(posted.single().first), cancelled)
        // Hidden again: a fresh minute, not the remainder of the old one.
        timer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(2, posted.size)
    }

    @Test fun aStartWithNothingPendingCancelsNothing() {
        timer.onUiStarted()
        assertEquals(0, cancelled.size)
    }

    @Test fun afterATrimRanTheNextHideSchedulesAgain() {
        timer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        posted.single().first.run()
        timer.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(2, posted.size)
    }
}

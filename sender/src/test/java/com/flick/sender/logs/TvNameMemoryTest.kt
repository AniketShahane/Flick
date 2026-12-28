package com.flick.sender.logs

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TvNameMemoryTest {

    @get:Rule val temp = TemporaryFolder()

    private val day = 24L * 60 * 60 * 1000

    @Test
    fun namesStayThirtyDaysAcrossProcessesThenGo() {
        var now = 1_798_484_405_000L
        val file = File(temp.root, TvNameMemory.FILE)
        assertEquals(setOf("Living Room", "Den"), TvNameMemory(file, { now }).remember(listOf("Living Room", "Den")))
        now += 10 * day
        // Den was renamed; a new process still knows the old name.
        assertEquals(setOf("Living Room", "Den", "Study"), TvNameMemory(file, { now }).remember(listOf("Living Room", "Study")))
        now += 21 * day
        assertEquals(setOf("Living Room", "Study"), TvNameMemory(file, { now }).remember(emptyList()))
        now += 31 * day
        assertEquals(emptySet<String>(), TvNameMemory(file, { now }).remember(emptyList()))
    }

    @Test
    fun aNameWithALineBreakIsNeverStored() {
        val file = File(temp.root, TvNameMemory.FILE)
        assertEquals(setOf("Den"), TvNameMemory(file).remember(listOf("Den", "a\nb", "")))
    }
}

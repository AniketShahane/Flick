package com.flick.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashTextTest {

    private fun frames(count: Int) = Array(count) { StackTraceElement("com.flick.C", "m$it", "C.kt", it + 1) }

    @Test
    fun theHeaderNamesTheThreadAndTheSimpleType() {
        val lines = CrashText.lines(onMain = true, error = IllegalStateException("boom").apply { stackTrace = frames(2) })
        assertEquals("thread=main type=IllegalStateException", lines[0])
        assertEquals("java.lang.IllegalStateException: boom", lines[1])
        assertEquals("  at com.flick.C.m0(C.kt:1)", lines[2])
        assertEquals(4, lines.size)
        assertEquals("other", CrashText.threadName(false))
    }

    @Test
    fun eachCauseKeepsAtMostSixtyFrames() {
        val cause = RuntimeException("inner\nsecond line").apply { stackTrace = frames(70) }
        val error = IllegalArgumentException("outer", cause).apply { stackTrace = frames(61) }
        val lines = CrashText.lines(onMain = false, error = error)
        assertEquals("  ... 1 more frames", lines[62])
        assertEquals("Caused by: java.lang.RuntimeException: inner | second line", lines[63])
        assertEquals("  ... 10 more frames", lines.last())
        assertEquals(1 + (1 + 60 + 1) * 2, lines.size)
    }

    @Test
    fun aCauseCycleEnds() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        a.stackTrace = frames(1)
        b.stackTrace = frames(1)
        val lines = CrashText.lines(onMain = false, error = a)
        assertEquals(5, lines.size)
        assertTrue(lines[3].startsWith("Caused by:"))
    }

    private class ForegroundServiceDidNotStartInTimeException : RuntimeException()

    @Test
    fun aLongTypeNameIsCutToFortyCharacters() {
        val error = ForegroundServiceDidNotStartInTimeException().apply { stackTrace = frames(1) }
        assertEquals("ForegroundServiceDidNotStartInTimeExcept", CrashText.typeName(error))
        assertEquals(40, CrashText.typeName(error).length)
        assertEquals(CrashText.typeName(error), JournalLine.value(CrashText.typeName(error)))
        assertEquals("thread=other type=ForegroundServiceDidNotStartInTimeExcept", CrashText.lines(onMain = false, error = error)[0])
    }
}

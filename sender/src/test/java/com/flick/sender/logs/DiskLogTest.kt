package com.flick.sender.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiskLogTest {

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun theLineShape() {
        assertEquals(
            "2026-12-09T02:15:03.120Z I [ws] control lost EOFException",
            DiskLog.line(1_796_782_503_120L, 'I', "ws", "control lost EOFException"),
        )
    }

    @Test
    fun linesReachTheFileOnFlushAndReadBackOldestFirst() {
        val log = DiskLog(temp.root, maxBytes = 1_000_000, flushDelayMs = 60_000)
        log.append("one", urgent = false)
        log.append("two", urgent = false)
        assertTrue(log.flushSync(2_000))
        assertEquals(listOf("one", "two"), log.current.readLines())
        assertEquals(listOf("one", "two"), log.readLines(2_000))
    }

    @Test
    fun urgentLinesAreFlushedAtOnce() {
        val log = DiskLog(temp.root, maxBytes = 1_000_000, flushDelayMs = 60_000)
        log.append("quiet", urgent = false)
        log.append("loud", urgent = true)
        // A no-op task behind the urgent one: once it has run, the urgent flush has too.
        waitIdle(log)
        assertEquals(listOf("quiet", "loud"), log.current.readLines())
    }

    @Test
    fun ordinaryLinesAreFlushedWithinTheDelay() {
        val log = DiskLog(temp.root, maxBytes = 1_000_000, flushDelayMs = 50)
        log.append("later", urgent = false)
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && !(log.current.exists() && log.current.readLines() == listOf("later"))) {
            Thread.sleep(10)
        }
        assertEquals(listOf("later"), log.current.readLines())
    }

    @Test
    fun rotatesPastTheLimitKeepingOnePreviousFile() {
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000)
        val line = "x".repeat(29) // 30 bytes with its newline
        for (i in 0 until 10) log.append("$i$line".take(30), urgent = false)
        val lines = log.readLines(2_000)!!
        assertTrue(log.previous.exists())
        assertTrue(log.previous.length() in 101L..130L)
        assertTrue(log.current.length() <= 100L)
        // Oldest first, ending with the newest line, and the oldest beyond two files gone.
        assertEquals("9", lines.last().take(1))
        assertFalse(lines.any { it.startsWith("0") })
        assertEquals(lines.map { it.take(1) }.sorted(), lines.map { it.take(1) })
    }

    @Test
    fun oneBatchSurvivesRotatingPartWayThrough() {
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000)
        log.appendAll((0 until 10).map { "$it" + "x".repeat(28) }, urgent = false)
        val lines = log.readLines(2_000)!!
        // Lines 0–3 filled the first file and 4–7 the second, which pushed the first out.
        assertEquals((4 until 10).map { "$it" }, lines.map { it.take(1) })
    }

    @Test
    fun appendsToAnExistingFileAndCountsItsSize() {
        temp.root.resolve(DiskLog.CURRENT).writeText("a".repeat(95) + "\n")
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000)
        log.append("next", urgent = false)
        log.readLines(2_000)
        assertEquals(listOf("next"), log.previous.readLines().takeLast(1))
        assertEquals(0L, log.current.takeIf { it.exists() }?.length() ?: 0L)
    }

    @Test
    fun aWriteFailureLosesLinesNeverTheCaller() {
        val blocker = temp.newFile("not-a-dir")
        val log = DiskLog(blocker, maxBytes = 100, flushDelayMs = 60_000)
        log.append("lost", urgent = true)
        assertTrue(log.flushSync(2_000))
        assertEquals(emptyList<String>(), log.readLines(2_000))
    }

    private fun waitIdle(log: DiskLog) {
        assertTrue(log.flushSync(2_000))
    }
}

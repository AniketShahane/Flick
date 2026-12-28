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
    fun rotatesPastTheLimitIntoStampedSegments() {
        val now = 1_796_782_503_120L
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000, capBytes = 10_000, clock = { now })
        for (i in 0 until 10) log.append("$i" + "x".repeat(29), urgent = false)
        val lines = log.readLines(2_000)!!
        val olds = segments()
        assertEquals(listOf("old-20261209T021503120.log", "old-20261209T021503121.log"), olds.map { it.name })
        assertTrue(olds.all { it.length() in 101L..130L })
        assertTrue(log.current.length() <= 100L)
        // Two rotations in one millisecond take the next free stamp; nothing is lost under the cap.
        assertEquals((0 until 10).map { "$it" }, lines.map { it.take(1) })
    }

    @Test
    fun oneBatchSurvivesRotatingPartWayThrough() {
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000)
        log.appendAll((0 until 10).map { "$it" + "x".repeat(28) }, urgent = false)
        val lines = log.readLines(2_000)!!
        assertEquals((0 until 10).map { "$it" }, lines.map { it.take(1) })
        assertEquals(2, segments().size)
    }

    @Test
    fun theOldestSegmentsGoWhileTheFolderIsOverItsCap() {
        var now = 1_796_782_503_120L
        // Each segment is 4 lines of 30 bytes; the cap holds the current file and two segments.
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000, capBytes = 300, clock = { now += 1_000; now })
        for (i in 0 until 20) log.append(i.toString().padStart(2, '0') + "x".repeat(27), urgent = false)
        val lines = log.readLines(2_000)!!
        assertTrue(temp.root.listFiles()!!.sumOf { it.length() } <= 300L)
        assertEquals(2, segments().size)
        // Newest kept, in order, with no hole in the middle.
        assertEquals("19", lines.last().take(2))
        val numbers = lines.map { it.take(2).toInt() }
        assertEquals((numbers.first()..19).toList(), numbers)
    }

    @Test
    fun segmentsOlderThanNineDaysGoOnTheNextRotation() {
        val day = 24L * 60 * 60 * 1000
        var now = 1_796_782_503_120L
        val stale = temp.root.resolve(DiskLog.segmentName(now - 10 * day)).apply {
            writeText("old\n")
            setLastModified(now - 10 * day)
        }
        val fresh = temp.root.resolve(DiskLog.segmentName(now - 8 * day)).apply {
            writeText("recent\n")
            setLastModified(now - 8 * day)
        }
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000, clock = { now })
        log.appendAll((0 until 4).map { "$it" + "x".repeat(29) }, urgent = false)
        log.readLines(2_000)
        assertFalse("a 10-day-old segment survived", stale.exists())
        assertTrue("an 8-day-old segment went", fresh.exists())
        now += 2 * day
        log.appendAll((0 until 4).map { "$it" + "y".repeat(29) }, urgent = false)
        log.readLines(2_000)
        assertFalse("a segment past nine days survived the next rotation", fresh.exists())
    }

    @Test
    fun anOlderBuildsPreviousLogBecomesASegmentStampedWithItsTime() {
        val then = 1_796_782_503_120L
        temp.root.resolve(DiskLog.PREVIOUS).apply {
            writeText("before\n")
            setLastModified(then)
        }
        temp.root.resolve(DiskLog.CURRENT).writeText("after\n")
        val log = DiskLog(temp.root, maxBytes = 1_000_000, flushDelayMs = 60_000, clock = { then + 1_000 })
        assertEquals(listOf("before", "after"), log.readLines(2_000))
        assertFalse(temp.root.resolve(DiskLog.PREVIOUS).exists())
        assertEquals(listOf(DiskLog.segmentName(then)), segments().map { it.name })
    }

    @Test
    fun readNewestReadsSegmentsNewestFirstAndStopsOnceItHasEnough() {
        var now = 1_796_782_503_120L
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000, capBytes = 100_000, clock = { now += 1_000; now })
        for (i in 0 until 40) log.append(i.toString().padStart(2, '0') + "x".repeat(27), urgent = false)
        val all = log.readLines(2_000)!!
        assertEquals(40, all.size)
        // 150 bytes is more than one 4-line segment, so two segments and the current file are read.
        val newest = log.readNewest(150, 2_000)!!
        assertEquals(all.takeLast(newest.size), newest)
        assertTrue("read too little: ${newest.size}", newest.sumOf { it.length + 1 } >= 150)
        assertTrue("read everything", newest.size < all.size)
        assertEquals("39", newest.last().take(2))
    }

    @Test
    fun segmentsStayReadableAfterARotationThatFollowsTheSnapshot() {
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000)
        log.append("a" + "x".repeat(29), urgent = false)
        val snapshot = log.segments(2_000)!!
        // Rotates current.log away while the snapshot holds it open.
        log.appendAll((0 until 4).map { "b" + "x".repeat(29) }, urgent = false)
        assertTrue(log.flushSync(2_000))
        snapshot.use { assertEquals(listOf("a"), it.lines().map { line -> line.take(1) }.toList()) }
    }

    @Test
    fun appendsToAnExistingFileAndCountsItsSize() {
        temp.root.resolve(DiskLog.CURRENT).writeText("a".repeat(95) + "\n")
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000)
        log.append("next", urgent = false)
        log.readLines(2_000)
        assertEquals(listOf("next"), segments().single().readLines().takeLast(1))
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

    @Test
    fun segmentNamesStayInOrderAfterTheClockStepsBack() {
        var now = 1_796_782_503_120L
        val log = DiskLog(temp.root, maxBytes = 100, flushDelayMs = 60_000, capBytes = 10_000, clock = { now })
        log.appendAll((0 until 4).map { "a" + "x".repeat(29) }, urgent = false)
        log.readLines(2_000)
        now -= 60 * 60 * 1000L
        log.appendAll((0 until 4).map { "b" + "x".repeat(29) }, urgent = false)
        val lines = log.readLines(2_000)!!
        val names = segments().map { it.name }
        assertEquals(listOf(DiskLog.segmentName(now + 60 * 60 * 1000L), DiskLog.segmentName(now + 60 * 60 * 1000L + 1)), names)
        assertEquals(listOf("a", "a", "a", "a", "b", "b", "b", "b"), lines.map { it.take(1) })
        assertEquals(now + 60 * 60 * 1000L, DiskLog.stampOf(names.first()))
    }

    private fun segments() = temp.root.listFiles()!!.filter { it.name.startsWith("old-") }.sortedBy { it.name }

    private fun waitIdle(log: DiskLog) {
        assertTrue(log.flushSync(2_000))
    }
}

package com.flick.receiver.util

import com.flick.receiver.logs.DeviceReport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DetailedLogFilesTest {

    private val dir: File = Files.createTempDirectory("flick-log").toFile()

    private companion object {
        const val DAY = 24L * 3600 * 1000
    }

    @After fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun aLineHasTheContractShape() {
        assertEquals(
            "2025-12-09T02:15:03.120Z I [ws] control lost EOFException",
            DetailedLogFiles.line(1_765_246_503_120, 'I', "ws", "control lost EOFException"),
        )
    }

    @Test
    fun linesReadBackOldestFirstAfterAFlush() {
        val files = DetailedLogFiles(dir)
        files.append("one")
        files.append("two")
        assertEquals(listOf("one", "two"), files.lines())
        assertEquals("one\ntwo\n", File(dir, "current.log").readText())
    }

    @Test
    fun theContractNumbers() {
        assertEquals(1024L * 1024, DetailedLogFiles.ROTATE_ABOVE_BYTES)
        assertEquals(12L * 1024 * 1024, DetailedLogFiles.CAP_BYTES)
        assertEquals(9L * 24 * 3600 * 1000, DetailedLogFiles.MAX_AGE_MS)
        assertEquals(4L * 1024 * 1024, DetailedLogFiles.REPORT_READ_BYTES)
        assertEquals("old-20251209T021503120.log", DetailedLogFiles.segmentName(1_765_246_503_120))
    }

    @Test
    fun passingTheLimitRotatesCurrentIntoAStampedSegment() {
        var now = 1_765_246_503_120L
        val files = DetailedLogFiles(dir, rotateAboveBytes = 100, now = { now++ })
        val lines = (1..30).map { "line %03d".format(it) } // 9 bytes each
        lines.forEach(files::append)
        val segments = files.segments()
        assertEquals("30 x 9 bytes rotate twice past 100", 2, segments.size)
        segments.forEach { assertTrue(it.name, Regex("""old-\d{8}T\d{9}\.log""").matches(it.name)) }
        segments.forEach { assertTrue("a segment holds one rotation's worth", it.length() in 100L..109L) }
        assertFalse(File(dir, "previous.log").exists())
        assertEquals("nothing is lost under the cap", lines, files.lines())
    }

    @Test
    fun twoRotationsInOneMillisecondGetTwoSegments() {
        val files = DetailedLogFiles(dir, rotateAboveBytes = 10, now = { 1_000L })
        repeat(4) { files.append("0123456789") }
        assertEquals(4, files.segments().size)
        assertEquals(List(4) { "0123456789" }, files.lines())
    }

    @Test
    fun theOldestSegmentsGoWhileTheDirectoryIsOverTheCap() {
        var now = 1_765_246_503_120L
        val files = DetailedLogFiles(dir, rotateAboveBytes = 100, capBytes = 350, now = { now += 1_000; now })
        val lines = (1..200).map { "line %03d".format(it) }
        lines.forEach(files::append)
        files.flush()
        val total = dir.listFiles()!!.sumOf { it.length() }
        assertTrue("directory is $total bytes", total <= 350 + 109)
        val read = files.lines()
        assertEquals("the newest lines are kept, in order", lines.takeLast(read.size), read)
        assertTrue("about the cap's worth is kept: ${read.size}", read.size >= 24)
    }

    @Test
    fun aSegmentOlderThanNineDaysGoesAtTheNextRotation() {
        val now = 2_000_000_000_000L
        dir.mkdirs()
        val stale = File(dir, DetailedLogFiles.segmentName(now - 10 * DAY)).apply {
            writeText("stale\n")
            setLastModified(now - 10 * DAY)
        }
        val fresh = File(dir, DetailedLogFiles.segmentName(now - 8 * DAY)).apply {
            writeText("fresh\n")
            setLastModified(now - 8 * DAY)
        }
        val files = DetailedLogFiles(dir, rotateAboveBytes = 100, now = { now })
        files.append("x")
        assertFalse("the first open already prunes", stale.exists())
        assertTrue(fresh.exists())
        assertEquals(listOf("fresh", "x"), files.lines())
    }

    @Test
    fun anOlderBuildsPreviousLogBecomesASegmentStampedWithItsMtime() {
        dir.mkdirs()
        val mtime = System.currentTimeMillis() - 3_600_000L
        File(dir, "previous.log").apply {
            writeText("from previous\n")
            setLastModified(mtime / 1000 * 1000)
        }
        File(dir, "current.log").writeText("from current\n")
        val files = DetailedLogFiles(dir)
        files.append("new")
        assertFalse(File(dir, "previous.log").exists())
        assertEquals(listOf(DetailedLogFiles.segmentName(mtime / 1000 * 1000)), files.segments().map { it.name })
        assertEquals(listOf("from previous", "from current", "new"), files.lines())
    }

    @Test
    fun aReportReadStopsAtItsLimitNewestFirstAndReturnsOldestFirst() {
        var now = 1_765_246_503_120L
        val files = DetailedLogFiles(dir, rotateAboveBytes = 100, capBytes = 1_000_000, now = { now++ })
        val lines = (1..300).map { "line %03d".format(it) } // 9 bytes each with the newline
        lines.forEach(files::append)
        assertTrue(files.segments().size > 20)
        val read = files.lines(maxBytes = 250)
        assertEquals(250 / 9, read.size)
        assertEquals(lines.takeLast(read.size), read)
        assertEquals("line 300", read.last())
        assertEquals(lines, files.lines())
    }

    @Test
    fun aClockSteppingBackNeverNamesASegmentBeforeTheNewest() {
        val start = System.currentTimeMillis()
        var now = start
        val files = DetailedLogFiles(dir, rotateAboveBytes = 10, now = { now })
        files.append("first-line")
        now -= 3_600_000L
        files.append("second-line")
        now -= 3_600_000L
        files.append("third-line")
        val names = files.segments().map { it.name }
        assertEquals(3, names.size)
        assertEquals(names.sorted(), names)
        assertEquals(DetailedLogFiles.segmentName(start + 2), names.last())
        assertEquals(listOf("first-line", "second-line", "third-line"), files.lines())
    }

    @Test
    fun aSegmentNameReadsBackToItsStamp() {
        assertEquals(1_765_246_503_120L, DetailedLogFiles.stampOf(DetailedLogFiles.segmentName(1_765_246_503_120L)))
        assertEquals(null, DetailedLogFiles.stampOf("current.log"))
    }

    @Test
    fun aBoundedReadCountsEveryLineItLeftOut() {
        var now = 1_765_246_503_120L
        val files = DetailedLogFiles(dir, rotateAboveBytes = 100, capBytes = 1_000_000, now = { now++ })
        val lines = (1..300).map { "line %03d".format(it) }
        lines.forEach(files::append)
        val read = files.read(maxBytes = 250)
        assertEquals(lines.takeLast(27), read.lines)
        assertEquals(273, read.olderLines())
        assertEquals(listOf(DeviceReport.cutMarker(273)) + lines.takeLast(27), read.section())
        assertEquals(lines, files.read(maxBytes = 1_000_000).section())
    }

    @Test
    fun aReopenedLogAppendsAndCountsWhatIsAlreadyThere() {
        DetailedLogFiles(dir, rotateAboveBytes = 100).apply {
            repeat(10) { append("old %03d".format(it)) } // 8 bytes each, 80 in all
            flush()
        }
        val again = DetailedLogFiles(dir, rotateAboveBytes = 100)
        repeat(3) { again.append("new %03d".format(it)) }
        assertEquals("80 + 24 bytes passed the limit", 1, again.segments().size)
        assertEquals("new 002", again.lines().last())
    }

    @Test
    fun aMissingDirectoryIsCreatedAndAnUnwritableOneLosesLinesQuietly() {
        val nested = File(dir, "a/b")
        DetailedLogFiles(nested).apply {
            append("x")
            assertEquals(listOf("x"), lines())
        }
        val blocker = File(dir, "file").apply { writeText("") }
        val broken = DetailedLogFiles(File(blocker, "sub"))
        broken.append("lost")
        broken.flush()
        assertEquals(emptyList<String>(), broken.lines())
        assertFalse(File(blocker, "sub").exists())
    }
}

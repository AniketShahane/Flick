package com.flick.receiver.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DetailedLogFilesTest {

    private val dir: File = Files.createTempDirectory("flick-log").toFile()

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
    fun passingTheLimitRotatesCurrentIntoPrevious() {
        val files = DetailedLogFiles(dir, rotateAboveBytes = 100)
        val lines = (1..30).map { "line %03d".format(it) } // 9 bytes each
        lines.forEach(files::append)
        val previous = File(dir, "previous.log")
        val current = File(dir, "current.log")
        assertTrue(previous.exists())
        assertTrue("previous holds at most one rotation's worth", previous.length() in 100L..109L)
        assertTrue(current.length() <= 109L)
        val read = files.lines()
        assertEquals(lines.takeLast(read.size), read)
        assertEquals("line 030", read.last())
        assertTrue("at most about two files are kept", read.size < 25)
    }

    @Test
    fun aReopenedLogAppendsAndCountsWhatIsAlreadyThere() {
        DetailedLogFiles(dir, rotateAboveBytes = 100).apply {
            repeat(10) { append("old %03d".format(it)) } // 8 bytes each, 80 in all
            flush()
        }
        val again = DetailedLogFiles(dir, rotateAboveBytes = 100)
        repeat(3) { again.append("new %03d".format(it)) }
        assertTrue("80 + 24 bytes passed the limit", File(dir, "previous.log").exists())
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

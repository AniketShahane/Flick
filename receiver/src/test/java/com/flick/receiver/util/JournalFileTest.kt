package com.flick.receiver.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class JournalFileTest {

    private val dir: File = Files.createTempDirectory("flick-journal").toFile()
    private val target = File(dir, "incident-journal.log")

    @After fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun theContractNumbers() {
        assertEquals(4_000, JournalFile.KEEP_LINES)
        assertEquals(5_000, JournalFile.TRIM_AT_LINES)
    }

    @Test
    fun reachingTheTrimPointKeepsTheNewestLines() {
        val journal = JournalFile(target)
        (1..4_999).forEach { journal.append("line $it") }
        assertEquals(4_999, journal.lines().size)
        journal.append("line 5000")
        val kept = journal.lines()
        assertEquals(4_000, kept.size)
        assertEquals("line 1001", kept.first())
        assertEquals("line 5000", kept.last())
        journal.append("line 5001")
        assertEquals(4_001, journal.lines().size)
    }

    @Test
    fun aReopenedJournalCountsWhatIsAlreadyThere() {
        target.writeText((1..9).joinToString("\n", postfix = "\n") { "old $it" })
        val journal = JournalFile(target, keepLines = 4, trimAtLines = 10)
        journal.append("new 10")
        assertEquals(listOf("old 7", "old 8", "old 9", "new 10"), journal.lines())
    }
}

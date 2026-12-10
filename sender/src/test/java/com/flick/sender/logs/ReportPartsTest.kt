package com.flick.sender.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream

class ReportPartsTest {

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun sectionsInOrderWithEmptyAndUnavailableSaid() {
        val report = DeviceReport.build(
            listOf(
                DeviceReport.Section("snapshot", listOf("app: 1.0.1")),
                DeviceReport.Section("journal", emptyList()),
                DeviceReport.Section("log", listOf("a", "b")),
                DeviceReport.Section("exits", emptyList(), unavailable = "needs Android 11", oldestFirst = false),
                DeviceReport.Section("system", listOf("s")),
            ),
        )
        assertEquals(
            "== snapshot\napp: 1.0.1\n== journal\n(none)\n== log\na\nb\n== exits\n(unavailable: needs Android 11)\n== system\ns\n",
            report,
        )
    }

    @Test
    fun anOversizeReportIsCutFromEachSectionsOldestEnd() {
        val log = (1..1000).map { "log line $it ".padEnd(40, 'x') }
        val exits = (1..10).map { "exit $it" }
        val report = DeviceReport.build(
            listOf(
                DeviceReport.Section("log", log),
                DeviceReport.Section("exits", exits, oldestFirst = false),
            ),
            maxBytes = 10_000,
        )
        assertTrue(report.toByteArray().size <= 10_000)
        val lines = report.lines()
        assertEquals("== log", lines[0])
        assertTrue(lines[1], Regex("""\(… \d+ older lines cut\)""").matches(lines[1]))
        assertTrue(lines.contains(log.last()))
        assertTrue(!lines.contains(log.first()))
        assertTrue(lines.contains("exit 1"))
    }

    @Test
    fun snapshotValuesAreShortAsciiOrUnknown() {
        assertEquals(
            listOf("app: 1.0.1", "sdk: 35", "wifi_mhz: unknown", "device: unknown", "vpn: false", "x: unknown"),
            Snapshot.lines(listOf("app" to "1.0.1", "sdk" to 35, "wifi_mhz" to null, "device" to "Café", "vpn" to false, "x" to "y".repeat(81))),
        )
    }

    @Test
    fun exitLines() {
        assertEquals(
            "2026-12-09T02:15:03.120Z reason=ANR status=0 importance=100 pss_kb=1 rss_kb=2 description=user request after error",
            ExitLines.format(1_796_782_503_120L, 6, 0, 100, 1, 2, "user request\nafter error"),
        )
        assertTrue(ExitLines.format(0, 99, 1, 2, 3, 4, null).contains("reason=R99 ") )
        assertTrue(ExitLines.format(0, 3, 1, 2, 3, 4, " ").endsWith("description=none"))
        val trace = ExitLines.trace(ByteArrayInputStream((1..400).joinToString("\n") { "frame $it" }.toByteArray()))
        assertEquals(150, trace.size)
        assertEquals("  frame 1", trace.first())
    }

    @Test
    fun theSystemLogKeepsTheNewestWithinItsBudget() {
        val input = (1..100).joinToString("\n") { "line $it" }
        val kept = SystemLog.newest(ByteArrayInputStream(input.toByteArray()), 40)
        assertEquals(listOf("line 97", "line 98", "line 99", "line 100"), kept)
        assertEquals(
            listOf("logcat", "-d", "-v", "threadtime", "-v", "UTC", "-v", "year", "-t", "3000",
                "-b", "main", "-b", "system", "-b", "crash", "FlickPhone:S", "FlickTV:S", "FlickJournal:S", "*:W"),
            SystemLog.PRIMARY,
        )
        var calls = 0
        val result = SystemLog.read(nowMs = { 0L }) { command, _ ->
            calls++
            if (command == SystemLog.PRIMARY) SystemLog.Result.Unavailable("exit 1") else SystemLog.Result.Lines(listOf("ok"))
        }
        assertEquals(2, calls)
        assertEquals(listOf("ok"), (result as SystemLog.Result.Lines).lines)
    }

    @Test
    fun bothLogcatAttemptsShareOneDeadline() {
        var now = 0L
        val budgets = mutableListOf<Long>()
        val result = SystemLog.read(nowMs = { now }) { command, timeoutMs ->
            budgets += timeoutMs
            now += 2_200L
            if (command == SystemLog.PRIMARY) SystemLog.Result.Unavailable("exit 1") else SystemLog.Result.Lines(listOf("ok"))
        }
        assertEquals(listOf(3_000L, 800L), budgets)
        assertTrue(result is SystemLog.Result.Lines)

        now = 0L
        budgets.clear()
        val spent = SystemLog.read(nowMs = { now }) { _, timeoutMs ->
            budgets += timeoutMs
            now += 3_000L
            SystemLog.Result.Unavailable("timeout")
        }
        assertEquals(listOf(3_000L), budgets)
        assertEquals(SystemLog.Result.Unavailable("timeout"), spent)
    }

    @Test
    fun crashTracesKeepEachCauseAndCapFrames() {
        val deep = RuntimeException("inner").apply { stackTrace = Array(80) { StackTraceElement("C", "m$it", "C.kt", it) } }
        val outer = IllegalStateException("outer", deep)
        val lines = CrashRecorder.traceLines(outer)
        assertEquals("java.lang.IllegalStateException: outer", lines.first())
        val cause = lines.indexOf("Caused by: java.lang.RuntimeException: inner")
        assertTrue(cause > 0)
        assertEquals(60, lines.drop(cause + 1).count { it.startsWith("    at ") })
        assertEquals("    ... 20 more", lines.last())
        assertEquals("IllegalStateException", CrashRecorder.typeName(outer))
        assertEquals("unknown", CrashRecorder.typeName(object : RuntimeException() {}))
    }

    private class ForegroundServiceDidNotStartInTimeException : RuntimeException("late")

    @Test
    fun crashTypesAreCutToTheJournalsTokenLimit() {
        val type = CrashRecorder.typeName(ForegroundServiceDidNotStartInTimeException())
        assertEquals("ForegroundServiceDidNotStartInTimeExcept", type)
        assertEquals(40, type.length)
    }

    @Test
    fun crashLinesTakeTheDetailedLogsLineShape() {
        val error = IllegalStateException("outer", RuntimeException("inner"))
        val lines = CrashRecorder.diskLines(1_796_782_503_120L, main = true, error = error)
        assertEquals("2026-12-09T02:15:03.120Z E [crash] uncaught thread=main type=IllegalStateException", lines.first())
        assertEquals("2026-12-09T02:15:03.120Z E [crash] java.lang.IllegalStateException: outer", lines[1])
        assertTrue(lines.contains("2026-12-09T02:15:03.120Z E [crash] Caused by: java.lang.RuntimeException: inner"))
        assertTrue(lines.all { it.startsWith("2026-12-09T02:15:03.120Z E [crash] ") })
    }

    @Test
    fun theCrashHandlerRecordsThenChainsAndNeverThrows() {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        val seen = mutableListOf<String>()
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, e -> seen += "previous ${e.message}" }
            CrashRecorder.install(record = { main, e -> seen += "record $main ${e.message}"; error("recorder broke") }, isMain = { false })
            val thread = Thread { throw RuntimeException("boom") }
            thread.start()
            thread.join()
            assertEquals(listOf("record false boom", "previous boom"), seen)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test
    fun copiesSaveReadPruneAndDelete() {
        val copies = TvLogCopies(temp.root)
        val tv = "dHYtaWQtMDAwMDAwMDAwMA"
        val other = "b3RoZXItdHYtMDAwMDAwMA"
        val text = "== snapshot\napp: 1.0.1244\n"
        val gz = LogsFixture.gzip(text.toByteArray())
        assertNull(copies.read(tv))
        assertTrue(copies.save(tv, FetchedLogs(1244, "1.0.1244", 5L, gz, text, 6L), 1_000L))
        assertTrue(copies.save(other, FetchedLogs(1244, "1.0.1244", 5L, gz, text, 6L), 2_000L))
        val read = copies.read(tv)!!
        assertEquals(text, read.text)
        assertEquals(TvLogRecord(1_000L, 1244, "1.0.1244", 5L, text.length, LogsPayload.sha256Hex(gz)), read.record)

        // A gzip that no longer matches its record is no copy at all.
        temp.root.resolve("$tv.gz").writeBytes(LogsFixture.gzip("other".toByteArray()))
        assertNull(copies.read(tv))

        copies.prune(setOf(tv))
        assertNull(copies.record(other))
        copies.delete(tv)
        assertEquals(0, temp.root.listFiles()!!.size)
        assertTrue(!copies.save("../escape", FetchedLogs(1, "1", 1, gz, text, 1), 1))
    }
}

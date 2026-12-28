package com.flick.receiver.logs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

class LogsReportTest {

    @Test
    fun sectionsComeInOrderAndAnEmptyOneSaysSo() {
        val report = DeviceReport.assemble(
            listOf(
                ReportSection("snapshot", listOf("app: 1.0.1", "sdk: 34")),
                ReportSection("journal", emptyList()),
                ReportSection("log", listOf("a", "b")),
                ReportSection("exits", emptyList(), unavailable = "needs Android 11"),
                ReportSection("system", listOf("x\r\ny")),
            ),
        )
        assertEquals(
            "== snapshot\napp: 1.0.1\nsdk: 34\n== journal\n(none)\n== log\na\nb\n== exits\n(unavailable: needs Android 11)\n" +
                "== system\nx\ny\n",
            report,
        )
    }

    @Test
    fun aReportPastTheCapIsCutFromEachSectionsOldestEnd() {
        val cap = 4_000
        val log = (1..500).map { "log line %04d".format(it) }
        val exits = (1..200).map { "exit %04d".format(it) } // newest first
        val report = DeviceReport.assemble(
            listOf(
                ReportSection("snapshot", listOf("app: 1")),
                ReportSection("log", log),
                ReportSection("exits", exits, newestFirst = true),
            ),
            maxBytes = cap,
        )
        assertTrue(report.toByteArray(Charsets.UTF_8).size <= cap)
        val lines = report.trimEnd('\n').split('\n')
        assertEquals(listOf("== snapshot", "app: 1", "== log"), lines.take(3))
        val logCut = lines[3]
        assertTrue(logCut, Regex("\\(\u2026 \\d+ older lines cut\\)").matches(logCut))
        val exitsAt = lines.indexOf("== exits")
        assertEquals("the newest log line is kept", "log line 0500", lines[exitsAt - 1])
        val keptLog = exitsAt - 4
        assertEquals(DeviceReport.cutMarker(500 - keptLog), logCut)
        assertEquals("the newest exit is kept", "exit 0001", lines[exitsAt + 1])
        assertTrue(lines.last(), lines.last().startsWith("(\u2026 "))
        assertTrue("both sections got a share", keptLog > 50 && lines.size - exitsAt - 2 > 50)
    }

    @Test
    fun aSectionGivenTheRoomTheOthersLeaveNeedsNoCut() {
        val others = listOf(
            ReportSection("snapshot", listOf("app: 1")),
            ReportSection("journal", (1..100).map { "journal %03d".format(it) }),
            ReportSection("exits", emptyList(), unavailable = "needs Android 11"),
            ReportSection("system", (1..50).map { "system %03d".format(it) }),
        )
        val cap = 6_000
        val room = DeviceReport.roomFor("log", others, maxBytes = cap)
        val log = ArrayList<String>()
        var used = 0L
        while (used + 10 <= room) {
            log += "log %05d".format(log.size)
            used += 10
        }
        val withMarker = listOf(DeviceReport.cutMarker(123_456)) + log
        val report = DeviceReport.assemble(
            listOf(others[0], others[1], ReportSection("log", withMarker), others[2], others[3]),
            maxBytes = cap,
        )
        assertTrue(report.toByteArray(Charsets.UTF_8).size <= cap)
        assertEquals("only the log's own marker", 1, report.lines().count { it.contains("older lines cut") })
        assertTrue(report.contains("journal 001\n"))
        assertTrue(report.contains(log.first() + "\n"))
    }

    @Test
    fun theDefaultCapIsFourMebibytes() {
        val big = List(120_000) { "2026-12-09T02:15:03.120Z I [ws] line number $it with some padding" }
        val report = DeviceReport.assemble(listOf(ReportSection("log", big), ReportSection("system", big.take(10))))
        val size = report.toByteArray(Charsets.UTF_8).size
        assertTrue("$size", size <= 4 * 1024 * 1024)
        assertTrue("$size", size > 4 * 1024 * 1024 - 1_000)
        assertTrue("the newest log line is kept", report.contains("line number 119999 with some padding\n== system\n"))
        assertTrue("the small section is whole", report.endsWith("line number 9 with some padding\n"))
    }

    @Test
    fun anExitRecordLineHasTheContractShape() {
        val lines = ExitLines.format(
            ExitRecord(1_765_246_503_120, 6, 0, 100, 12_345, 67_890, "user request after error:\nInput dispatching", listOf("----- pid", "\"main\"")),
        )
        assertEquals(
            listOf(
                "2025-12-09T02:15:03.120Z reason=ANR status=0 importance=100 pss_kb=12345 rss_kb=67890 description=user request after error: Input dispatching",
                "  ----- pid",
                "  \"main\"",
            ),
            lines,
        )
        assertTrue(ExitLines.format(ExitRecord(0, 99, 1, 2, 3, 4, null)).single().endsWith("reason=CODE_99 status=1 importance=2 pss_kb=3 rss_kb=4 description=none"))
        assertEquals("EXIT_SELF", ExitLines.reasonName(1))
        assertEquals("PACKAGE_UPDATED", ExitLines.reasonName(16))
    }

    @Test
    fun anAnrTraceKeepsItsFirst150Lines() {
        val trace = (1..400).joinToString("\n") { "frame $it" }.toByteArray()
        val lines = ExitLines.traceLines(trace)
        assertEquals(150, lines.size)
        assertEquals("frame 1", lines.first())
        assertEquals("frame 150", lines.last())
    }

    @Test
    fun newestBytesKeepsTheNewestWholeLines() {
        val sink = NewestBytes(32)
        val text = (1..20).joinToString("") { "line $it\n" }.toByteArray()
        text.toList().chunked(7).forEach { sink.write(it.toByteArray()) }
        assertTrue(sink.truncated)
        assertEquals("line 18\nline 19\nline 20\n", sink.text())

        val small = NewestBytes(64)
        small.write("a\nb\n".toByteArray())
        assertFalse(small.truncated)
        assertEquals("a\nb\n", small.text())

        val once = NewestBytes(8)
        once.write("xxxxxxxxxx\nabc\n".toByteArray())
        assertEquals("abc\n", once.text())
    }

    @Test
    fun snapshotValuesAreShortAsciiOrUnknown() {
        assertEquals(
            listOf("app: 1.0.5", "zone: unknown", "device: Acme ?TV", "x: unknown"),
            Snapshot.lines(listOf("app" to "1.0.5", "zone" to null, "device" to "Acme \u00e9TV", "x" to "  ")),
        )
        assertEquals(80, Snapshot.value("y".repeat(200)).length)
        assertEquals("-05:00", Snapshot.zone(-5 * 3600))
        assertEquals("+05:30", Snapshot.zone(5 * 3600 + 1800))
        assertEquals("+00:00", Snapshot.zone(0))
        assertEquals("2.4", Snapshot.wifiBand(2437))
        assertEquals("5", Snapshot.wifiBand(5180))
        assertEquals("6", Snapshot.wifiBand(5955))
        assertEquals("none", Snapshot.wifiBand(null))
        assertEquals("3840x2160@59.94", Snapshot.display(3840, 2160, 59.94f))
        assertEquals("1920x1080@60", Snapshot.display(1920, 1080, 60.0f))
        assertEquals("dv,hdr10,hlg", Snapshot.hdr(intArrayOf(3, 2, 1)))
        assertEquals("none", Snapshot.hdr(IntArray(0)))
    }

    @Test
    fun thePayloadIsTheGzipOfTheReportAndItsHash() {
        val report = "== snapshot\napp: 1 \u2026\n"
        val payload = ReportPayload.of(report)
        val raw = report.toByteArray(Charsets.UTF_8)
        assertEquals(raw.size, payload.rawSize)
        assertArrayEquals(raw, GZIPInputStream(ByteArrayInputStream(payload.gzip)).readBytes())
        val hex = MessageDigest.getInstance("SHA-256").digest(payload.gzip).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(hex, payload.sha256)
        assertTrue(payload.sendable)
    }
}

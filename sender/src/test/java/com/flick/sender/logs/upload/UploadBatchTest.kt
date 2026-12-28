package com.flick.sender.logs.upload

import com.flick.sender.logs.LogBundle
import com.flick.sender.logs.LogMasker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant
import java.util.Random
import java.util.zip.GZIPInputStream

class UploadBatchTest {

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilli()

    private val phone = LogBundle.Phone("1.0.500", 500, "16", "Google", "Pixel 9")
    private val now = ms("2026-12-28T19:00:05.000Z")

    private fun input(
        devices: List<BatchDevice>,
        cursors: Map<String, Cursor> = emptyMap(),
        tvStatus: List<String> = emptyList(),
        dropped: List<String> = emptyList(),
        names: Map<String, Int> = emptyMap(),
        expiry: TokenExpiry = TokenExpiry.At(ms("2027-12-28T19:00:00Z")),
    ) = BatchInput(now, UploadBatch.name(now), phone, "-05:00", expiry, tvStatus, devices, cursors, dropped, LogMasker(names))

    private fun section(name: String, vararg lines: String) = BatchSection(name, lines.asSequence())

    private fun text(file: ByteArray): String = GZIPInputStream(ByteArrayInputStream(file)).readBytes().toString(Charsets.UTF_8)

    @Test
    fun theLayoutOfAOnePartBatch() {
        val built = UploadBatch.build(
            input(
                devices = listOf(
                    BatchDevice(
                        "phone", "phone",
                        listOf(
                            section("snapshot", "app: 1.0.500"),
                            section("journal", "2026-12-28T18:00:00.000Z cast_start retry=none"),
                            section("log"),
                            BatchSection("exits", emptySequence(), unavailable = "needs Android 11"),
                            section("system", "2026-12-28 18:00:01.000  1  2 W Tag: hi"),
                        ),
                    ),
                    BatchDevice("tvid", "TV 1", listOf(section("snapshot", "app: 1.0.499"), section("journal"))),
                ),
                tvStatus = listOf("copy from 2026-12-28T18:30:00.000Z (30 min ago), Flick 1.0.499 (499)"),
            ),
        )
        assertEquals("20261228T190005Z", built.name)
        assertEquals(1, built.parts.size)
        assertEquals(
            """
            Flick log upload v1
            batch: 20261228T190005Z
            part: 1/1
            phone: Flick 1.0.500 (500), Android 16, Google Pixel 9
            zone: -05:00
            token_expires: 2027-12-28
            TV 1: copy from 2026-12-28T18:30:00.000Z (30 min ago), Flick 1.0.499 (499)
            gaps: none
            masked: addresses, names, links, paths, tokens

            #### phone
            == snapshot
            app: 1.0.500
            == journal
            2026-12-28T18:00:00.000Z cast_start retry=none
            == log
            (none)
            == exits
            (unavailable: needs Android 11)
            == system
            2026-12-28 18:00:01.000  1  2 W Tag: hi

            #### TV 1
            == snapshot
            app: 1.0.499
            == journal
            (none)

            """.trimIndent(),
            text(built.parts.single()),
        )
        assertEquals(
            mapOf("phone/journal" to Cursor(ms("2026-12-28T18:00:00Z"), 1), "phone/system" to Cursor(ms("2026-12-28T18:00:01Z"), 1)),
            built.cursors,
        )
    }

    @Test
    fun expiryAndGapsLines() {
        assertEquals("none", UploadBatch.expiry(TokenExpiry.None))
        assertEquals("unknown", UploadBatch.expiry(TokenExpiry.Unknown))
        val gap = Gap("TV 1", "log", ms("2026-12-27T01:00:00Z"), ms("2026-12-27T09:30:00Z"))
        assertEquals(
            "TV 1 log 2026-12-27T01:00:00.000Z to 2026-12-27T09:30:00.000Z; outbox batch 20261201T000000Z deleted unsent",
            UploadBatch.gapsLine(listOf(gap), listOf("20261201T000000Z")),
        )
    }

    @Test
    fun cursorsCarryLinesIntoExactlyOneBatchAndGapsAreNamed() {
        val journal = arrayOf(
            "2026-12-28T10:00:00.000Z a",
            "2026-12-28T11:00:00.000Z b",
        )
        val first = UploadBatch.build(input(listOf(BatchDevice("phone", "phone", listOf(section("journal", *journal))))))
        assertTrue(text(first.parts.single()).contains("2026-12-28T10:00:00.000Z a\n2026-12-28T11:00:00.000Z b\n"))

        // A day later the journal has rotated past the first batch's cursor.
        val later = arrayOf("2026-12-28T12:00:00.000Z c", "2026-12-28T13:00:00.000Z d")
        val second = UploadBatch.build(
            input(listOf(BatchDevice("phone", "phone", listOf(section("journal", *later)))), cursors = first.cursors),
        )
        val body = text(second.parts.single())
        assertTrue(body.contains("gaps: phone journal 2026-12-28T11:00:00.000Z to 2026-12-28T12:00:00.000Z\n"))
        assertFalse(body.contains(" a\n"))
        assertEquals(Cursor(ms("2026-12-28T13:00:00Z"), 1), second.cursors["phone/journal"])

        // And nothing new: nothing sent, no gap, the cursor stays.
        val third = UploadBatch.build(
            input(listOf(BatchDevice("phone", "phone", listOf(section("journal", *later)))), cursors = second.cursors),
        )
        assertTrue(text(third.parts.single()).contains("gaps: none\n"))
        assertTrue(text(third.parts.single()).contains("== journal\n(none)\n"))
        assertEquals(second.cursors, third.cursors)
    }

    @Test
    fun cursorsAreKeptPerDeviceKeyNotPerLabel() {
        val line = "2026-12-28T10:00:00.000Z x"
        val built = UploadBatch.build(
            input(
                listOf(BatchDevice("tv-a", "TV 1", listOf(section("journal", line))), BatchDevice("tv-b", "TV 2", listOf(section("journal")))),
                cursors = mapOf("tv-b/journal" to Cursor(5L, 1)),
            ),
        )
        assertEquals(Cursor(ms("2026-12-28T10:00:00Z"), 1), built.cursors["tv-a/journal"])
        assertEquals(Cursor(5L, 1), built.cursors["tv-b/journal"])
    }

    @Test
    fun theWholeTextIsMaskedTokensAndNamesIncluded() {
        val token = "gh" + "p_" + "A1b2C3d4E5".repeat(4)
        val built = UploadBatch.build(
            input(
                listOf(
                    BatchDevice(
                        "phone", "phone",
                        listOf(
                            section(
                                "log",
                                "2026-12-28T10:00:00.000Z I [ws] peer=192.168.1.20 name=Living Room",
                                "2026-12-28T10:00:01.000Z I [x] auth $token at https://api.github.com/repos/o/n/contents/x",
                                "2026-12-28T10:00:02.000Z I [x] open /storage/emulated/0/Movies/a b.mkv",
                            ),
                        ),
                    ),
                ),
                tvStatus = listOf("live, Flick 1.0.499 (499), TV clock +0 s vs phone"),
                names = mapOf("Living Room" to 1),
            ),
        )
        val text = text(built.parts.single())
        assertTrue(text.contains("peer=*.*.1.20 name=TV 1\n"))
        assertTrue(text.contains("auth <token> at https://api.github.com\n"))
        assertTrue(text.contains("open <path>\n"))
        assertFalse(text.contains("192.168"))
        assertFalse(text.contains(token))
        assertFalse(text.contains("Living Room"))
    }

    @Test
    fun aBuildGivesWayWhenAsked() {
        val lines = (0 until 5_000).map { "2026-12-28T10:00:00.000Z line $it" }
        var asked = 0
        try {
            UploadBatch.build(input(listOf(BatchDevice("phone", "phone", listOf(BatchSection("log", lines.asSequence())))))) {
                ++asked > 2
            }
            throw AssertionError("not aborted")
        } catch (_: BatchAborted) {
        }
    }

    @Test
    fun largeBatchesSplitIntoWholeLinePartsUnderTheBound() {
        val random = Random(7)
        val lines = (0 until 40_000).map { i ->
            val noise = (0 until 12).joinToString("") { Integer.toHexString(random.nextInt()) }
            "2026-12-28T10:%02d:%02d.%03dZ I [x] %d %s".format(i / 3_600 % 60, i / 60 % 60, i % 1000, i, noise)
        }
        val built = UploadBatch.build(
            input(
                listOf(
                    BatchDevice("phone", "phone", listOf(section("snapshot", "app: 1"), BatchSection("log", lines.asSequence()))),
                    BatchDevice("tv", "TV 1", listOf(section("journal", "2026-12-28T10:00:00.000Z tv"))),
                ),
            ),
        )
        assertTrue("expected several parts, got ${built.parts.size}", built.parts.size >= 3)
        val back = ArrayList<String>()
        built.parts.forEachIndexed { index, file ->
            assertTrue("part ${index + 1} is ${file.size} bytes", file.size <= BatchParts.LIMIT)
            val text = text(file)
            assertTrue(text.startsWith("Flick log upload v1\nbatch: ${built.name}\npart: ${index + 1}/${built.parts.size}\n"))
            val body = text.substringAfter(UploadBatch.MASKED + "\n")
            if (index > 0) assertTrue("part ${index + 1} does not carry its device and section", body.startsWith("\n#### phone\n== log\n"))
            back += body.lines()
        }
        val logLines = back.filter { it.startsWith("2026-12-28T10:") && it.contains(" I [x] ") }
        assertEquals(lines, logLines)
        assertTrue(back.contains("2026-12-28T10:00:00.000Z tv"))
    }

    @Test
    fun partsHoldWholeLinesAtASmallBound() {
        val parts = BatchParts(limit = 8 * 1024, reserve = 1024)
        parts.device("phone")
        parts.section("log")
        val random = Random(3)
        val lines = (0 until 400).map { "line $it " + (0 until 8).joinToString("") { Integer.toHexString(random.nextInt()) } }
        lines.forEach(parts::line)
        val bodies = parts.finish()
        assertTrue(bodies.size > 2)
        val seen = ArrayList<String>()
        for (body in bodies) {
            val file = BatchParts.file("H\n", body, limit = 8 * 1024)
            assertTrue(file.size <= 8 * 1024)
            val text = text(file)
            assertTrue(text.startsWith("H\n\n#### phone\n== log\n"))
            seen += text.removePrefix("H\n\n#### phone\n== log\n").trimEnd('\n').split('\n')
        }
        assertEquals(lines, seen)
    }

    @Test
    fun anOverlongLineIsCutRatherThanSplit() {
        val parts = BatchParts()
        parts.device("phone")
        parts.section("log")
        parts.line("x".repeat(BatchParts.MAX_LINE_CHARS + 10))
        val text = text(BatchParts.file("", parts.finish().single()))
        assertTrue(text.endsWith("x (cut)\n"))
    }

    @Test
    fun namesAndFileNames() {
        assertEquals("20261228T190005Z", UploadBatch.name(now))
        assertEquals(now, UploadBatch.nameMs("20261228T190005Z"))
        assertEquals("20261228T190005Z-p2of3.txt.gz", UploadBatch.fileName("20261228T190005Z", 2, 3))
    }

    @Test
    fun rollingSectionsNeverReportGaps() {
        val cursors = mapOf(
            "phone/system" to Cursor(ms("2026-12-27T10:00:00Z"), 1),
            "phone/exits" to Cursor(ms("2026-12-27T10:00:00Z"), 1),
            "phone/journal" to Cursor(ms("2026-12-27T10:00:00Z"), 1),
        )
        val built = UploadBatch.build(
            input(
                listOf(
                    BatchDevice(
                        "phone", "phone",
                        listOf(
                            section("journal", "2026-12-28T10:00:00.000Z j"),
                            section("exits", "2026-12-28T10:00:00.000Z reason=ANR"),
                            section("system", "2026-12-28 10:00:00.000 W s"),
                        ),
                    ),
                ),
                cursors = cursors,
            ),
        )
        assertEquals(listOf("journal"), built.gaps.map { it.section })
        val text = text(built.parts.single())
        assertTrue(text.contains("gaps: phone journal "))
        assertFalse(text.contains("phone system"))
        assertFalse(text.contains("phone exits"))
    }

    @Test
    fun aTvSectionThatSaysUnavailableKeepsSayingItUnderACursor() {
        val report = "== snapshot\napp: 1\n== journal\n(none)\n== log\n(unavailable: log busy)\n== exits\n(unavailable: needs Android 11)\n== system\n2026-12-28 10:00:00.000 W s\n"
        val built = UploadBatch.build(
            input(
                listOf(BatchDevice("tv", "TV 1", ReportSections.parse(report))),
                cursors = mapOf("tv/log" to Cursor(1L, 1), "tv/exits" to Cursor(1L, 1), "tv/journal" to Cursor(1L, 1)),
            ),
        )
        val text = text(built.parts.single())
        assertTrue(text, text.contains("== journal\n(none)\n== log\n(unavailable: log busy)\n== exits\n(unavailable: needs Android 11)\n"))
        assertTrue(text.contains("gaps: none\n"))
    }
}

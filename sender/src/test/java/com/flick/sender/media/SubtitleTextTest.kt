package com.flick.sender.media

import com.flick.sender.media.SubtitleText.Format
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

/**
 * What the phone does to a downloaded subtitle before the TV ever sees it: read it in the
 * right encoding, name it for the format it really is, and re-emit SubRip in the exact
 * shape Media3's SubripParser accepts.
 */
class SubtitleTextTest {

    /** Media3 1.10.1 SubripParser's timing pattern, matched against the whole line. */
    private val media3Timing = Regex(
        """\s*((?:(\d+):)?(\d+):(\d+)(?:,(\d+))?)\s*-->\s*((?:(\d+):)?(\d+):(\d+)(?:,(\d+))?)\s*""",
    )

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun decode(bytes: ByteArray, hint: String? = null) = SubtitleText.decode(bytes, hint)

    // ---- decode ----

    @Test fun plainUtf8IsReadAsUtf8() {
        val decoded = decode("Ça va? 日本".toByteArray(Charsets.UTF_8))
        assertEquals("Ça va? 日本", decoded.text)
        assertEquals("UTF-8", decoded.charset)
    }

    @Test fun aUtf8BomIsHonouredAndStripped() {
        val decoded = decode(bytes(0xEF, 0xBB, 0xBF) + "café".toByteArray(Charsets.UTF_8), "ru")
        assertEquals("café", decoded.text)
        assertEquals("UTF-8", decoded.charset)
    }

    @Test fun aUtf16LeBomIsHonouredAndStripped() {
        val decoded = decode(bytes(0xFF, 0xFE) + "Привет".toByteArray(Charsets.UTF_16LE))
        assertEquals("Привет", decoded.text)
        assertEquals("UTF-16LE", decoded.charset)
    }

    @Test fun aUtf16BeBomIsHonouredAndStripped() {
        val decoded = decode(bytes(0xFE, 0xFF) + "Hello".toByteArray(Charsets.UTF_16BE))
        assertEquals("Hello", decoded.text)
        assertEquals("UTF-16BE", decoded.charset)
    }

    @Test fun bomLessUtf16LeIsRecognisedByItsNuls() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nHello there\n"
        val decoded = decode(text.toByteArray(Charsets.UTF_16LE))
        assertEquals(text, decoded.text)
        assertEquals("UTF-16LE", decoded.charset)
    }

    @Test fun bomLessUtf16BeIsRecognisedByItsNuls() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nHello there\n"
        assertEquals(text, decode(text.toByteArray(Charsets.UTF_16BE)).text)
    }

    @Test fun invalidUtf8WithNoHintFallsBackToWindows1252() {
        val decoded = decode("café".toByteArray(Charset.forName("windows-1252")))
        assertEquals("café", decoded.text)
        assertEquals("windows-1252", decoded.charset)
    }

    @Test fun aRussianHintReadsWindows1251() {
        val decoded = decode("Привет мир".toByteArray(Charset.forName("windows-1251")), "ru")
        assertEquals("Привет мир", decoded.text)
        assertEquals("windows-1251", decoded.charset)
    }

    @Test fun aPolishHintReadsWindows1250() {
        val decoded = decode("Łódź".toByteArray(Charset.forName("windows-1250")), "pl")
        assertEquals("Łódź", decoded.text)
        assertEquals("windows-1250", decoded.charset)
    }

    @Test fun simplifiedChineseReadsGbk() {
        val decoded = decode("你好世界".toByteArray(Charset.forName("GBK")), "zh-CN")
        assertEquals("你好世界", decoded.text)
        assertEquals("GBK", decoded.charset)
    }

    @Test fun traditionalChineseReadsBig5() {
        val decoded = decode("你好世界".toByteArray(Charset.forName("Big5")), "zh-TW")
        assertEquals("你好世界", decoded.text)
        assertEquals("Big5", decoded.charset)
    }

    @Test fun anUnknownHintNeverThrows() {
        val decoded = decode(bytes(0xC3, 0x28, 0xFF), "??-!!")
        assertEquals("windows-1252", decoded.charset)
    }

    // ---- detect ----

    @Test fun webVttIsDetectedFromItsHeader() {
        assertEquals(Format.WebVtt, SubtitleText.detect("\n\nWEBVTT\n\n00:01.000 --> 00:02.000\nHi\n"))
    }

    @Test fun ssaIsDetectedFromASectionHeader() {
        assertEquals(Format.Ssa, SubtitleText.detect("[Script Info]\nTitle: x\n"))
        assertEquals(Format.Ssa, SubtitleText.detect("; comment\n[EVENTS]\nFormat: Layer\n"))
    }

    @Test fun subRipIsDetectedFromATimingLine() {
        assertEquals(Format.SubRip, SubtitleText.detect("1\n00:00:01,000 --> 00:00:02,000\nHi\n"))
        assertEquals(Format.SubRip, SubtitleText.detect("0:00:01.5 --> 0:00:02.25  X1:100\nHi\n"))
    }

    @Test fun anythingElseIsNoFormat() {
        assertNull(SubtitleText.detect("{100}{200}Hello|World\n{300}{400}Bye\n"))
        assertNull(SubtitleText.detect("<!DOCTYPE html><html><body>Bad gateway</body></html>"))
        assertNull(SubtitleText.detect(""))
        assertNull(SubtitleText.detect("\n \n"))
    }

    // ---- canonicalSrt ----

    private fun assertMedia3Shape(srt: String) {
        val lines = srt.split('\n')
        var timings = 0
        lines.forEachIndexed { index, line ->
            if (!line.contains("-->")) return@forEachIndexed
            timings++
            assertTrue("timing not in Media3 shape: $line", media3Timing.matches(line))
            assertTrue(index > 0)
            Integer.parseInt(lines[index - 1])
        }
        assertTrue(timings > 0)
        assertTrue(srt.endsWith("\n"))
    }

    @Test fun aDotSeparatorBecomesAComma() {
        val out = SubtitleText.canonicalSrt("1\n00:00:01.500 --> 00:00:02.5\nHi\n")
        assertEquals("1\n00:00:01,500 --> 00:00:02,500\nHi\n", out)
        assertMedia3Shape(out)
    }

    @Test fun paddedAndBomPrefixedIndicesAreRenumbered() {
        val out = SubtitleText.canonicalSrt(
            "\uFEFF1\n00:00:01,000 --> 00:00:02,000\nA\n\n2 \n00:00:03,000 --> 00:00:04,000\nB\n",
        )
        assertEquals(
            "1\n00:00:01,000 --> 00:00:02,000\nA\n\n2\n00:00:03,000 --> 00:00:04,000\nB\n",
            out,
        )
        assertMedia3Shape(out)
    }

    @Test fun missingIndicesAreSupplied() {
        val out = SubtitleText.canonicalSrt("00:00:01,000 --> 00:00:02,000\nA\n\n00:00:03,000 --> 00:00:04,000\nB")
        assertEquals(
            "1\n00:00:01,000 --> 00:00:02,000\nA\n\n2\n00:00:03,000 --> 00:00:04,000\nB\n",
            out,
        )
    }

    @Test fun cuesWithNoBlankLineBetweenThemStaySeparate() {
        val out = SubtitleText.canonicalSrt(
            "1\n00:00:01,000 --> 00:00:02,000\nA\n2\n00:00:03,000 --> 00:00:04,000\nB\n",
        )
        assertEquals(
            "1\n00:00:01,000 --> 00:00:02,000\nA\n\n2\n00:00:03,000 --> 00:00:04,000\nB\n",
            out,
        )
    }

    @Test fun crlfAndLoneCrEndLines() {
        val expected = "1\n00:00:01,000 --> 00:00:02,000\nA\n\n2\n00:00:03,000 --> 00:00:04,000\nB\n"
        assertEquals(
            expected,
            SubtitleText.canonicalSrt("1\r\n00:00:01,000 --> 00:00:02,000\r\nA\r\n\r\n2\r\n00:00:03,000 --> 00:00:04,000\r\nB\r\n"),
        )
        assertEquals(
            expected,
            SubtitleText.canonicalSrt("1\r00:00:01,000 --> 00:00:02,000\rA\r\r2\r00:00:03,000 --> 00:00:04,000\rB\r"),
        )
    }

    @Test fun trailingPositionTextIsDropped() {
        val out = SubtitleText.canonicalSrt("1\n00:00:01,000 --> 00:00:02,000  X1:100 X2:600 Y1:50 Y2:80\nA\n")
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\nA\n", out)
        assertMedia3Shape(out)
    }

    @Test fun multiLineTextAndMarkupAreKeptVerbatim() {
        val out = SubtitleText.canonicalSrt("1\n00:00:01,000 --> 00:00:02,000\n{\\an8}<i>Line one</i>\n- Line two\n")
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\n{\\an8}<i>Line one</i>\n- Line two\n", out)
    }

    @Test fun aCueWithoutTextIsDroppedAndTheRestRenumbered() {
        val out = SubtitleText.canonicalSrt(
            "1\n00:00:01,000 --> 00:00:02,000\n\n2\n00:00:03,000 --> 00:00:04,000\nB\n\n" +
                "7\n00:00:05,000 --> 00:00:06,000\nC\n",
        )
        assertEquals(
            "1\n00:00:03,000 --> 00:00:04,000\nB\n\n2\n00:00:05,000 --> 00:00:06,000\nC\n",
            out,
        )
        assertMedia3Shape(out)
    }

    @Test fun hoursAreOptionalAndLongFilmsKeepTheirHours() {
        val out = SubtitleText.canonicalSrt("01:02.003 --> 123:00:00,000\nA\n")
        assertEquals("1\n00:01:02,003 --> 123:00:00,000\nA\n", out)
        assertMedia3Shape(out)
    }

    @Test fun aMessyFileComesOutInMedia3sShape() {
        val messy = "\uFEFF1 \r\n0:00:01.5 --> 0:00:02.25 X1:1\r\n<i>A</i>\r\n2\r\n" +
            "00:00:03,000-->00:00:04,000\r\nB\r\nb\r\n\r\n\r\n 3\r\n00:00:05,000 --> 00:00:06,000\r\nC"
        assertMedia3Shape(SubtitleText.canonicalSrt(messy))
    }

    // ---- normalize ----

    @Test fun subRipIsNormalizedToUtf8WithoutABom() {
        val source = "1\r\n00:00:01.000 --> 00:00:02.000\r\nПривет\r\n".toByteArray(Charset.forName("windows-1251"))
        val normalized = required(SubtitleText.normalize(source, "ru", "sub"))
        assertEquals(Format.SubRip, normalized.format)
        assertEquals("srt", normalized.extension)
        assertEquals("windows-1251", normalized.charset)
        assertEquals(1, normalized.cues)
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\nПривет\n", normalized.bytes.toString(Charsets.UTF_8))
        assertFalse(normalized.bytes[0] == 0xEF.toByte())
    }

    @Test fun webVttContentIsNamedVttWhateverTheServerCalledIt() {
        val source = bytes(0xEF, 0xBB, 0xBF) + "\r\n\r\nWEBVTT\r\n\r\n00:01.000 --> 00:02.000\r\nHi\r\n".toByteArray()
        val normalized = required(SubtitleText.normalize(source, "en", "srt"))
        assertEquals(Format.WebVtt, normalized.format)
        assertEquals("vtt", normalized.extension)
        assertNull(normalized.cues)
        val text = normalized.bytes.toString(Charsets.UTF_8)
        assertTrue(text.startsWith("WEBVTT"))
        assertFalse(text.contains('\r'))
    }

    @Test fun subRipContentIsNamedSrtEvenWhenTheServerSaidVtt() {
        val normalized = required(
            SubtitleText.normalize("1\n00:00:01,000 --> 00:00:02,000\nHi\n".toByteArray(), "en", "vtt"),
        )
        assertEquals("srt", normalized.extension)
    }

    @Test fun ssaKeepsItsSsaExtensionOtherwiseAss() {
        val ssa = "[Script Info]\r\nScriptType: v4.00\r\n[Events]\r\n".toByteArray()
        assertEquals("ssa", SubtitleText.normalize(ssa, "en", "ssa")?.extension)
        assertEquals("ass", SubtitleText.normalize(ssa, "en", "srt")?.extension)
        assertEquals("ass", SubtitleText.normalize(ssa, "en", null)?.extension)
        assertFalse(SubtitleText.normalize(ssa, "en", null)!!.bytes.toString(Charsets.UTF_8).contains('\r'))
    }

    @Test fun unreadableContentNormalizesToNothing() {
        assertNull(SubtitleText.normalize("{1}{25}Hello\n".toByteArray(), "en", "sub"))
        assertNull(SubtitleText.normalize("<html>502</html>".toByteArray(), "en", "srt"))
        assertNull(SubtitleText.normalize(ByteArray(0), null, null))
        assertNull(SubtitleText.normalize("1\n00:00:01,000 --> 00:00:02,000\n\n".toByteArray(), "en", "srt"))
    }

    private fun <T : Any> required(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}

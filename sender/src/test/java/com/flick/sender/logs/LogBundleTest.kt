package com.flick.sender.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class LogBundleTest {

    private val now = 1_796_782_503_120L // 2026-12-09T02:15:03.120Z
    private val hour = 3_600_000L
    private val phone = LogBundle.Phone("1.0.1250", 1250, "15", "Google", "Pixel 8")

    private fun copy(copiedAt: Long, text: String = "== snapshot\napp: 1.0.1240\n") = TvLogCopy(
        TvLogRecord(copiedAt, 1240, "1.0.1240", copiedAt, text.length, "00".repeat(32)), text,
    )

    private fun live(text: String, tvNow: Long) =
        LogBundle.Tv.Live(FetchedLogs(1244, "1.0.1244", tvNow, ByteArray(0), text), now)

    @Test
    fun theHeaderAndSectionsFollowTheLayout() {
        val bundle = LogBundle.build(
            now, ZoneId.of("America/New_York"), phone, "== snapshot\napp: 1.0.1250\n",
            listOf(
                live("== snapshot\napp: 1.0.1244\n", now + 3_400),
                LogBundle.Tv.Copy(copy(now - 5 * hour - 10_000)),
                LogBundle.Tv.NoCopy,
                LogBundle.Tv.TooOld(null),
                LogBundle.Tv.TooOld(copy(now - 20 * 60_000)),
            ),
            mapOf("Living Room" to 1, "Den" to 2),
        )
        val expected = """
            Flick logs
            made: 2026-12-09T02:15:03.120Z (phone zone -05:00)
            phone: Flick 1.0.1250 (1250), Android 15, Google Pixel 8
            TV 1: live, Flick 1.0.1244 (1244), TV clock +3 s vs phone
            TV 2: copy from 2026-12-08T21:14:53.120Z (5 h ago), Flick 1.0.1240 (1240)
            TV 3: no copy yet
            TV 4: Flick too old to send logs
            TV 5: Flick too old to send logs, copy from 2026-12-09T01:55:03.120Z (20 min ago), Flick 1.0.1240 (1240)
            masked: addresses, names, links, paths

            #### phone
            == snapshot
            app: 1.0.1250

            #### TV 1
            == snapshot
            app: 1.0.1244

            #### TV 2
            == snapshot
            app: 1.0.1240

            #### TV 5
            == snapshot
            app: 1.0.1240

        """.trimIndent()
        assertEquals(expected, bundle)
    }

    @Test
    fun theWholeFileIsMaskedAndNoTvNameSurvives() {
        val bundle = LogBundle.build(
            now, ZoneId.of("UTC"), phone, "x peer=192.168.1.20 name=Living Room\n",
            listOf(live("y host=192.168.1.30 tv=Den\n", now - 2_600)),
            mapOf("Living Room" to 1, "Den" to 2),
        )
        assertTrue(bundle.contains("made: 2026-12-09T02:15:03.120Z (phone zone +00:00)"))
        assertTrue(bundle.contains("TV clock -3 s vs phone"))
        assertTrue(bundle.contains("x peer=*.*.1.20 name=TV 1"))
        assertTrue(bundle.contains("y host=*.*.1.30 tv=TV 2"))
        assertFalse(bundle.contains("Living"))
        assertFalse(bundle.contains("192.168"))
    }

    @Test
    fun theFileNameUsesLocalTime() {
        assertEquals("flick-logs-20261208-2115.txt", LogBundle.fileName(now, ZoneId.of("America/New_York")))
        assertEquals("flick-logs-20261209-0215.txt", LogBundle.fileName(now, ZoneId.of("UTC")))
    }

    @Test
    fun agesAndSkews() {
        assertEquals("0 min ago", LogBundle.age(-5))
        assertEquals("59 min ago", LogBundle.age(hour - 1))
        assertEquals("1 h ago", LogBundle.age(hour))
        assertEquals("49 h ago", LogBundle.age(49 * hour + 1))
        assertEquals("+0 s", LogBundle.skew(400))
        assertEquals("-2 s", LogBundle.skew(-1_600))
        assertEquals("+05:30", LogBundle.offset(ZoneId.of("Asia/Kolkata"), now))
    }

    @Test
    fun copyAgeWording() {
        assertEquals(CopyAge.JustNow, CopyAge.of(59_999))
        assertEquals(CopyAge.Minutes(1), CopyAge.of(60_000))
        assertEquals(CopyAge.Hours(1), CopyAge.of(hour))
        assertEquals(CopyAge.Hours(47), CopyAge.of(48 * hour - 1))
        assertEquals(CopyAge.Days(2), CopyAge.of(48 * hour))
    }
}

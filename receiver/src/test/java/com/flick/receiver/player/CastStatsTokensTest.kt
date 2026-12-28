package com.flick.receiver.player

import com.flick.receiver.util.JournalLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CastStatsTokensTest {

    @Test fun videoTokens() {
        assertEquals("hevc", CastStatsTokens.video("video/hevc", "hvc1.2.4.L153"))
        assertEquals("avc", CastStatsTokens.video("video/avc", null))
        assertEquals("dvhe", CastStatsTokens.video("video/dolby-vision", "dvhe.08.06"))
        assertEquals("dvh1", CastStatsTokens.video("video/dolby-vision", "dvh1.08.06"))
        assertEquals("dv", CastStatsTokens.video("video/dolby-vision", null))
        assertEquals("av1", CastStatsTokens.video("video/av01", null))
        assertEquals("other", CastStatsTokens.video("video/x-unknown", null))
        assertEquals("none", CastStatsTokens.video(null, null))
    }

    @Test fun hdrTokens() {
        assertEquals("dv", CastStatsTokens.hdr("video/dolby-vision", 6))
        assertEquals("hdr10", CastStatsTokens.hdr("video/hevc", 6))
        assertEquals("hlg", CastStatsTokens.hdr("video/hevc", 7))
        assertEquals("none", CastStatsTokens.hdr("video/avc", 3))
        assertEquals("none", CastStatsTokens.hdr(null, -1))
    }

    @Test fun decoderNamesFitTheJournalGrammar() {
        assertEquals("c2_mtk_dvhe_sth_decoder", CastStatsTokens.decoder("c2.mtk.dvhe.sth.decoder"))
        assertEquals("OMX_google_h264_decoder", CastStatsTokens.decoder("OMX.google.h264.decoder"))
        assertEquals("c2_goldfish_h264_decoder", CastStatsTokens.decoder("c2.goldfish.h264.decoder"))
        assertEquals("none", CastStatsTokens.decoder(null))
        val long = CastStatsTokens.decoder("c2.vendor.some-very-long.decoder.name.secure.tunneled")
        assertEquals(40, long.length)
        assertEquals("d1_x", CastStatsTokens.decoder("1.x"))
    }

    @Test fun everyFieldIsAValidJournalValue() {
        val stats = CastStats(1, 2L, 3L, 4_000L, "video/hevc", null, 6, 2160, "c2.mtk.hevc.decoder", 25_000_000)
        val fields = CastStatsTokens.fields(stats)
        fields.forEach { (key, value) -> assertFalse("$key=$value", JournalLine.value(value) == JournalLine.INVALID) }
        assertEquals("4", fields.toMap()["watched_s"].toString())
        assertEquals(25_000, fields.toMap()["peak_kbps"])
        assertFalse(CastStatsTokens.fields(CastStats.NONE).toMap().containsKey("peak_kbps"))
    }
}

class PlayTimeWindowTest {
    @Test fun windowsAddUpAndTheOpenOneCounts() {
        val window = PlayTimeWindow()
        assertEquals(0L, window.totalMs(1_000L))
        window.onPlaying(true, 0L)
        window.onPlaying(true, 500L)
        assertEquals("a repeated play does not restart the window", 1_000L, window.totalMs(1_000L))
        window.onPlaying(false, 2_000L)
        assertEquals(2_000L, window.totalMs(9_000L))
        window.onPlaying(false, 9_500L)
        window.onPlaying(true, 10_000L)
        assertEquals(3_000L, window.totalMs(11_000L))
        window.reset()
        assertEquals(0L, window.totalMs(20_000L))
    }

    @Test fun averageAndPeakAreNeverRelabelled() {
        val avgOnly = CastStats.NONE.copy(averageBitrate = 8_000_000)
        val fields = CastStatsTokens.fields(avgOnly).toMap()
        assertFalse(fields.containsKey("peak_kbps"))
        assertEquals(8_000, fields["avg_kbps"])
    }
}

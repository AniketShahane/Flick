package com.flick.sender.net

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubtitleLoadsTest {

    @Test fun formatsComeFromTheExtensionOnly() {
        assertEquals("srt", SubtitleLoads.formatOf("Some.Film.2020.en.SRT"))
        assertEquals("vtt", SubtitleLoads.formatOf("vtt"))
        assertEquals("ass", SubtitleLoads.formatOf("a.b.ass"))
        assertEquals("unknown", SubtitleLoads.formatOf("film.sub"))
        assertEquals("unknown", SubtitleLoads.formatOf(null))
        assertEquals("unknown", SubtitleLoads.formatOf("noextension"))
    }

    @Test fun languageCodesBecomeTokens() {
        assertEquals("en", SubtitleLoads.languageToken("en"))
        assertEquals("pt_br", SubtitleLoads.languageToken("pt-BR"))
        assertEquals("unknown", SubtitleLoads.languageToken("English subtitles"))
        assertEquals("unknown", SubtitleLoads.languageToken(null))
    }

    @Test fun theSourceIsReadFromTheUri() {
        val cache = "/data/user/0/com.flick.sender/cache"
        assertEquals("sidecar", SubtitleLoads.sourceOf(Uri.parse("content://docs/document/1"), cache))
        assertEquals("opensubtitles", SubtitleLoads.sourceOf(Uri.fromFile(java.io.File("$cache/subtitles/a.srt")), cache))
        assertEquals("remembered", SubtitleLoads.sourceOf(Uri.fromFile(java.io.File("/data/user/0/com.flick.sender/files/s/a.srt")), cache))
    }
}

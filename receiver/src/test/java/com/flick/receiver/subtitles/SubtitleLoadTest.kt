package com.flick.receiver.subtitles

import com.flick.receiver.util.JournalLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SubtitleLoadTest {

    @Test fun formatsByLabel() {
        assertEquals("srt", SubtitleLoad.formatOfLabel("Film.en.srt"))
        assertEquals("vtt", SubtitleLoad.formatOfLabel("a.WEBVTT"))
        assertEquals("ass", SubtitleLoad.formatOfLabel("a.ass "))
        assertEquals("ssa", SubtitleLoad.formatOfLabel("a.ssa"))
        assertEquals("unknown", SubtitleLoad.formatOfLabel("no extension"))
        assertEquals("unknown", SubtitleLoad.formatOfLabel(null))
    }

    @Test fun formatsByMime() {
        assertEquals("srt", SubtitleLoad.formatOfMime("application/x-subrip"))
        assertEquals("vtt", SubtitleLoad.formatOfMime("text/vtt"))
        assertEquals("ass", SubtitleLoad.formatOfMime("text/x-ssa"))
        assertEquals("ttml", SubtitleLoad.formatOfMime("application/ttml+xml"))
        assertEquals("unknown", SubtitleLoad.formatOfMime("application/pgs"))
        assertEquals("unknown", SubtitleLoad.formatOfMime(null))
    }

    @Test fun theLineFitsTheGrammar() {
        val line = JournalLine.format(0L, "subtitle_load", SubtitleLoad.fields("sidecar", "load", "srt", "fail", "HttpDataSourceException"))
        assertFalse(line, line.contains(JournalLine.INVALID))
        assertEquals("1970-01-01T00:00:00.000Z subtitle_load source=sidecar step=load format=srt result=fail cause=HttpDataSourceException", line)
    }
}

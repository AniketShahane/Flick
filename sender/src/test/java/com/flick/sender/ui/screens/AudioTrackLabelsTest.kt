package com.flick.sender.ui.screens

import com.flick.sender.net.AudioTrack
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioTrackLabelsTest {
    private val words = AudioTrackWords(
        track = { "Track $it" },
        mono = "Mono",
        stereo = "Stereo",
        surround51 = "5.1",
        surround71 = "7.1",
        channels = { "$it channels" },
        format = { it.name },
    )
    private val english = Locale.ENGLISH

    private fun track(index: Int, lang: String, name: String = "", mime: String = "audio/eac3", ch: Int = 6) =
        AudioTrack(index, lang, name, mime, ch, ok = true, selected = false)

    private fun label(track: AudioTrack) = AudioTrackLabels.label(track, words, english)

    @Test fun aRowIsNamedByItsLanguageInThePhonesLocale() {
        assertEquals(AudioTrackLabel("Hindi", listOf("5.1", "DOLBY_DIGITAL_PLUS")), label(track(0, "hi")))
        assertEquals("Hindi", AudioTrackLabels.languageName("HI", english))
        assertEquals("anglais", AudioTrackLabels.languageName("en", Locale.FRENCH)?.lowercase(Locale.FRENCH))
        assertEquals("English", AudioTrackLabels.languageName("en-US", english))
        assertEquals("English", AudioTrackLabels.languageName("eng", english))
    }

    @Test fun anUnnamedLanguageFallsBackToTheTitleThenTheNumber() {
        assertNull(AudioTrackLabels.languageName("und", english))
        assertNull(AudioTrackLabels.languageName("zz9", english))
        assertEquals(AudioTrackLabel("Commentary", listOf("Stereo")), label(track(1, "und", "Commentary", "audio/x-unknown", 2)))
        assertEquals(AudioTrackLabel("Track 3", listOf("Mono", "AAC")), label(track(2, "und", mime = "audio/mp4a-latm", ch = 1)))
    }

    @Test fun theTitleIsShownOnlyWhereItSaysMoreThanTheLanguage() {
        assertEquals(listOf("Director's commentary", "Stereo", "AAC"), label(track(1, "en", "Director's commentary", "audio/mp4a-latm", 2)).detail)
        assertEquals(listOf("5.1", "DOLBY_DIGITAL_PLUS"), label(track(1, "en", "english")).detail)
    }

    @Test fun channelLayoutsReadAsViewersKnowThem() {
        assertNull(AudioTrackLabels.channels(0, words))
        assertEquals("Mono", AudioTrackLabels.channels(1, words))
        assertEquals("Stereo", AudioTrackLabels.channels(2, words))
        assertEquals("5.1", AudioTrackLabels.channels(6, words))
        assertEquals("7.1", AudioTrackLabels.channels(8, words))
        assertEquals("3 channels", AudioTrackLabels.channels(3, words))
    }

    @Test fun formatsAreNamedByTheirTradeNamesAndUnknownOnesAreLeftOut() {
        val expected = mapOf(
            "audio/eac3-joc" to AudioFormat.DOLBY_ATMOS,
            "audio/eac3" to AudioFormat.DOLBY_DIGITAL_PLUS,
            "audio/ac3" to AudioFormat.DOLBY_DIGITAL,
            "audio/true-hd" to AudioFormat.DOLBY_TRUEHD,
            "audio/vnd.dts" to AudioFormat.DTS,
            "audio/vnd.dts.hd" to AudioFormat.DTS_HD,
            "audio/vnd.dts.hd;profile=lbr" to AudioFormat.DTS_HD,
            "audio/vnd.dts.uhd;profile=p2" to AudioFormat.DTS_X,
            "audio/mp4a-latm" to AudioFormat.AAC,
            "audio/opus" to AudioFormat.OPUS,
            "audio/flac" to AudioFormat.FLAC,
            "audio/mpeg" to AudioFormat.MP3,
            "audio/raw" to AudioFormat.PCM,
        )
        expected.forEach { (mime, format) -> assertEquals(mime, format, AudioTrackLabels.format(mime)) }
        assertNull(AudioTrackLabels.format("unknown"))
        assertNull(AudioTrackLabels.format("audio/x-ms-wma"))
        assertEquals(listOf("Stereo"), label(track(0, "en", mime = "unknown", ch = 2)).detail)
    }

    @Test fun twoTracksThatWouldReadAlikeAreToldApartByNumber() {
        val labels = AudioTrackLabels.labels(
            listOf(track(0, "en"), track(1, "en"), track(2, "en", mime = "audio/ac3"), track(3, "hi")),
            words,
            english,
        )
        assertEquals(listOf("5.1", "DOLBY_DIGITAL_PLUS", "Track 1"), labels[0].detail)
        assertEquals(listOf("5.1", "DOLBY_DIGITAL_PLUS", "Track 2"), labels[1].detail)
        assertEquals(listOf("5.1", "DOLBY_DIGITAL"), labels[2].detail)
        assertEquals(listOf("5.1", "DOLBY_DIGITAL_PLUS"), labels[3].detail)
    }
}

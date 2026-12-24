package com.flick.sender.media

import com.flick.sender.net.AudioTrack
import com.flick.sender.net.AudioTrackVia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioTrackMemoryTest {
    private fun track(
        index: Int,
        lang: String,
        name: String = "",
        mime: String = "audio/eac3",
        ch: Int = 6,
        ok: Boolean = true,
        sel: Boolean = false,
    ) = AudioTrack(index, lang, name, mime, ch, ok, sel)

    private fun film(index: Int, lang: String, name: String = "", mime: String = "audio/eac3", ch: Int = 6) =
        AudioTrackFilmRecord(index, lang, name, mime, ch, updatedAtEpochMs = 1L)

    private val dual = listOf(
        track(0, "hi", sel = true),
        track(1, "en", mime = "audio/mp4a-latm", ch = 2),
    )

    @Test fun theFilmsTrackIsPutBackAtItsIndex() {
        assertEquals(
            AudioTrackRecall(1, AudioTrackVia.FILM),
            AudioTrackMemoryPolicy.recall(dual, film(1, "en", mime = "audio/mp4a-latm", ch = 2), null),
        )
    }

    @Test fun nothingIsSentForATrackAlreadyPlaying() {
        assertNull(AudioTrackMemoryPolicy.recall(dual, film(0, "hi"), null))
        // ...and the show's language does not get a second say over the film's own record.
        assertNull(AudioTrackMemoryPolicy.recall(dual, film(0, "hi"), AudioTrackShowRecord("en", 1L)))
    }

    @Test fun aMovedTrackIsFoundByItsFactsWhenUnique() {
        val reordered = listOf(
            track(0, "en", mime = "audio/mp4a-latm", ch = 2, sel = true),
            track(1, "hi", name = "Theatrical"),
        )
        assertEquals(
            AudioTrackRecall(1, AudioTrackVia.FILM),
            AudioTrackMemoryPolicy.recall(reordered, film(0, "hi", name = "Theatrical"), null),
        )
    }

    @Test fun twoEqualCandidatesAreNoAnswer() {
        val twins = listOf(
            track(0, "en", mime = "audio/mp4a-latm", ch = 2, sel = true),
            track(1, "hi"),
            track(2, "hi"),
        )
        // Index 0 is no longer the remembered track, and two tracks match its facts.
        assertNull(AudioTrackMemoryPolicy.recall(twins, film(0, "hi"), null))
    }

    @Test fun anUnplayableRememberedTrackIsNeverAskedFor() {
        val tracks = listOf(track(0, "hi", sel = true), track(1, "en", mime = "audio/vnd.dts", ok = false))
        assertNull(AudioTrackMemoryPolicy.recall(tracks, film(1, "en", mime = "audio/vnd.dts"), null))
    }

    @Test fun anEpisodeTakesTheShowsLanguage() {
        assertEquals(
            AudioTrackRecall(1, AudioTrackVia.SHOW),
            AudioTrackMemoryPolicy.recall(dual, null, AudioTrackShowRecord("en", 1L)),
        )
        // Case is not a language difference.
        assertEquals(
            AudioTrackRecall(1, AudioTrackVia.SHOW),
            AudioTrackMemoryPolicy.recall(dual, null, AudioTrackShowRecord("EN", 1L)),
        )
    }

    @Test fun theShowsLanguageLeavesAnAlreadyMatchingTrackAlone() {
        val tracks = listOf(track(0, "en", sel = true), track(1, "en", name = "Commentary"))
        assertNull(AudioTrackMemoryPolicy.recall(tracks, null, AudioTrackShowRecord("en", 1L)))
    }

    @Test fun theShowsLanguageTakesTheFirstPlayableTrackOfIt() {
        val tracks = listOf(
            track(0, "hi", sel = true),
            track(1, "en", mime = "audio/vnd.dts", ok = false),
            track(2, "en"),
            track(3, "en", name = "Commentary"),
        )
        assertEquals(
            AudioTrackRecall(2, AudioTrackVia.SHOW),
            AudioTrackMemoryPolicy.recall(tracks, null, AudioTrackShowRecord("en", 1L)),
        )
        assertNull(AudioTrackMemoryPolicy.recall(tracks, null, AudioTrackShowRecord("ta", 1L)))
    }

    @Test fun aFilmRecordThatMatchesNothingFallsBackToTheShow() {
        assertEquals(
            AudioTrackRecall(1, AudioTrackVia.SHOW),
            AudioTrackMemoryPolicy.recall(dual, film(4, "ta"), AudioTrackShowRecord("en", 1L)),
        )
    }

    @Test fun noMemoryLeavesTheTvAlone() {
        assertNull(AudioTrackMemoryPolicy.recall(dual, null, null))
    }

    @Test fun anEpisodeHasAShowKeyAndAFilmDoesNot() {
        assertEquals("name:severance", AudioTrackMemoryPolicy.showKey("Severance (2022) - S02E01.mkv"))
        assertEquals(
            AudioTrackMemoryPolicy.showKey("Severance.S02E03.2160p.mkv"),
            AudioTrackMemoryPolicy.showKey("Severance (2022) - S02E01.mkv"),
        )
        assertNull(AudioTrackMemoryPolicy.showKey("Perfect Days (2023).mp4"))
    }

    @Test fun recordsRoundTripAndAnythingElseReadsAsNothing() {
        val record = AudioTrackFilmRecord(1, "en", "Director's: commentary", "audio/eac3-joc", 8, 1_700_000_000_000L)
        assertEquals(record, AudioTrackMemoryCodec.decodeFilm(AudioTrackMemoryCodec.encodeFilm(record)))
        val show = AudioTrackShowRecord("hi", 5L)
        assertEquals(show, AudioTrackMemoryCodec.decodeShow(AudioTrackMemoryCodec.encodeShow(show)))

        assertNull(AudioTrackMemoryCodec.decodeFilm("not json"))
        assertNull(AudioTrackMemoryCodec.decodeFilm("""{"i":16,"l":"en","n":"","m":"audio/eac3","c":6,"u":1}"""))
        assertNull(AudioTrackMemoryCodec.decodeFilm("""{"i":1,"l":"e n","n":"","m":"audio/eac3","c":6,"u":1}"""))
        assertNull(AudioTrackMemoryCodec.decodeFilm("""{"i":1,"l":"en","n":" padded","m":"audio/eac3","c":6,"u":1}"""))
        assertNull(AudioTrackMemoryCodec.decodeFilm("""{"i":1,"l":"en","n":"","m":"audio/eac3","c":33,"u":1}"""))
        assertNull(AudioTrackMemoryCodec.decodeFilm("""{"i":1,"l":"en","n":"","m":"audio/eac3","c":6,"u":-1}"""))
        assertNull(AudioTrackMemoryCodec.decodeFilm("""{"i":1,"l":"en","n":"","m":"audio/eac3","c":6}"""))
        assertNull(AudioTrackMemoryCodec.decodeFilm("""{"i":1.5,"l":"en","n":"","m":"audio/eac3","c":6,"u":1}"""))
        assertNull(AudioTrackMemoryCodec.decodeShow("""{"l":"und","u":1}"""))
        assertNull(AudioTrackMemoryCodec.decodeShow("""{"l":"en","u":1,"x":0}"""))
    }

    @Test fun aFullStoreDropsItsOldestRecord() {
        val records = List(AudioTrackMemoryPolicy.MAX_FILMS) { "film_$it" to (it + 10L) }
        assertEquals("film_0", AudioTrackMemoryPolicy.evicted(records, AudioTrackMemoryPolicy.MAX_FILMS))
        assertNull(AudioTrackMemoryPolicy.evicted(records.drop(1), AudioTrackMemoryPolicy.MAX_FILMS))
        // An unreadable record sorts first.
        assertEquals("bad", AudioTrackMemoryPolicy.evicted(records.drop(1) + ("bad" to -1L), AudioTrackMemoryPolicy.MAX_FILMS))
    }

    @Test fun readingWithoutWaitingTreatsLoadingAsNoMemory() {
        assertEquals(null to null, rememberedAudioTrack(AudioTrackMemoryState.Loading, "fp", "name:x"))
        val ready = AudioTrackMemoryState.Ready(
            mapOf("fp" to film(1, "en")),
            mapOf("name:x" to AudioTrackShowRecord("en", 1L)),
        )
        assertEquals(film(1, "en") to AudioTrackShowRecord("en", 1L), rememberedAudioTrack(ready, "fp", "name:x"))
        assertEquals(film(1, "en") to null, rememberedAudioTrack(ready, "fp", null))
    }
}

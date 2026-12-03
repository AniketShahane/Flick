package com.flick.sender.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SynopsisContentTest {

    private val film = FilmDetails(overview = "A hacker learns the truth.", tagline = "Believe.", year = 1999)
    private val show = FilmDetails(overview = "Office workers split their memories.", tagline = "Work. Life. Balance.", year = 2022)

    @Test fun aFilmReadsAsItAlwaysHas() {
        val card = SynopsisContent.of("The Matrix", film, season = null, episode = null, episodeName = null, episodeOverview = null)!!
        assertEquals(Synopsis(1999, null, "The Matrix", null, "A hacker learns the truth.", "Believe.", episodeOwn = false), card)
    }

    @Test fun aFilmWithNothingToSayHasNoCard() {
        assertNull(SynopsisContent.of("Home Video", null, null, null, null, null))
        assertNull(SynopsisContent.of("Home Video", film.copy(overview = "  "), null, null, null, null))
    }

    @Test fun anEpisodeReadsItsOwnPremiseAndName() {
        val card = SynopsisContent.of("Severance", show, 2, 1, "Hello, Ms. Cobel", "Mark returns to\n\nthe office.")!!
        assertEquals(EpisodeMark(2, 1), card.episode)
        assertEquals("Severance", card.title)
        assertEquals("Hello, Ms. Cobel", card.episodeName)
        assertEquals("Mark returns to the office.", card.overview)
        assertTrue(card.episodeOwn)
        assertNull("the show's year is not the episode's date line", card.year)
        assertNull("the show's tagline is not the episode's story", card.tagline)
    }

    @Test fun anEpisodeTmdbHasNotWrittenUpFallsBackToItsShow() {
        val card = SynopsisContent.of("Severance", show, 2, 10, "Cold Harbor", null)!!
        assertEquals("Office workers split their memories.", card.overview)
        assertEquals("Cold Harbor", card.episodeName)
        assertEquals("Work. Life. Balance.", card.tagline)
        assertEquals(EpisodeMark(2, 10), card.episode)
        assertFalse(card.episodeOwn)
    }

    @Test fun anEpisodeTmdbDoesNotKnowAtAllIsItsShowsCardWithItsPlace() {
        val card = SynopsisContent.of("Severance", show, 3, 1, null, null)!!
        assertEquals("Office workers split their memories.", card.overview)
        assertNull(card.episodeName)
        assertEquals(EpisodeMark(3, 1), card.episode)
    }

    @Test fun anEpisodeWithOnlyItsOwnPremiseStillHasACard() {
        val card = SynopsisContent.of("Severance", null, 1, 1, "Good News About Hell", "Mark is promoted.")!!
        assertEquals("Mark is promoted.", card.overview)
        assertTrue(card.episodeOwn)
    }

    @Test fun anEpisodeWithNothingAnywhereHasNoCard() {
        assertNull(SynopsisContent.of("Severance", null, 1, 1, "Good News About Hell", null))
        assertNull(SynopsisContent.of("Severance", show.copy(overview = null), 1, 1, null, " "))
    }

    @Test fun placeholderNamesAreDropped() {
        listOf("Episode 4", "episode 12", "Episode #3", "Ep. 7", "EP 2", "Episode #1.4", "Episode 1.4", "Episode 1x04", "TBA", "tbd", "To Be Announced").forEach {
            assertTrue(it, SynopsisContent.isPlaceholderName(it))
        }
        listOf("Chapter One: The Vanishing of Will Byers", "Episode 4: A New Hope", "Pilot", "4", "Episodes").forEach {
            assertFalse(it, SynopsisContent.isPlaceholderName(it))
        }
        val card = SynopsisContent.of("Example", show, 1, 4, "Episode 4", "Something happens.")!!
        assertNull(card.episodeName)
    }

    @Test fun aPilotNamedAfterItsShowIsNotTheTitleTwice() {
        val card = SynopsisContent.of("Severance", show, 1, 1, "  severance ", "It begins.")!!
        assertNull(card.episodeName)
    }

    @Test fun specialsKeepSeasonZero() {
        val card = SynopsisContent.of("Severance", show, 0, 3, "Main Titles", "A look behind the scenes.")!!
        assertEquals(EpisodeMark(0, 3), card.episode)
    }

    @Test fun onlyAWholeMarkMakesAnEpisode() {
        // A season with no episode is not an episode's card: the film path reads it.
        val card = SynopsisContent.of("Severance", show, 2, null, "Hello, Ms. Cobel", "Mark returns.")!!
        assertNull(card.episode)
        assertNull(card.episodeName)
        assertEquals("Office workers split their memories.", card.overview)
        assertEquals(2022, card.year)
    }
}

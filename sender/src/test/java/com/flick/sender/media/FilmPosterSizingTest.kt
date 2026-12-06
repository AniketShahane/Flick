package com.flick.sender.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmPosterSizingTest {

    @Test fun theHeroPosterIsTheSmallestListedWidthThatCoversTheSeat() {
        // 260 dp seat: 260 px at mdpi, 676 at a 2.6x FHD+ phone, 910 at 3.5x QHD.
        assertEquals("w342", FilmPosterPolicy.heroPosterWidth(1f))
        assertEquals("w500", FilmPosterPolicy.heroPosterWidth(1.75f))
        assertEquals("w780", FilmPosterPolicy.heroPosterWidth(2.6f))
        assertEquals("w780", FilmPosterPolicy.heroPosterWidth(3f))
        assertEquals("original", FilmPosterPolicy.heroPosterWidth(3.5f))
    }

    @Test fun aListedWidthExactlyAtTheSeatIsEnough() {
        // 780 / 260 = 3.0 exactly; one pixel more needs the original.
        assertEquals("w780", FilmPosterPolicy.widthFor(260f, 3f, intArrayOf(342, 500, 780)))
        assertEquals("original", FilmPosterPolicy.widthFor(260f, 3.01f, intArrayOf(342, 500, 780)))
    }

    @Test fun theLogoSlotUsesTmdbsLogoWidths() {
        // 200 dp slot: 200 px, 400 px, 525 px, 750 px.
        assertEquals("w300", FilmPosterPolicy.heroLogoWidth(1f))
        assertEquals("w500", FilmPosterPolicy.heroLogoWidth(2f))
        assertEquals("original", FilmPosterPolicy.heroLogoWidth(2.625f))
        assertEquals("original", FilmPosterPolicy.heroLogoWidth(3.75f))
    }

    @Test fun aDensityAndroidNeverReportsAsksForTheOriginal() {
        listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY).forEach { density ->
            assertEquals(density.toString(), "original", FilmPosterPolicy.heroPosterWidth(density))
        }
    }

    @Test fun everyPickedWidthBuildsAUrl() {
        listOf(1f, 2f, 2.6f, 3.5f).forEach { density ->
            val width = FilmPosterPolicy.heroPosterWidth(density)
            assertEquals("https://image.tmdb.org/t/p/$width/a.jpg", FilmPosterPolicy.imageUrl("/a.jpg", width))
        }
    }

    @Test fun onlyKeysOlderArtRulesWroteAreRetired() {
        val current = FilmPosterQuery("Example Movie", 2024, show = false).cacheKey
        assertTrue(current.startsWith(FilmPosterPolicy.CACHE_KEY_VERSION))
        val keys = listOf(current, "v1|movie|example|2024", "v2|tv|show|", "example", "v3|tv|show|")
        assertEquals(
            listOf("v1|movie|example|2024", "v2|tv|show|", "example"),
            FilmPosterPolicy.retiredCacheKeys(keys),
        )
        assertEquals(emptyList<String>(), FilmPosterPolicy.retiredCacheKeys(listOf(current)))
    }

    @Test fun onlyAnUnmeteredLinkTheMomentBeforeLackedIsAnArrival() {
        assertTrue(FilmPosterPolicy.unmeteredArrived(wasUnmetered = false, validated = true, unmetered = true))
        assertFalse(FilmPosterPolicy.unmeteredArrived(wasUnmetered = true, validated = true, unmetered = true))
        assertFalse(FilmPosterPolicy.unmeteredArrived(wasUnmetered = false, validated = true, unmetered = false))
        assertFalse(FilmPosterPolicy.unmeteredArrived(wasUnmetered = false, validated = false, unmetered = true))
    }
}

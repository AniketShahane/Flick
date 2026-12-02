package com.flick.receiver.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The points this TV holds, and what of them outlives the process. */
class ResumePointsTest {

    @Test fun aStoppedFilmIsFoundByTheCastThatPicksItUp() {
        val points = ResumePoints()

        points.onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        assertEquals(614_000L, points.startMs(FILM, 599_200L))
    }

    @Test fun aPointBelongsToOnePhoneAndOneFile() {
        val points = ResumePoints()
        points.onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        assertEquals(599_200L, points.startMs(FILM.copy(keyId = "key-b"), 599_200L))
        assertEquals(599_200L, points.startMs(FILM.copy(title = "Another film"), 599_200L))
        assertEquals(599_200L, points.startMs(FILM.copy(durationMs = FILM.durationMs + 1L), 599_200L))
    }

    @Test fun aForgottenFilmStartsWhereItIsAsked() {
        val points = ResumePoints()
        points.onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        points.forget(FILM)

        assertEquals(599_200L, points.startMs(FILM, 599_200L))
    }

    @Test fun aNewerStopReplacesTheOlder() {
        val points = ResumePoints()
        points.onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        points.onStopped(FILM, heardMs = 900_000L, positionMs = 900_000L)

        assertEquals(900_000L, points.startMs(FILM, 899_000L))
        assertEquals(599_200L, points.startMs(FILM, 599_200L))
    }

    /** A film that ran to its end takes the point it had with it. */
    @Test fun aFilmThatReachedItsEndDropsItsPoint() {
        val points = ResumePoints()
        points.onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        points.onStopped(FILM, heardMs = FILM.durationMs, positionMs = FILM.durationMs)

        assertEquals(599_200L, points.startMs(FILM, 599_200L))
    }

    @Test fun thePointsOutliveTheProcess() {
        val storage = MemoryStorage()
        ResumePoints(storage).onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        val reopened = ResumePoints(storage)

        assertEquals(614_000L, reopened.startMs(FILM, 599_200L))
    }

    @Test fun aForgottenPointIsGoneFromTheStoreToo() {
        val storage = MemoryStorage()
        val points = ResumePoints(storage)
        points.onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        points.forget(FILM)

        assertEquals(599_200L, ResumePoints(storage).startMs(FILM, 599_200L))
    }

    /** A viewing record must not name the film or the phone. */
    @Test fun theStoreNamesNeitherTheFilmNorThePhone() {
        val storage = MemoryStorage()
        ResumePoints(storage).onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        val stored = storage.encoded!!
        assertFalse(stored.contains(FILM.title))
        assertFalse(stored.contains(FILM.keyId!!))
    }

    @Test fun aDamagedStoreCostsOnlyTheDamagedLines() {
        val storage = MemoryStorage()
        ResumePoints(storage).onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)
        storage.encoded = "garbage\n${storage.encoded}\nabc 1 two 3\n\nabc 1 2\n 1 2 3"

        val reopened = ResumePoints(storage)

        assertEquals(614_000L, reopened.startMs(FILM, 599_200L))
    }

    @Test fun anEmptyStoreHoldsNothing() {
        assertEquals(599_200L, ResumePoints(MemoryStorage()).startMs(FILM, 599_200L))
        assertNull(MemoryStorage().load())
    }

    @Test fun theOldestPointGoesWhenTheStoreIsFull() {
        val points = ResumePoints()
        val films = (0..ResumePointPolicy.MAX_POINTS).map { FILM.copy(title = "Film $it") }

        films.forEach { points.onStopped(it, heardMs = 600_000L, positionMs = 614_000L) }

        assertEquals(599_200L, points.startMs(films.first(), 599_200L))
        assertEquals(614_000L, points.startMs(films[1], 599_200L))
        assertEquals(614_000L, points.startMs(films.last(), 599_200L))
    }

    /** Stopping a film again makes it the newest, so it is not the next to go. */
    @Test fun aFilmStoppedAgainIsTheNewest() {
        val points = ResumePoints()
        val films = (0 until ResumePointPolicy.MAX_POINTS).map { FILM.copy(title = "Film $it") }
        films.forEach { points.onStopped(it, heardMs = 600_000L, positionMs = 614_000L) }

        points.onStopped(films.first(), heardMs = 700_000L, positionMs = 700_000L)
        points.onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        assertEquals(700_000L, points.startMs(films.first(), 699_000L))
        assertEquals(599_200L, points.startMs(films[1], 599_200L))
    }

    @Test fun anOldPointIsNotUsed() {
        var now = 1_000_000_000_000L
        val points = ResumePoints(wallClock = { now })
        points.onStopped(FILM, heardMs = 600_000L, positionMs = 614_000L)

        now += ResumePointPolicy.MAX_AGE_MS + 1L

        assertEquals(599_200L, points.startMs(FILM, 599_200L))
    }

    @Test fun theDigestIsStableAndTellsFilmsApart() {
        assertEquals(FILM.digest(), FILM.copy().digest())
        assertTrue(FILM.digest() != FILM.copy(keyId = null).digest())
        // The separator keeps a title that ends in digits from running into the duration.
        assertTrue(FilmKey("k", "Film 1", 23L).digest() != FilmKey("k", "Film ", 123L).digest())
        assertEquals(32, FILM.digest().length)
    }

    private class MemoryStorage : ResumePointStorage {
        var encoded: String? = null
        override fun load(): String? = encoded
        override fun save(encoded: String) { this.encoded = encoded }
    }

    private companion object {
        val FILM = FilmKey(keyId = "key-a", title = "Perfect Days", durationMs = 7_200_000L)
    }
}

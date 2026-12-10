package com.flick.sender.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryReloadPolicyTest {

    private data class Row(val uri: String, val name: String, val dateModified: Long, val size: Long, val durationMs: Long)

    private val film = Row("content://media/1", "Film.mkv", 100, 4_000, 7_200_000)
    private val clip = Row("content://media/2", "Clip.mp4", 200, 50, 60_000)

    @Test fun theFirstReadIsAlwaysPublished() {
        assertTrue(LibraryReloadPolicy.worthPublishing(null, listOf(film), complete = true))
        assertTrue(LibraryReloadPolicy.worthPublishing(null, emptyList<Row>(), complete = false))
    }

    @Test fun theSameRowsWithTheSameVerdictAreNotPublishedAgain() {
        val published = PublishedRead(listOf(film, clip), complete = true)
        assertFalse(LibraryReloadPolicy.worthPublishing(published, listOf(film, clip), complete = true))
    }

    @Test fun anyChangeATileWouldShowIsPublished() {
        val published = PublishedRead(listOf(film, clip), complete = true)
        listOf(
            listOf(film.copy(dateModified = 101), clip),
            listOf(film.copy(size = 4_001), clip),
            listOf(film.copy(durationMs = 7_200_001), clip),
            listOf(film.copy(uri = "content://media/3"), clip),
            listOf(film.copy(name = "Renamed.mkv"), clip),
            listOf(film),
            listOf(film, clip, clip.copy(uri = "content://media/4")),
            listOf(clip, film),
        ).forEach { rows ->
            assertTrue(rows.toString(), LibraryReloadPolicy.worthPublishing(published, rows, complete = true))
        }
    }

    @Test fun aChangedVerdictIsPublishedEvenWithTheSameRows() {
        val published = PublishedRead(listOf(film), complete = true)
        assertTrue(LibraryReloadPolicy.worthPublishing(published, listOf(film), complete = false))
    }

    @Test fun aResumeDuringTheCreationReadForTheSameAccessIsRedundant() {
        assertTrue(LibraryReloadPolicy.resumeReadRedundant(MediaAccess.FULL, MediaAccess.FULL))
        assertTrue(LibraryReloadPolicy.resumeReadRedundant(MediaAccess.PARTIAL, MediaAccess.PARTIAL))
    }

    @Test fun aResumeWithNothingInFlightOrADifferentAccessReadsAgain() {
        assertFalse(LibraryReloadPolicy.resumeReadRedundant(null, MediaAccess.FULL))
        assertFalse(LibraryReloadPolicy.resumeReadRedundant(MediaAccess.FULL, MediaAccess.PARTIAL))
        assertFalse(LibraryReloadPolicy.resumeReadRedundant(MediaAccess.PARTIAL, MediaAccess.FULL))
        assertFalse(LibraryReloadPolicy.resumeReadRedundant(MediaAccess.NONE, MediaAccess.NONE))
    }

    @Test fun aChangedLibraryAlwaysWalksItsArt() {
        assertTrue(LibraryReloadPolicy.artWalkDue(changed = true, settled = true, walking = true, retryAtMs = 9_000L, nowMs = 1_000L))
    }

    @Test fun anUnchangedLibraryWithASettledWalkDoesNotWalkAgain() {
        assertFalse(LibraryReloadPolicy.artWalkDue(changed = false, settled = true, walking = false, retryAtMs = 0L, nowMs = 1_000L))
    }

    @Test fun aCancelledWalkRunsAgainOnTheNextRead() {
        assertTrue(LibraryReloadPolicy.artWalkDue(changed = false, settled = false, walking = false, retryAtMs = 0L, nowMs = 1_000L))
        assertFalse(LibraryReloadPolicy.artWalkDue(changed = false, settled = false, walking = true, retryAtMs = 0L, nowMs = 1_000L))
    }

    @Test fun aWalkThatLeftArtUnfetchedRunsAgainOnlyAfterTheBackOff() {
        assertFalse(LibraryReloadPolicy.artWalkDue(changed = false, settled = false, walking = false, retryAtMs = 9_000L, nowMs = 8_999L))
        assertTrue(LibraryReloadPolicy.artWalkDue(changed = false, settled = false, walking = false, retryAtMs = 9_000L, nowMs = 9_000L))
    }
}

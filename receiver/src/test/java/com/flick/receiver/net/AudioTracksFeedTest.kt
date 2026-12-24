package com.flick.receiver.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a listing goes on the wire: dedupe, forced answers and the reattach resend rule. */
class AudioTracksFeedTest {

    private val a = listing(sel = 0)
    private val b = listing(sel = 1)

    @Test fun theFirstListingOfACastIsSentAndAnUnchangedOneIsNot() {
        val feed = AudioTracksFeed()
        assertTrue(feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0))
        assertFalse(feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 10))
        assertFalse(feed.offer(CAST, listing(sel = 0), forced = false, deliverable = true, lease = 1, nowMs = 20))
    }

    @Test fun anyChangedFieldIsSent() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0)
        assertTrue(feed.offer(CAST, b, forced = false, deliverable = true, lease = 1, nowMs = 10))
        assertTrue(feed.offer(CAST, listing(sel = 1, ok1 = false), forced = false, deliverable = true, lease = 1, nowMs = 20))
    }

    @Test fun aForcedListingIsAlwaysSentEvenUnchanged() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0)
        assertTrue(feed.offer(CAST, a, forced = true, deliverable = true, lease = 1, nowMs = 10))
        assertTrue(feed.offer(CAST, a, forced = true, deliverable = true, lease = 1, nowMs = 20))
    }

    @Test fun aCastHoldsAListingOnlyOnceOneWasOffered() {
        val feed = AudioTracksFeed()
        assertFalse(feed.holds(CAST))
        feed.offer(CAST, a, forced = false, deliverable = false, lease = 1, nowMs = 0)
        assertTrue(feed.holds(CAST))
        assertFalse(feed.holds(OTHER))
        feed.offer(OTHER, b, forced = false, deliverable = false, lease = 1, nowMs = 10)
        assertFalse(feed.holds(CAST))
    }

    @Test fun nothingIsSentWithoutALeaseButTheListingIsRemembered() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0)
        assertFalse(feed.offer(CAST, b, forced = true, deliverable = false, lease = 1, nowMs = 10))
        // The reattach carries what changed while the phone was away.
        assertEquals(b, feed.reattach(CAST, lease = 2, nowMs = 60_000))
    }

    /**
     * An up-to-date phone whose socket died quietly — a TV-remote pick queued on it never
     * arrived — gets the current listing on EVERY reattach, however many there are.
     */
    @Test fun everyReattachResendsTheCurrentListingWhenNothingLooksLikeAnOldPhone() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0)
        var now = 0L
        for (lease in 2L..10L) {
            now += 30_000
            assertEquals("lease $lease", a, feed.reattach(CAST, lease, now))
        }
        // The lost pick: queued on lease 10 and gone with it; lease 11 carries it.
        feed.offer(CAST, b, forced = false, deliverable = true, lease = 10, nowMs = now + 1_000)
        assertEquals(b, feed.reattach(CAST, lease = 11, nowMs = now + 20_000))
    }

    /**
     * The old phone's loop: every listing closes its socket and it redials at once. The
     * ready listing plus two resends, then nothing unchanged — three drops per cast.
     */
    @Test fun anOldPhonesRedialLoopIsCutAfterTwoSuspiciousReattaches() {
        val feed = AudioTracksFeed()
        assertTrue(feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0))
        assertEquals(a, feed.reattach(CAST, lease = 2, nowMs = 1_500))
        assertEquals(a, feed.reattach(CAST, lease = 3, nowMs = 3_000))
        assertNull(feed.reattach(CAST, lease = 4, nowMs = 4_500))
        // Restrained for the rest of the cast, suspicious or not...
        assertNull(feed.reattach(CAST, lease = 5, nowMs = 60_000))
        // ...but a change still goes out, on a reattach or live.
        feed.offer(CAST, b, forced = false, deliverable = false, lease = 5, nowMs = 61_000)
        assertEquals(b, feed.reattach(CAST, lease = 6, nowMs = 62_000))
        assertNull(feed.reattach(CAST, lease = 7, nowMs = 63_000))
    }

    @Test fun aReattachLongAfterTheLastEmitIsNotSuspicious() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0)
        // Exactly at the window's edge is no longer inside it.
        assertEquals(a, feed.reattach(CAST, lease = 2, nowMs = AudioTracksFeed.SUSPICION_WINDOW_MS))
        assertEquals(a, feed.reattach(CAST, lease = 3, nowMs = 2 * AudioTracksFeed.SUSPICION_WINDOW_MS))
        assertEquals(a, feed.reattach(CAST, lease = 4, nowMs = 3 * AudioTracksFeed.SUSPICION_WINDOW_MS))
        assertEquals(a, feed.reattach(CAST, lease = 5, nowMs = 4 * AudioTracksFeed.SUSPICION_WINDOW_MS))
    }

    /** Suspicion is about the listing on the PREVIOUS socket, never one that went out on this lease. */
    @Test fun aRecentEmitOnTheSameLeaseIsNotSuspicious() {
        val feed = AudioTracksFeed()
        for (lease in 1L..5L) {
            feed.offer(CAST, a, forced = true, deliverable = true, lease = lease, nowMs = lease * 100_000)
            assertEquals("lease $lease", a, feed.reattach(CAST, lease, nowMs = lease * 100_000 + 10))
        }
    }

    /** A recent emit only counts when it was sent; a remembered, undelivered listing is not one. */
    @Test fun anUndeliveredListingIsNotAnEmit() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0)
        var now = 100_000L
        for (lease in 2L..6L) {
            feed.offer(CAST, a, forced = true, deliverable = false, lease = lease - 1, nowMs = now)
            assertEquals("lease $lease", a, feed.reattach(CAST, lease, now + 1_000))
            now += 100_000
        }
    }

    /** A reattach resend counts as the last emit, so the next identical offer is deduped. */
    @Test fun aReattachResendIsTheLastEmit() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = false, lease = 1, nowMs = 0)
        assertEquals(a, feed.reattach(CAST, lease = 2, nowMs = 10))
        assertFalse(feed.offer(CAST, a, forced = false, deliverable = true, lease = 2, nowMs = 20))
    }

    @Test fun aReattachWithNoListingOrForAnotherCastCarriesNone() {
        val feed = AudioTracksFeed()
        assertNull(feed.reattach(CAST, lease = 1, nowMs = 0))
        feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0)
        assertNull(feed.reattach(OTHER, lease = 2, nowMs = 60_000))
    }

    @Test fun aNewCastStartsWithAFreshBudgetAndNoMemory() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true, lease = 1, nowMs = 0)
        feed.reattach(CAST, lease = 2, nowMs = 1_000)
        feed.reattach(CAST, lease = 3, nowMs = 2_000)
        assertNull(feed.reattach(CAST, lease = 4, nowMs = 3_000))
        assertTrue(feed.offer(OTHER, a, forced = false, deliverable = true, lease = 4, nowMs = 4_000))
        assertEquals(a, feed.reattach(OTHER, lease = 5, nowMs = 5_000))
        assertEquals(a, feed.reattach(OTHER, lease = 6, nowMs = 6_000))
        assertNull(feed.reattach(OTHER, lease = 7, nowMs = 7_000))
        // ...and the old cast's state is gone with it.
        assertNull(feed.reattach(CAST, lease = 8, nowMs = 8_000))
    }

    private fun listing(sel: Int, ok1: Boolean = true): List<Map<String, Any?>> = listOf(
        linkedMapOf("index" to 0, "lang" to "en", "name" to "", "mime" to "audio/opus", "ch" to 2, "ok" to true, "sel" to (sel == 0)),
        linkedMapOf("index" to 1, "lang" to "hi", "name" to "", "mime" to "audio/opus", "ch" to 2, "ok" to ok1, "sel" to (sel == 1)),
    )

    private companion object {
        const val CAST = "MDEyMzQ1Njc4OWFiY2RlZg"
        const val OTHER = "ZmVkY2JhOTg3NjU0MzIxMA"
    }
}

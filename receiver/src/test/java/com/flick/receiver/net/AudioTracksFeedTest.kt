package com.flick.receiver.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a listing goes on the wire: dedupe, forced answers and the reattach budget. */
class AudioTracksFeedTest {

    private val a = listing(sel = 0)
    private val b = listing(sel = 1)

    @Test fun theFirstListingOfACastIsSentAndAnUnchangedOneIsNot() {
        val feed = AudioTracksFeed()
        assertTrue(feed.offer(CAST, a, forced = false, deliverable = true))
        assertFalse(feed.offer(CAST, a, forced = false, deliverable = true))
        assertFalse(feed.offer(CAST, listing(sel = 0), forced = false, deliverable = true))
    }

    @Test fun anyChangedFieldIsSent() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true)
        assertTrue(feed.offer(CAST, b, forced = false, deliverable = true))
        assertTrue(feed.offer(CAST, listing(sel = 1, ok1 = false), forced = false, deliverable = true))
    }

    @Test fun aForcedListingIsAlwaysSentEvenUnchanged() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true)
        assertTrue(feed.offer(CAST, a, forced = true, deliverable = true))
        assertTrue(feed.offer(CAST, a, forced = true, deliverable = true))
    }

    @Test fun nothingIsSentWithoutALeaseButTheListingIsRemembered() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true)
        assertFalse(feed.offer(CAST, b, forced = true, deliverable = false))
        // The reattach carries what changed while the phone was away.
        assertEquals(b, feed.reattach(CAST))
    }

    @Test fun aReattachResendsAtMostTwiceThenOnlyAChange() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true)
        assertEquals(a, feed.reattach(CAST))
        assertEquals(a, feed.reattach(CAST))
        assertNull(feed.reattach(CAST))
        assertNull(feed.reattach(CAST))
        feed.offer(CAST, b, forced = false, deliverable = false)
        assertEquals(b, feed.reattach(CAST))
        assertNull(feed.reattach(CAST))
    }

    /** A reattach resend counts as the last emit, so the next identical offer is deduped. */
    @Test fun aReattachResendIsTheLastEmit() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = false)
        assertEquals(a, feed.reattach(CAST))
        assertFalse(feed.offer(CAST, a, forced = false, deliverable = true))
    }

    @Test fun aReattachWithNoListingOrForAnotherCastCarriesNone() {
        val feed = AudioTracksFeed()
        assertNull(feed.reattach(CAST))
        feed.offer(CAST, a, forced = false, deliverable = true)
        assertNull(feed.reattach(OTHER))
    }

    @Test fun aNewCastStartsWithAFreshBudgetAndNoMemory() {
        val feed = AudioTracksFeed()
        feed.offer(CAST, a, forced = false, deliverable = true)
        feed.reattach(CAST); feed.reattach(CAST)
        assertTrue(feed.offer(OTHER, a, forced = false, deliverable = true))
        assertEquals(a, feed.reattach(OTHER))
        assertEquals(a, feed.reattach(OTHER))
        assertNull(feed.reattach(OTHER))
        // ...and the old cast's state is gone with it.
        assertNull(feed.reattach(CAST))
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

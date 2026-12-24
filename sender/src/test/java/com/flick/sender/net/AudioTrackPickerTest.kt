package com.flick.sender.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule that makes `setAudioTrack` safe to send at all: never without a listing for the
 * exact cast being driven, never for a track that listing does not offer as playable. An
 * un-updated TV never sends a listing and closes the control socket on the verb, so every
 * refusal below is a dropped socket that did not happen.
 */
class AudioTrackPickerTest {
    private val cast = "MDEyMzQ1Njc4OWFiY2RlZg"
    private val other = "ZmVkY2JhOTg3NjU0MzIxMA"

    private fun track(index: Int, sel: Boolean = false, ok: Boolean = true, lang: String = "en") =
        AudioTrack(index, lang, "", "audio/eac3", 6, ok, sel)

    private fun listing(selected: Int?, vararg unsupported: Int, size: Int = 3) =
        List(size) { track(it, sel = it == selected, ok = it !in unsupported) }

    private fun picker(castId: String = cast) = AudioTrackPicker().apply { onLoad(castId) }

    private fun refusal(request: AudioTrackPicker.Request) = (request as? AudioTrackPicker.Request.Refused)?.reason

    @Test fun nothingIsSentWithoutACast() {
        assertEquals("no_cast", refusal(AudioTrackPicker().request(1)))
    }

    @Test fun nothingIsSentWithoutAListing() {
        // This is the un-updated TV: it plays the film and never lists its tracks.
        assertEquals("no_listing", refusal(picker().request(1)))
        assertNull(picker().ui)
    }

    @Test fun aListingForAnotherCastIsIgnoredAndUnlocksNothing() {
        val picker = picker()
        assertNull(picker.onListing(other, listing(0)))
        assertEquals("no_listing", refusal(picker.request(1)))
    }

    @Test fun anEmptyListingUnlocksNothing() {
        val picker = picker()
        assertNull(picker.onListing(cast, emptyList()))
        assertEquals("no_listing", refusal(picker.request(0)))
    }

    @Test fun onlyAPlayableListedTrackThatIsNotAlreadyPlayingIsSent() {
        val picker = picker()
        picker.onListing(cast, listing(0, 2))
        assertEquals("unknown_index", refusal(picker.request(3)))
        assertEquals("unknown_index", refusal(picker.request(-1)))
        assertEquals("not_ok", refusal(picker.request(2)))
        assertEquals("already_selected", refusal(picker.request(0)))
        val send = picker.request(1) as AudioTrackPicker.Request.Send
        assertEquals(cast, send.castId)
        assertEquals(1, send.track.index)
    }

    @Test fun aPickIsPendingUntilTheTvShowsIt() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        picker.markPending(1)
        assertEquals(1, picker.ui?.pendingIndex)
        assertEquals("already_pending", refusal(picker.request(1)))
        // A listing that has not caught up yet leaves it pending.
        val unchanged = picker.onListing(cast, listing(0))!!
        assertFalse(unchanged.pendingResolved)
        assertNull(unchanged.confirmed)
        assertEquals(1, picker.ui?.pendingIndex)
        val confirmed = picker.onListing(cast, listing(1))!!
        assertTrue(confirmed.pendingResolved)
        assertEquals(1, confirmed.confirmed?.index)
        assertEquals("phone", confirmed.confirmedVia)
        assertNull(picker.ui?.pendingIndex)
        assertEquals(1, picker.chosen)
    }

    @Test fun aPickTheTvNeverConfirmsTimesOutHonestly() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        val token = picker.markPending(1)
        assertTrue(picker.expire(token))
        assertNull(picker.ui?.pendingIndex)
        assertTrue(picker.ui!!.notSwitched)
        // A second expiry of the same pick, or of a superseded one, says nothing more.
        assertFalse(picker.expire(token))
        picker.dismissNotice()
        assertFalse(picker.ui!!.notSwitched)
    }

    @Test fun aNewerPickRetiresTheOlderTimeout() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        val first = picker.markPending(1)
        val second = picker.markPending(2)
        assertFalse(picker.expire(first))
        assertEquals(2, picker.ui?.pendingIndex)
        assertTrue(picker.expire(second))
    }

    @Test fun aConfirmedPickCannotBeExpiredAfterwards() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        val token = picker.markPending(1)
        picker.onListing(cast, listing(1))
        assertFalse(picker.expire(token))
        assertFalse(picker.ui!!.notSwitched)
    }

    @Test fun aPendingTrackThatBecomesUnplayableFailsAtOnce() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        picker.markPending(1)
        picker.onListing(cast, listing(0, 1))
        assertNull(picker.ui?.pendingIndex)
        assertTrue(picker.ui!!.notSwitched)
    }

    @Test fun aChangeMadeOnTheTvRemoteIsConfirmed() {
        val picker = picker()
        val first = picker.onListing(cast, listing(0))!!
        assertTrue(first.first)
        assertNull(first.confirmed)
        val changed = picker.onListing(cast, listing(2))!!
        assertFalse(changed.first)
        assertEquals(2, changed.confirmed?.index)
        assertEquals("remote", changed.confirmedVia)
    }

    @Test fun theTvsInitialDefaultIsNotAChoice() {
        val picker = picker()
        assertNull(picker.onListing(cast, listing(1))!!.confirmed)
        assertNull(picker.chosen)
    }

    @Test fun aSwitchForcedByTheOldTrackBecomingUnplayableIsNotAChoice() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        assertNull(picker.onListing(cast, listing(1, 0))!!.confirmed)
    }

    @Test fun theListingAfterAReattachIsABaselineNotAChoice() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        picker.markPending(2)
        picker.onListing(cast, listing(2))
        assertEquals(2, picker.chosen)
        // The TV restarted the film and came back on its default track.
        picker.onReattach()
        assertNull(picker.onListing(cast, listing(0))!!.confirmed)
        assertEquals(2, picker.chosen)
        // ...and is asked for the chosen one again, even though a stale listing could
        // still have shown it selected.
        assertTrue(picker.request(2, force = true) is AudioTrackPicker.Request.Send)
        // Only the one listing is a baseline.
        assertEquals(1, picker.onListing(cast, listing(1))!!.confirmed?.index)
    }

    @Test fun aChoiceTheTvCanNoLongerPlayIsForgotten() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        picker.onListing(cast, listing(1))
        assertEquals(1, picker.chosen)
        picker.onListing(cast, listing(0, 1))
        assertNull(picker.chosen)
    }

    @Test fun theListingSurvivesAReloadOfTheSameCastAndNoOther() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        picker.onLoad(cast)
        assertNotNull(picker.ui)
        assertFalse(picker.onListing(cast, listing(0))!!.first)
        picker.onLoad(other)
        assertNull(picker.ui)
        assertEquals("no_listing", refusal(picker.request(1)))
        assertTrue(picker.onListing(other, listing(0))!!.first)
    }

    @Test fun clearForgetsEverything() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        val token = picker.markPending(1)
        picker.clear()
        assertNull(picker.ui)
        assertFalse(picker.expire(token))
        assertEquals("no_cast", refusal(picker.request(1)))
        // A listing arriving after the cast was torn down belongs to nothing.
        assertNull(picker.onListing(cast, listing(0)))
    }

    @Test fun aPickBackToThePlayingTrackIsAllowedWhileAnotherIsPending() {
        val picker = picker()
        picker.onListing(cast, listing(0))
        picker.markPending(1)
        assertTrue(picker.request(0) is AudioTrackPicker.Request.Send)
    }
}

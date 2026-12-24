package com.flick.receiver.session

import com.flick.receiver.net.ProbeResult
import com.flick.receiver.player.AudioTrackInfo
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The audio-track choice as the cast transaction owns it: when a listing may reach the
 * phone, how every pick is answered, and what the choice survives.
 */
class SessionAudioTrackTest {

    private data class Sent(val castId: String, val sel: Int?, val forced: Boolean)

    @Test fun noListingLeavesBeforeLoadReadyAndTheHeldOneLeavesWithIt() = runTest {
        val player = RecordingPlayer()
        val session = SessionController(player, backgroundScope, { true }, { ProbeResult.Ok(7L) })
        val sent = session.recordAudioTracks()
        session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()

        player.publishAudioTracks(player.lastStartupMediaId!!, twoTracks(sel = 0))
        assertEquals(emptyList<Sent>(), sent)

        player.renderFirstFrame()
        assertEquals(listOf(Sent(CAST, 0, forced = false)), sent)
    }

    @Test fun aFilmWithNoAudioPublishesNothing() = runTest {
        val player = RecordingPlayer()
        val session = SessionController(player, backgroundScope, { true }, { ProbeResult.Ok(7L) })
        val sent = session.recordAudioTracks()
        session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()
        player.renderFirstFrame()
        assertEquals(emptyList<Sent>(), sent)
    }

    @Test fun aListingForAnotherMediaIsIgnored() = runTest {
        val player = RecordingPlayer()
        val session = activeSession(player)
        val sent = session.recordAudioTracks()
        player.publishAudioTracks("flick:someone-else:1", twoTracks(sel = 1))
        assertEquals(emptyList<Sent>(), sent)
    }

    @Test fun everyChangeWhileActiveIsOffered() = runTest {
        val player = RecordingPlayer()
        val session = activeSession(player)
        val sent = session.recordAudioTracks()
        player.publishAudioTracks(player.lastStartupMediaId!!, twoTracks(sel = 1))
        assertEquals(listOf(Sent(CAST, 1, forced = false)), sent)
    }

    @Test fun aPickThatChangesNothingIsAnsweredAtOnceWithAForcedListing() = runTest {
        val player = RecordingPlayer()
        val session = activeSession(player)
        player.publishAudioTracks(player.lastStartupMediaId!!, threeTracksThirdUnsupported(sel = 0))
        val sent = session.recordAudioTracks()

        session.onSetAudioTrack(CAST, 0) // already playing
        session.onSetAudioTrack(CAST, 2) // cannot play here
        session.onSetAudioTrack(CAST, 9) // not listed

        assertEquals(listOf("0:phone", "2:phone", "9:phone"), player.audioPicks)
        assertEquals(List(3) { Sent(CAST, 0, forced = true) }, sent)
    }

    @Test fun anAppliedPickIsAnsweredByTheListingThatConfirmsIt() = runTest {
        val player = RecordingPlayer()
        val session = activeSession(player)
        player.publishAudioTracks(player.lastStartupMediaId!!, twoTracks(sel = 0))
        val sent = session.recordAudioTracks()

        session.onSetAudioTrack(CAST, 1)
        assertEquals(emptyList<Sent>(), sent)
        player.publishAudioTracks(player.lastStartupMediaId!!, twoTracks(sel = 1))
        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals(listOf(Sent(CAST, 1, forced = false)), sent)
    }

    @Test fun anAppliedPickMediaNeverConfirmedIsStillAnswered() = runTest {
        val player = RecordingPlayer()
        val session = activeSession(player)
        player.publishAudioTracks(player.lastStartupMediaId!!, twoTracks(sel = 0))
        val sent = session.recordAudioTracks()

        session.onSetAudioTrack(CAST, 1)
        advanceTimeBy(1_400L)
        runCurrent()
        assertEquals(emptyList<Sent>(), sent)
        advanceTimeBy(200L)
        runCurrent()

        assertEquals(listOf(Sent(CAST, 0, forced = true)), sent)
    }

    @Test fun aPickForAStaleCastTouchesNothing() = runTest {
        val player = RecordingPlayer()
        val session = activeSession(player)
        val sent = session.recordAudioTracks()
        session.onSetAudioTrack("another-cast", 1)
        assertEquals(emptyList<String>(), player.audioPicks)
        assertEquals(emptyList<Sent>(), sent)
    }

    @Test fun theRemotesPickGoesThroughTheSameChoiceAndIsNotForced() = runTest {
        val player = RecordingPlayer()
        val session = activeSession(player)
        player.publishAudioTracks(player.lastStartupMediaId!!, twoTracks(sel = 0))
        val sent = session.recordAudioTracks()

        session.onSelectAudioTrack(1)
        assertEquals(listOf("1:remote"), player.audioPicks)
        assertEquals(1, player.audioChoice)
        assertEquals(emptyList<Sent>(), sent)
    }

    /** The choice is the cast's: a subtitle reload in place leaves it standing. */
    @Test fun aReloadKeepsTheChoiceAndANewCastClearsIt() = runTest {
        val player = RecordingPlayer()
        val session = activeSession(player)
        player.publishAudioTracks(player.lastStartupMediaId!!, twoTracks(sel = 0))
        session.onSetAudioTrack(CAST, 1)
        val clearsBefore = player.audioChoiceClears

        session.onReloadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 1_000L, SessionReloadSubtitle)
        assertEquals(clearsBefore, player.audioChoiceClears)
        assertEquals(1, player.audioChoice)

        session.onLoadMedia(LEASE, CAST_B, URL, TITLE, DURATION_MS, 0L, null)
        assertNull(player.audioChoice)
        assertTrue(player.audioChoiceClears > clearsBefore)
    }

    @Test fun aNewCastNeverInheritsTheLastFilmsListing() = runTest {
        val player = RecordingPlayer()
        val session = activeSession(player)
        player.publishAudioTracks(player.lastStartupMediaId!!, twoTracks(sel = 1))
        val sent = session.recordAudioTracks()

        session.onLoadMedia(LEASE, CAST_B, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()
        player.renderFirstFrame()

        assertEquals(emptyList<Sent>(), sent)
    }

    // --- fixtures ---------------------------------------------------------------------

    private fun TestScope.activeSession(player: RecordingPlayer): SessionController {
        val session = SessionController(player, backgroundScope, { true }, { ProbeResult.Ok(7L) })
        session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()
        player.renderFirstFrame()
        check(session.stage is MediaStage.Active)
        return session
    }

    private fun SessionController.recordAudioTracks(): MutableList<Sent> {
        val sent = mutableListOf<Sent>()
        attachAudioTracks { id, tracks, forced -> sent += Sent(id, tracks.firstOrNull { it.selected }?.index, forced) }
        return sent
    }

    private fun twoTracks(sel: Int) = listOf(track(0, "hi", sel == 0), track(1, "en", sel == 1))

    private fun threeTracksThirdUnsupported(sel: Int) =
        listOf(track(0, "hi", sel == 0), track(1, "en", sel == 1), track(2, "en", false, supported = false))

    private fun track(index: Int, lang: String, selected: Boolean, supported: Boolean = true) = AudioTrackInfo(
        index = index, groupIndex = index, trackIndex = 0, language = lang, label = null,
        mimeType = "audio/mp4a-latm", channelCount = 2, supported = supported, selected = selected,
    )

    private companion object {
        const val CAST = "cast-a"
        const val CAST_B = "cast-b"
        const val LEASE = 1L
        const val URL = "http://192.168.42.10:8080/v/token"
        const val TITLE = "Film"
        const val DURATION_MS = 7_200_000L
        val SessionReloadSubtitle = com.flick.receiver.net.ExternalSubtitle("http://192.168.42.10:8080/s/subtoken", "film.srt", "en")
    }
}

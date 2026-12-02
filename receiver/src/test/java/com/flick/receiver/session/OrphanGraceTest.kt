package com.flick.receiver.session

import androidx.media3.common.PlaybackException
import com.flick.receiver.net.CastFailureCode
import com.flick.receiver.net.ControlCastResult
import com.flick.receiver.net.ControlLossReason
import com.flick.receiver.net.ProbeResult
import com.flick.receiver.player.PlaybackFrame
import com.flick.receiver.player.PlaybackPhase
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A playing film outlives its control socket for long enough for its phone to come back.
 *
 * The receipts are the player's own counters: a re-adopted film must cost no startup and
 * no stop, because the whole point of the hold is that the viewer never sees a re-buffer.
 */
class OrphanGraceTest {

    @Test fun aDroppedSocketLeavesTheFilmPlaying() = runTest {
        val h = held()

        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        assertEquals(0, h.player.stops)
        assertTrue(h.session.reconnecting)
        assertEquals(KEY, h.session.reconnectingKeyId)
    }

    @Test fun theSamePhoneReadoptsWithoutTouchingThePlayer() = runTest {
        val h = held()
        advanceTimeBy(10_000L)

        val answer = h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL)

        assertEquals(ControlCastResult.Ready(CAST, 0L, 0L), answer)
        assertEquals(MediaStage.Active(CAST, LEASE + 1L), h.session.stage)
        assertEquals(1, h.player.startups)
        assertEquals(0, h.player.stops)
        assertFalse(h.session.reconnecting)
        assertNull(h.session.reconnectingKeyId)
    }

    /** Re-adopted means owned again: the old expiry must never end it. */
    @Test fun aReadoptedFilmOutlivesTheOldHold() = runTest {
        val h = held()
        h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL)

        settle(HOLD_MS + ANNOUNCE_DELAY_MS)

        assertEquals(MediaStage.Active(CAST, LEASE + 1L), h.session.stage)
        assertEquals(0, h.player.stops)
    }

    /** The lease it now runs under is the new one, and a loss of the old one is a stranger's. */
    @Test fun aReadoptedFilmAnswersToItsNewLeaseOnly() = runTest {
        val h = held()
        h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL)

        h.session.onControlLost(LEASE, ControlLossReason.CLOSED, KEY)
        assertEquals(MediaStage.Active(CAST, LEASE + 1L), h.session.stage)

        h.session.onControlLost(LEASE + 1L, ControlLossReason.DROPPED, KEY)
        assertTrue(h.session.reconnecting)
    }

    @Test fun anotherPhoneCannotReadopt() = runTest {
        val h = held()

        assertNull(h.session.onReadoptMedia(LEASE + 1L, "other-key", CAST, URL))
        assertTrue(h.session.reconnecting)
    }

    /** Refused, then handled as a load: someone else's frame supersedes the held film. */
    @Test fun anotherPhonesLoadSupersedesTheHeldFilm() = runTest {
        val h = held()

        assertNull(h.session.onReadoptMedia(LEASE + 1L, "other-key", CAST, URL))
        val answer = h.session.onLoadMedia(LEASE + 1L, CAST, URL, TITLE, DURATION_MS, 0L, null)

        // A fresh transaction, never the held film's retained `loadReady`.
        assertEquals(ControlCastResult.Accepted(CAST), answer)
        assertTrue(h.session.stage is MediaStage.Checking)
        assertFalse(h.session.reconnecting)
        runCurrent()
        assertEquals(2, h.player.startups)
    }

    @Test fun aDifferentUrlIsANewCast() = runTest {
        val h = held()

        assertNull(h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, OTHER_URL))
        h.session.onLoadMedia(LEASE + 1L, CAST, OTHER_URL, TITLE, DURATION_MS, 60_000L, null)
        runCurrent()

        assertEquals(2, h.player.startups)
        assertEquals(60_000L, h.player.lastStartupPositionMs)
    }

    @Test fun aDifferentCastSupersedesTheHeldFilm() = runTest {
        val h = held()

        assertNull(h.session.onReadoptMedia(LEASE + 1L, KEY, CAST_B, URL))
        h.session.onLoadMedia(LEASE + 1L, CAST_B, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()
        h.player.renderFirstFrame()
        settle(HOLD_MS + ANNOUNCE_DELAY_MS)

        assertEquals(MediaStage.Active(CAST_B, LEASE + 1L), h.session.stage)
    }

    /** A hold that runs out ends exactly where a dropped socket always ended. */
    @Test fun anExpiredHoldEndsInTodaysFace() = runTest {
        val h = held()

        settle(HOLD_MS)
        assertEquals(MediaStage.None, h.session.stage)
        assertEquals(1, h.player.stops)
        assertFalse(h.session.reconnecting)
        assertNull(h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL))

        settle(ANNOUNCE_DELAY_MS)
        val stage = h.session.stage as MediaStage.Error
        assertEquals(CastFailureCode.CONTROL_DISCONNECTED, stage.code)
        assertFalse(stage.beforeReady)
    }

    @Test fun aLateReturnCannotReadopt() = runTest {
        val h = held()
        settle(HOLD_MS)

        assertNull(h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL))
    }

    /** Home or Back end the held film on the spot, as they end any film. */
    @Test fun leavingTheTvEndsTheHold() = runTest {
        val h = held()

        val teardown = h.session.forceLocalTeardown()

        assertEquals(CAST, teardown.castId)
        assertEquals(MediaStage.None, h.session.stage)
        assertFalse(h.session.reconnecting)
        assertNull(h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL))
        settle(HOLD_MS + ANNOUNCE_DELAY_MS)
        assertEquals(MediaStage.None, h.session.stage)
    }

    @Test fun backOnTheRemoteStopsTheHeldFilm() = runTest {
        val h = held()

        assertEquals(ControlCastResult.Stopped(CAST), h.session.backToStandby())
        assertFalse(h.session.reconnecting)
        assertEquals(MediaStage.None, h.session.stage)
    }

    @Test fun aPlaybackFailureEndsTheHold() = runTest {
        val h = held()

        h.player.failPlayback(PlaybackException("io", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))

        assertTrue(h.session.stage is MediaStage.Error)
        assertFalse(h.session.reconnecting)
        assertNull(h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL))
    }

    @Test fun forgettingTheHeldPhoneEndsTheHold() = runTest {
        val h = held()

        h.session.onPhoneForgotten("other-key")
        assertTrue(h.session.reconnecting)

        h.session.onPhoneForgotten(KEY)
        assertFalse(h.session.reconnecting)
        assertEquals(MediaStage.None, h.session.stage)
    }

    /** Before the first frame there is nothing playing to keep: today's teardown. */
    @Test fun aLossWhileStartingIsNotHeld() = runTest {
        val player = RecordingPlayer()
        val session = session(player)
        session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()

        session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)

        assertFalse(session.reconnecting)
        assertEquals(MediaStage.None, session.stage)
    }

    @Test fun aLossWhileBackgroundedIsNotHeld() = runTest {
        var started = true
        val player = RecordingPlayer()
        val session = SessionController(player, backgroundScope, { started }, { ProbeResult.Ok(PROBE_MS) }, clock = { testScheduler.currentTime })
        session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()
        player.renderFirstFrame()

        started = false
        session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)

        assertFalse(session.reconnecting)
        assertEquals(MediaStage.None, session.stage)
    }

    // --- A hold that lasts minutes -----------------------------------------------

    /** Media still arriving with the control link down: nobody is driving it, but it plays. */
    @Test fun aFilmStillShowingPictureOutlivesItsHold() = runTest {
        val h = held()
        h.player.frame = frame(PlaybackPhase.Playing)

        settle(HOLD_MS + 3L * CastReattachPolicy.PLAYING_RECHECK_MS)

        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        assertEquals(0, h.player.stops)
        assertTrue(h.session.reconnecting)
        // Still its phone's to take back, however late.
        assertEquals(ControlCastResult.Ready(CAST, 0L, 0L), h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL))
    }

    /** Frozen at one look may be a stutter; frozen at two is a film that stopped. */
    @Test fun aFilmThatStopsShowingPictureEndsAtTheSecondLookThatFindsItSo() = runTest {
        val h = held()
        h.player.frame = frame(PlaybackPhase.Playing)
        settle(HOLD_MS)
        assertTrue(h.session.reconnecting)

        h.player.frame = frame(PlaybackPhase.Buffering)
        settle(CastReattachPolicy.PLAYING_RECHECK_MS)
        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        settle(CastReattachPolicy.PLAYING_RECHECK_MS)

        assertEquals(MediaStage.None, h.session.stage)
        assertEquals(1, h.player.stops)
        settle(ANNOUNCE_DELAY_MS)
        assertEquals(CastFailureCode.CONTROL_DISCONNECTED, (h.session.stage as MediaStage.Error).code)
    }

    /** A re-buffer that happens to straddle the deadline does not end a film that is playing. */
    @Test fun aStutterAtTheDeadlineDoesNotEndAPlayingFilm() = runTest {
        val h = held()
        h.player.frame = frame(PlaybackPhase.Playing)
        settle(HOLD_MS - 1_000L)

        h.player.frame = frame(PlaybackPhase.Buffering)
        settle(1_000L)
        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        h.player.frame = frame(PlaybackPhase.Playing)
        settle(3L * CastReattachPolicy.PLAYING_RECHECK_MS)

        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        assertEquals(0, h.player.stops)
    }

    /** A film frozen, paused or finished through the last stretch of its hold ends on time. */
    @Test fun onlyAPlayingFilmOutlivesItsHold() = runTest {
        for (phase in listOf(PlaybackPhase.Buffering, PlaybackPhase.Paused, PlaybackPhase.Ended, PlaybackPhase.Error)) {
            val h = held()
            h.player.frame = frame(phase)

            settle(HOLD_MS)

            assertEquals(phase.name, MediaStage.None, h.session.stage)
        }
    }

    /**
     * The phone is back on a socket and has not asked for the film: it dropped the cast on
     * its side. The film ends without the sentence, because no link is down.
     */
    @Test fun thePhoneComingBackWithoutTheFilmEndsItQuietly() = runTest {
        val h = held()
        settle(20_000L)

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(CastReattachPolicy.RETURNED_GRACE_MS - 1L)
        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        settle(1L)

        assertEquals(MediaStage.None, h.session.stage)
        assertEquals(1, h.player.stops)
        assertFalse(h.session.reconnecting)
        settle(HOLD_MS + ANNOUNCE_DELAY_MS)
        assertEquals(MediaStage.None, h.session.stage)
    }

    /** It ends even a film that is still showing picture: its phone is here and let it go. */
    @Test fun aReturnedPhoneThatDroppedTheFilmEndsItEvenWhilePlaying() = runTest {
        val h = held()
        h.player.frame = frame(PlaybackPhase.Playing)

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(CastReattachPolicy.RETURNED_GRACE_MS)

        assertEquals(MediaStage.None, h.session.stage)
    }

    /**
     * A recovery that is still shaky: the socket the phone came back on dies before its
     * load is out. That proves nothing about the film, and the hold stands for the next dial.
     */
    @Test fun aReturnedSocketThatDiesLeavesTheHoldStanding() = runTest {
        val h = held()
        settle(20_000L)

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(5_000L)
        h.session.onControlLost(LEASE + 1L, ControlLossReason.DROPPED, KEY)
        settle(60_000L)

        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        assertTrue(h.session.reconnecting)
        assertEquals(0, h.player.stops)
        h.session.onPhoneReturned(KEY, LEASE + 2L)
        assertEquals(ControlCastResult.Ready(CAST, 0L, 0L), h.session.onReadoptMedia(LEASE + 2L, KEY, CAST, URL))
    }

    /** A socket replaced by the phone's next one is never reported lost; the new one's clock is its own. */
    @Test fun eachSocketThePhoneComesBackOnHasItsOwnTime() = runTest {
        val h = held()

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(10_000L)
        h.session.onPhoneReturned(KEY, LEASE + 2L)
        settle(10_000L)
        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        settle(CastReattachPolicy.RETURNED_GRACE_MS - 10_000L)

        assertEquals(MediaStage.None, h.session.stage)
    }

    /** Another phone's socket displaced the one this film's phone came back on. */
    @Test fun anotherPhoneTakingTheSocketStopsTheReturnedPhonesClock() = runTest {
        val h = held()

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(5_000L)
        h.session.onPhoneReturned("other-key", LEASE + 2L)
        settle(60_000L)

        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        assertTrue(h.session.reconnecting)
    }

    /** The loss of some other lease is not the returned phone leaving. */
    @Test fun aStrangersLossDoesNotStopTheReturnedPhonesClock() = runTest {
        val h = held()

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        h.session.onControlLost(LEASE + 7L, ControlLossReason.DROPPED, KEY)
        settle(CastReattachPolicy.RETURNED_GRACE_MS)

        assertEquals(MediaStage.None, h.session.stage)
    }

    /** A film still playing past its hold is ended the same way by a phone that is back and silent. */
    @Test fun aReturnWhileThePlayingFilmOutlivesItsHoldStillEndsADroppedFilm() = runTest {
        val h = held()
        h.player.frame = frame(PlaybackPhase.Playing)
        settle(HOLD_MS + 10_000L)

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(CastReattachPolicy.RETURNED_GRACE_MS)

        assertEquals(MediaStage.None, h.session.stage)
        settle(ANNOUNCE_DELAY_MS)
        assertEquals(MediaStage.None, h.session.stage)
    }

    @Test fun thePhoneComingBackForTheFilmKeepsIt() = runTest {
        val h = held()
        settle(20_000L)

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(1_000L)
        val answer = h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL)
        settle(HOLD_MS + ANNOUNCE_DELAY_MS)

        assertEquals(ControlCastResult.Ready(CAST, 0L, 0L), answer)
        assertEquals(MediaStage.Active(CAST, LEASE + 1L), h.session.stage)
        assertEquals(0, h.player.stops)
    }

    @Test fun anotherPhoneComingBackChangesNothing() = runTest {
        val h = held()

        h.session.onPhoneReturned("other-key", LEASE + 1L)
        settle(CastReattachPolicy.RETURNED_GRACE_MS)

        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        assertTrue(h.session.reconnecting)
    }

    /** A phone that makes it back in the hold's last seconds is not cut off mid-reattach. */
    @Test fun aReturnInTheLastSecondsStillHasItsFullTime() = runTest {
        val h = held()
        settle(HOLD_MS - 5_000L)

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(CastReattachPolicy.RETURNED_GRACE_MS - 1_000L)

        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        assertEquals(ControlCastResult.Ready(CAST, 0L, 0L), h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL))
        settle(HOLD_MS)
        assertEquals(MediaStage.Active(CAST, LEASE + 1L), h.session.stage)
    }

    /** Back in the last seconds and silent: it ends as a film its phone dropped, with no sentence. */
    @Test fun aSilentReturnInTheLastSecondsEndsTheFilmQuietly() = runTest {
        val h = held()
        settle(HOLD_MS - 5_000L)

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(CastReattachPolicy.RETURNED_GRACE_MS)

        assertEquals(MediaStage.None, h.session.stage)
        settle(ANNOUNCE_DELAY_MS)
        assertEquals(MediaStage.None, h.session.stage)
    }

    /** Back in the last seconds and gone again: the hold ends where it always did, sentence and all. */
    @Test fun aReturnThatIsLostBeforeTheDeadlineLeavesTheSentenceOwed() = runTest {
        val h = held()
        settle(HOLD_MS - 5_000L)

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(3_000L)
        h.session.onControlLost(LEASE + 1L, ControlLossReason.DROPPED, KEY)
        settle(2_000L)

        assertEquals(MediaStage.None, h.session.stage)
        settle(ANNOUNCE_DELAY_MS)
        assertEquals(CastFailureCode.CONTROL_DISCONNECTED, (h.session.stage as MediaStage.Error).code)
    }

    @Test fun aPhoneComingBackWithNothingHeldIsIgnored() = runTest {
        val h = active()

        h.session.onPhoneReturned(KEY, LEASE + 1L)
        settle(CastReattachPolicy.RETURNED_GRACE_MS)

        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
        assertEquals(0, h.player.stops)
    }

    // --- Same-phone takeover ---------------------------------------------------

    @Test fun aTakeoverMovesTheCastToTheNewLease() = runTest {
        val h = active()

        h.session.onControlLeaseMoved(LEASE, LEASE + 1L)

        assertEquals(MediaStage.Active(CAST, LEASE + 1L), h.session.stage)
        // The displaced socket's lease is now a stranger's.
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        assertEquals(MediaStage.Active(CAST, LEASE + 1L), h.session.stage)
        assertFalse(h.session.reconnecting)
    }

    @Test fun aMoveFromALeaseThatDoesNotOwnTheCastIsIgnored() = runTest {
        val h = active()

        h.session.onControlLeaseMoved(LEASE + 7L, LEASE + 8L)

        assertEquals(MediaStage.Active(CAST, LEASE), h.session.stage)
    }

    @Test fun theTakenOverSocketsReattachIsAnsweredWithoutAReload() = runTest {
        val h = active()
        h.session.onControlLeaseMoved(LEASE, LEASE + 1L)

        assertEquals(ControlCastResult.Ready(CAST, 0L, 0L), h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL))
        assertEquals(1, h.player.startups)
        assertEquals(0, h.player.reloads)
        assertEquals(0, h.player.stops)
    }

    @Test fun aReattachOnALeaseThatDoesNotOwnTheCastIsRefused() = runTest {
        val h = active()

        assertNull(h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL))
    }

    /** A takeover mid-start keeps the start: its own first frame lands on the new lease. */
    @Test fun aTakeoverWhileStartingFinishesOnTheNewLease() = runTest {
        val player = RecordingPlayer()
        val session = session(player)
        session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()

        session.onControlLeaseMoved(LEASE, LEASE + 1L)
        assertEquals(MediaStage.Preparing(CAST, LEASE + 1L), session.stage)
        assertNull(session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL))

        player.renderFirstFrame()
        assertEquals(MediaStage.Active(CAST, LEASE + 1L), session.stage)
    }

    private class Harness(val session: SessionController, val player: RecordingPlayer)

    private fun TestScope.session(player: RecordingPlayer) =
        SessionController(player, backgroundScope, { true }, { ProbeResult.Ok(PROBE_MS) }, clock = { testScheduler.currentTime })

    private fun TestScope.active(): Harness {
        val player = RecordingPlayer()
        val session = session(player)
        session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()
        player.renderFirstFrame()
        check(session.stage is MediaStage.Active) { "fixture never reached Active" }
        return Harness(session, player)
    }

    private fun TestScope.held(): Harness {
        val h = active()
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        runCurrent()
        return h
    }

    private fun TestScope.settle(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun frame(phase: PlaybackPhase) = PlaybackFrame(
        posMs = 600_000L,
        durationMs = DURATION_MS,
        playing = phase == PlaybackPhase.Playing,
        bufferedMs = 600_000L,
        phase = phase,
        volume = 1f,
    )

    private companion object {
        const val KEY = "key-a"
        const val CAST = "cast-a"
        const val CAST_B = "cast-b"
        const val LEASE = 1L
        const val HOLD_MS = CastReattachPolicy.ORPHAN_GRACE_MS
        /** SessionController.CONTROL_LOSS_ANNOUNCE_DELAY_MS, which is private to it. */
        const val ANNOUNCE_DELAY_MS = 6_000L
        const val URL = "http://192.168.42.17:8080/v/token"
        const val OTHER_URL = "http://192.168.42.18:8080/v/token"
        const val TITLE = "Film"
        const val DURATION_MS = 7_200_000L
        const val PROBE_MS = 7L
    }
}

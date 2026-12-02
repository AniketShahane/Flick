package com.flick.receiver.session

import com.flick.receiver.net.CastFailureCode
import com.flick.receiver.net.ControlCastResult
import com.flick.receiver.net.ControlLossReason
import com.flick.receiver.player.PlaybackPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who may pick a held film back up, and when a film is held at all. */
class CastReattachPolicyTest {

    @Test fun onlyADroppedSocketUnderAPlayingFilmInFrontIsHeld() {
        assertTrue(CastReattachPolicy.entersGrace(ControlLossReason.DROPPED, active = true, foreground = true))
        assertFalse(CastReattachPolicy.entersGrace(ControlLossReason.DROPPED, active = false, foreground = true))
        assertFalse(CastReattachPolicy.entersGrace(ControlLossReason.DROPPED, active = true, foreground = false))
    }

    /** This TV's own doing is never mistaken for a network fault worth waiting out. */
    @Test fun nothingThisTvDidOnPurposeIsHeld() {
        for (reason in ControlLossReason.values().filter { it != ControlLossReason.DROPPED }) {
            assertFalse(reason.wire, CastReattachPolicy.entersGrace(reason, active = true, foreground = true))
        }
    }

    @Test fun theSamePhoneCastAndUrlInsideTheWindowReadopt() {
        assertTrue(CastReattachPolicy.readopts(HELD, KEY, CAST, URL, nowElapsedMs = DEADLINE - 1L))
    }

    @Test fun anotherPhoneNeverReadopts() {
        assertFalse(CastReattachPolicy.readopts(HELD, "other-key", CAST, URL, nowElapsedMs = 0L))
    }

    @Test fun anotherCastNeverReadopts() {
        assertFalse(CastReattachPolicy.readopts(HELD, KEY, "other-cast", URL, nowElapsedMs = 0L))
    }

    /** A phone whose address moved serves from somewhere the running player cannot reach. */
    @Test fun aDifferentUrlNeverReadopts() {
        assertFalse(CastReattachPolicy.readopts(HELD, KEY, CAST, "http://192.168.42.18:8080/v/token", nowElapsedMs = 0L))
    }

    @Test fun theWindowIsExclusiveAtItsEnd() {
        assertFalse(CastReattachPolicy.readopts(HELD, KEY, CAST, URL, nowElapsedMs = DEADLINE))
    }

    @Test fun nothingHeldReadoptsNothing() {
        assertFalse(CastReattachPolicy.readopts(null, KEY, CAST, URL, nowElapsedMs = 0L))
    }

    /** A loss that could not name its phone can only run out. */
    @Test fun aHoldWithNoPhoneCannotBeReadopted() {
        assertFalse(CastReattachPolicy.readopts(HELD.copy(keyId = null), KEY, CAST, URL, nowElapsedMs = 0L))
    }

    @Test fun aTakenOverCastContinuesOnlyWhilePlayingTheSameFilm() {
        assertTrue(CastReattachPolicy.continues(CAST, URL, active = true, castId = CAST, url = URL))
        assertFalse(CastReattachPolicy.continues(CAST, URL, active = false, castId = CAST, url = URL))
        assertFalse(CastReattachPolicy.continues(CAST, URL, active = true, castId = "other-cast", url = URL))
        assertFalse(CastReattachPolicy.continues(CAST, URL, active = true, castId = CAST, url = "http://192.168.42.18:8080/v/token"))
        assertFalse(CastReattachPolicy.continues(null, null, active = true, castId = CAST, url = URL))
    }

    /** The phone's `ControlReattachPolicy.WINDOW_MS`; its last attempt has to land inside this hold. */
    @Test fun theHoldOutlastsThePhonesReattachWindow() {
        assertTrue(CastReattachPolicy.ORPHAN_GRACE_MS > 595_000L)
    }

    /** A phone that has connected sends its reattach load well inside this. */
    @Test fun aReturnedPhoneHasLongerThanAReattachTakes() {
        assertTrue(CastReattachPolicy.RETURNED_GRACE_MS >= 10_000L)
        assertTrue(CastReattachPolicy.RETURNED_GRACE_MS < CastReattachPolicy.ORPHAN_GRACE_MS)
    }

    @Test fun onlyAFilmShowingPictureOutlastsItsHold() {
        for (phase in PlaybackPhase.entries) {
            val extension = CastReattachPolicy.holdExtensionMs(phase, playingAtLastLook = false, phoneConnected = false)
            val expected = if (phase == PlaybackPhase.Playing) CastReattachPolicy.PLAYING_RECHECK_MS else null
            assertEquals(phase.name, expected, extension)
        }
    }

    /** One sample cannot tell a stutter from a film that stopped, so a second is taken. */
    @Test fun aFilmCaughtRebufferingAfterPlayingIsLookedAtOnceMore() {
        assertEquals(
            CastReattachPolicy.PLAYING_RECHECK_MS,
            CastReattachPolicy.holdExtensionMs(PlaybackPhase.Buffering, playingAtLastLook = true, phoneConnected = false),
        )
        for (phase in listOf(PlaybackPhase.Paused, PlaybackPhase.Ended, PlaybackPhase.Error, PlaybackPhase.Idle)) {
            assertNull(phase.name, CastReattachPolicy.holdExtensionMs(phase, playingAtLastLook = true, phoneConnected = false))
        }
    }

    /** Its phone is on a socket: that socket's own clock ends the hold, whatever the film shows. */
    @Test fun aHoldWhosePhoneIsConnectedWaitsOutThatPhonesTime() {
        for (phase in PlaybackPhase.entries) {
            assertEquals(
                phase.name,
                CastReattachPolicy.RETURNED_GRACE_MS,
                CastReattachPolicy.holdExtensionMs(phase, playingAtLastLook = false, phoneConnected = true),
            )
        }
    }

    /** A failure nobody could be told about gives way to the phone that comes back for the film. */
    @Test fun aRetryableFailureRestartsOnlyForALaterLease() {
        val failed = ControlCastResult.Failed(CAST, CastFailureCode.MEDIA_UNREACHABLE, retryable = true, beforeReady = false)

        assertTrue(CastReattachPolicy.restartsAfterFailure(failed, failedLease = 1L, askingLease = 2L))
        assertTrue(CastReattachPolicy.restartsAfterFailure(failed, failedLease = null, askingLease = 2L))
        assertFalse(CastReattachPolicy.restartsAfterFailure(failed, failedLease = 2L, askingLease = 2L))
    }

    @Test fun aFailureTheFilmEarnedIsStillTheAnswer() {
        val earned = ControlCastResult.Failed(CAST, CastFailureCode.DECODER_INIT, retryable = false, beforeReady = false)

        assertFalse(CastReattachPolicy.restartsAfterFailure(earned, failedLease = 1L, askingLease = 2L))
    }

    /** Every mid-film failure is marked retryable, so the code has to say which the link could cure. */
    @Test fun aFilmThisTvCannotPlayIsNotRestartedHoweverItIsMarked() {
        val unplayable = listOf(
            CastFailureCode.MALFORMED_MEDIA,
            CastFailureCode.UNSUPPORTED_CONTAINER,
            CastFailureCode.UNSUPPORTED_VIDEO_FORMAT,
            CastFailureCode.UNSUPPORTED_VIDEO_CODEC,
            CastFailureCode.UNSUPPORTED_HDR_PROFILE,
            CastFailureCode.DECODER_INIT,
        )
        for (code in unplayable) {
            val failed = ControlCastResult.Failed(CAST, code, retryable = true, beforeReady = false)
            assertFalse(code.name, CastReattachPolicy.restartsAfterFailure(failed, failedLease = 1L, askingLease = 2L))
        }
        for (code in listOf(CastFailureCode.MEDIA_UNREACHABLE, CastFailureCode.SENDER_NOT_SERVING, CastFailureCode.UNKNOWN)) {
            val failed = ControlCastResult.Failed(CAST, code, retryable = true, beforeReady = false)
            assertTrue(code.name, CastReattachPolicy.restartsAfterFailure(failed, failedLease = 1L, askingLease = 2L))
        }
    }

    @Test fun onlyAFailureIsEverRestarted() {
        assertFalse(CastReattachPolicy.restartsAfterFailure(ControlCastResult.Accepted(CAST), 1L, 2L))
        assertFalse(CastReattachPolicy.restartsAfterFailure(ControlCastResult.Ready(CAST, 0L, 0L), 1L, 2L))
        assertFalse(CastReattachPolicy.restartsAfterFailure(ControlCastResult.Stopped(CAST), 1L, 2L))
    }

    private companion object {
        const val KEY = "key-a"
        const val CAST = "cast-a"
        const val URL = "http://192.168.42.17:8080/v/token"
        const val DEADLINE = 45_000L
        val HELD = OrphanedCast(KEY, CAST, URL, DEADLINE)
    }
}

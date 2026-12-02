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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A film that is picked back up starts on the frame this TV stopped on.
 *
 * The phone's `startMs` is the last position it heard, which trails the picture by
 * whatever this TV went on to play alone. The receipt is the position the player was
 * started at.
 */
class ResumePointSessionTest {

    @Test fun aStoppedFilmComesBackOnTheFrameItStoppedOn() = runTest {
        val h = playingAt(600_000L)
        h.session.onStop(CAST)

        h.load(CAST_B, startMs = 598_600L)

        assertEquals(600_000L, h.player.lastStartupPositionMs)
        assertEquals(600_000L, h.session.seekTargetMs)
    }

    @Test fun startingOverIsNeverMoved() = runTest {
        val h = playingAt(600_000L)
        h.session.onStop(CAST)

        h.load(CAST_B, startMs = 0L)

        assertEquals(0L, h.player.lastStartupPositionMs)
    }

    /** The buffer plays on after the phone stops hearing: that is the gap this closes. */
    @Test fun aFilmThatPlayedOnPastTheLossComesBackWhereThePictureStopped() = runTest {
        val h = playingAt(600_000L)
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        h.player.frame = frame(640_000L, PlaybackPhase.Buffering)

        settle(CastReattachPolicy.ORPHAN_GRACE_MS)
        assertEquals(MediaStage.None, h.session.stage)
        h.load(CAST_B, startMs = 599_100L, lease = LEASE + 1L)

        assertEquals(640_000L, h.player.lastStartupPositionMs)
    }

    /** The viewer's own remote moved the film while its phone was away. */
    @Test fun aSeekFromTheRemoteDuringTheHoldIsWhereItComesBack() = runTest {
        val h = playingAt(600_000L)
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        h.player.frame = frame(240_000L, PlaybackPhase.Buffering)

        settle(CastReattachPolicy.ORPHAN_GRACE_MS)
        h.load(CAST_B, startMs = 599_100L, lease = LEASE + 1L)

        assertEquals(240_000L, h.player.lastStartupPositionMs)
    }

    /**
     * The phone's reattach finds the film already failed for want of the link. Its load
     * names the same cast, and it restarts the film rather than hearing the failure.
     */
    @Test fun aFilmThatFailedWhileItsPhoneWasAwayRestartsForItAtThatFrame() = runTest {
        val h = playingAt(600_000L)
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        h.player.frame = frame(640_000L, PlaybackPhase.Buffering)
        h.player.failPlayback(PlaybackException("io", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertTrue(h.session.stage is MediaStage.Error)

        val answer = h.load(CAST, startMs = 599_100L, lease = LEASE + 1L)

        assertEquals(ControlCastResult.Accepted(CAST), answer)
        assertEquals(2, h.player.startups)
        assertEquals(640_000L, h.player.lastStartupPositionMs)
    }

    /** The socket that was told about a failure still hears it again on a retransmit. */
    @Test fun aFailureIsReplayedOnTheSocketThatHeardIt() = runTest {
        val h = playingAt(600_000L)
        h.player.failPlayback(PlaybackException("io", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))

        val answer = h.load(CAST, startMs = 599_100L, lease = LEASE)

        assertTrue(answer is ControlCastResult.Failed)
        assertEquals(1, h.player.startups)
    }

    /**
     * Leaving Flick on the TV is kept as the cast's answer, so a reattach that lands
     * minutes later cannot bring Flick back over whatever the viewer left it for.
     */
    @Test fun aFilmThisTvLeftOnPurposeIsNotRestartedByALateReattach() = runTest {
        val h = playingAt(600_000L)

        h.session.forceLocalTeardown(leftAs = CastFailureCode.TV_BACKGROUNDED)
        val answer = h.load(CAST, startMs = 599_100L, lease = LEASE + 1L)

        assertEquals(
            ControlCastResult.Failed(CAST, CastFailureCode.TV_BACKGROUNDED, retryable = false, beforeReady = false),
            answer,
        )
        assertEquals(1, h.player.startups)
    }

    /**
     * The film had already failed for want of the link when the viewer left Flick. It has
     * no live id by then, and leaving is kept as its answer all the same.
     */
    @Test fun aFailedFilmThisTvThenLeftIsNotRestartedByALateReattach() = runTest {
        val h = playingAt(600_000L)
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        h.player.failPlayback(PlaybackException("io", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertTrue(h.session.stage is MediaStage.Error)

        h.session.forceLocalTeardown(leftAs = CastFailureCode.TV_BACKGROUNDED)
        val answer = h.load(CAST, startMs = 599_100L, lease = LEASE + 1L)

        assertEquals(
            ControlCastResult.Failed(CAST, CastFailureCode.TV_BACKGROUNDED, retryable = false, beforeReady = false),
            answer,
        )
        assertEquals(1, h.player.startups)
    }

    /** A film this TV could not play is answered with that, not with the leaving that came after. */
    @Test fun aFilmThatCouldNotBePlayedKeepsThatAnswerWhenThisTvLeaves() = runTest {
        val h = playingAt(600_000L)
        h.player.failPlayback(PlaybackException("decoder", null, PlaybackException.ERROR_CODE_DECODING_FAILED))

        h.session.forceLocalTeardown(leftAs = CastFailureCode.TV_BACKGROUNDED)
        val answer = h.load(CAST, startMs = 599_100L, lease = LEASE + 1L)

        assertEquals(CastFailureCode.MALFORMED_MEDIA, (answer as ControlCastResult.Failed).code)
        assertEquals(1, h.player.startups)
    }

    /** The link coming back cures nothing about a file this TV cannot decode. */
    @Test fun aFilmThatCouldNotBePlayedIsNotRestartedForItsPhone() = runTest {
        val h = playingAt(600_000L)
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        h.player.failPlayback(PlaybackException("decoder", null, PlaybackException.ERROR_CODE_DECODING_FAILED))

        val answer = h.load(CAST, startMs = 599_100L, lease = LEASE + 1L)

        assertEquals(CastFailureCode.MALFORMED_MEDIA, (answer as ControlCastResult.Failed).code)
        assertEquals(1, h.player.startups)
    }

    /** A forgotten phone is owed no memory of what it was watching. */
    @Test fun aFilmEndedByForgettingItsPhoneLeavesNoPoint() = runTest {
        val held = playingAt(600_000L)
        held.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        held.session.onPhoneForgotten(KEY)
        held.load(CAST_B, startMs = 598_600L, lease = LEASE + 1L)
        assertEquals(598_600L, held.player.lastStartupPositionMs)

        val driven = playingAt(600_000L)
        driven.session.onControlLost(LEASE, ControlLossReason.FORGOTTEN, KEY)
        driven.load(CAST_B, startMs = 598_600L, lease = LEASE + 1L)
        assertEquals(598_600L, driven.player.lastStartupPositionMs)
    }

    /** The network took the cast down, so the same cast may start again, where it stopped. */
    @Test fun aFilmTheNetworkTookDownStartsAgainForTheSameCast() = runTest {
        val h = playingAt(600_000L)

        h.session.forceLocalTeardown()
        val answer = h.load(CAST, startMs = 599_100L, lease = LEASE + 1L)

        assertEquals(ControlCastResult.Accepted(CAST), answer)
        assertEquals(600_000L, h.player.lastStartupPositionMs)
    }

    /** A new cast over the held film: the picture's position is read before it is replaced. */
    @Test fun aRecastOverAHeldFilmStartsWhereThePictureIs() = runTest {
        val h = playingAt(600_000L)
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        h.player.frame = frame(631_000L)

        h.load(CAST_B, startMs = 599_100L, lease = LEASE + 1L)

        assertEquals(631_000L, h.player.lastStartupPositionMs)
    }

    /** Once the film is on screen again the phone hears its position, and the point is spent. */
    @Test fun theFirstFrameSpendsThePoint() = runTest {
        val h = playingAt(600_000L)
        h.session.onStop(CAST)
        h.load(CAST_B, startMs = 598_600L)
        h.player.renderFirstFrame()

        // A teardown with a player that reports nothing leaves no new point behind.
        h.session.forceLocalTeardown()
        h.load(CAST_C, startMs = 598_600L)

        assertEquals(598_600L, h.player.lastStartupPositionMs)
    }

    /** A start that never reached its first frame has not used the point up. */
    @Test fun aStartThatFailsKeepsThePoint() = runTest {
        val h = playingAt(600_000L)
        h.session.onStop(CAST)
        h.load(CAST_B, startMs = 598_600L)
        h.player.failStartup(PlaybackException("decoder", null, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        assertTrue(h.session.stage is MediaStage.Error)

        h.load(CAST_C, startMs = 598_600L)

        assertEquals(600_000L, h.player.lastStartupPositionMs)
    }

    @Test fun anotherPhonesCastOfTheSameFilmIsNotMoved() = runTest {
        val h = playingAt(600_000L)
        h.session.onStop(CAST)

        h.load(CAST_B, startMs = 598_600L, keyId = "key-b")

        assertEquals(598_600L, h.player.lastStartupPositionMs)
    }

    @Test fun anotherFilmIsNotMoved() = runTest {
        val h = playingAt(600_000L)
        h.session.onStop(CAST)

        h.load(CAST_B, startMs = 598_600L, title = "Another film")

        assertEquals(598_600L, h.player.lastStartupPositionMs)
    }

    /** Watched on from somewhere else: the phone's position is the newer one. */
    @Test fun aStartFromFurtherOnIsNotMoved() = runTest {
        val h = playingAt(600_000L)
        h.session.onStop(CAST)

        h.load(CAST_B, startMs = 1_500_000L)

        assertEquals(1_500_000L, h.player.lastStartupPositionMs)
    }

    /**
     * A phone that came back owns the film again, so the position it lost the link at
     * stops anchoring anything: a later stop is measured from where that stop was.
     */
    @Test fun aReadoptedFilmForgetsWhereItLostItsPhone() = runTest {
        val h = playingAt(600_000L)
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL)
        h.player.frame = frame(1_200_000L)
        h.session.onStop(CAST)

        h.load(CAST_B, startMs = 1_199_000L, lease = LEASE + 1L)

        assertEquals(1_200_000L, h.player.lastStartupPositionMs)
    }

    @Test fun aFilmThatRanToItsEndLeavesNothingToPickUp() = runTest {
        val h = playingAt(DURATION_MS - 1_000L)
        h.session.onStop(CAST)

        h.load(CAST_B, startMs = DURATION_MS - 2_000L)

        assertEquals(DURATION_MS - 2_000L, h.player.lastStartupPositionMs)
    }

    /** A cast that never showed a frame has no picture to remember. */
    @Test fun aCastThatNeverStartedLeavesNoPoint() = runTest {
        val player = RecordingPlayer()
        val session = session(player, ResumePoints())
        val h = Harness(session, player)
        h.load(CAST, startMs = 600_000L)
        player.frame = frame(600_000L, PlaybackPhase.Buffering)

        session.onCancelLoad(CAST)
        h.load(CAST_B, startMs = 598_600L)

        assertEquals(598_600L, player.lastStartupPositionMs)
    }

    @Test fun thePointOutlivesTheProcess() = runTest {
        val storage = object : ResumePointStorage {
            var encoded: String? = null
            override fun load(): String? = encoded
            override fun save(encoded: String) { this.encoded = encoded }
        }
        val first = playingAt(600_000L, ResumePoints(storage))
        first.session.onStop(CAST)

        val player = RecordingPlayer()
        val reopened = Harness(session(player, ResumePoints(storage)), player)
        reopened.load(CAST_B, startMs = 598_600L)

        assertEquals(600_000L, player.lastStartupPositionMs)
    }

    private class Harness(val session: SessionController, val player: RecordingPlayer)

    /** Sends a load and lets its pre-flight run, so the player has been started. */
    private fun Harness.load(
        castId: String,
        startMs: Long,
        lease: Long = LEASE,
        keyId: String = KEY,
        title: String = TITLE,
    ): ControlCastResult {
        val answer = session.onLoadMedia(lease, castId, URL, title, DURATION_MS, startMs, null, keyId)
        scope.runCurrent()
        return answer
    }

    private lateinit var scope: TestScope

    private fun TestScope.session(player: RecordingPlayer, points: ResumePoints): SessionController {
        scope = this
        return SessionController(
            player,
            backgroundScope,
            { true },
            { ProbeResult.Ok(PROBE_MS) },
            clock = { testScheduler.currentTime },
            resumePoints = points,
        )
    }

    /** A film from the top, on screen, with the picture now at [posMs]. */
    private fun TestScope.playingAt(posMs: Long, points: ResumePoints = ResumePoints()): Harness {
        val player = RecordingPlayer()
        val h = Harness(session(player, points), player)
        h.load(CAST, startMs = 0L)
        player.renderFirstFrame()
        check(h.session.stage is MediaStage.Active) { "fixture never reached Active" }
        player.frame = frame(posMs)
        return h
    }

    private fun TestScope.settle(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun frame(posMs: Long, phase: PlaybackPhase = PlaybackPhase.Playing) = PlaybackFrame(
        posMs = posMs,
        durationMs = DURATION_MS,
        playing = phase == PlaybackPhase.Playing,
        bufferedMs = posMs,
        phase = phase,
        volume = 1f,
    )

    private companion object {
        const val KEY = "key-a"
        const val CAST = "cast-a"
        const val CAST_B = "cast-b"
        const val CAST_C = "cast-c"
        const val LEASE = 1L
        const val URL = "http://192.168.42.17:8080/v/token"
        const val TITLE = "Film"
        const val DURATION_MS = 7_200_000L
        const val PROBE_MS = 7L
    }
}

package com.flick.receiver.session

import androidx.media3.common.PlaybackException
import com.flick.receiver.net.ControlLossReason
import com.flick.receiver.net.ProbeResult
import com.flick.receiver.player.CastStats
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** log-upload §3: exactly one `cast_summary` per cast, whichever way it ends. */
class CastSummarySessionTest {

    private class Harness(val session: SessionController, val player: RecordingPlayer, val summaries: MutableList<Map<String, String>>)

    private fun TestScope.harness(started: () -> Boolean = { true }): Harness {
        val player = RecordingPlayer()
        val summaries = ArrayList<Map<String, String>>()
        val session = SessionController(
            player,
            backgroundScope,
            started,
            { ProbeResult.Ok(PROBE_MS) },
            clock = { testScheduler.currentTime },
            castSummary = { fields -> summaries += fields.associate { (k, v) -> k to v.toString() } },
        )
        return Harness(session, player, summaries)
    }

    private fun TestScope.active(): Harness {
        val h = harness()
        h.session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        advanceTimeBy(1_200L)
        runCurrent()
        h.player.renderFirstFrame()
        check(h.session.stage is MediaStage.Active)
        h.player.stats = STATS
        return h
    }

    @Test fun aStoppedFilmSummarisesItsPlaybackOnce() = runTest {
        val h = active()
        h.session.onStop(CAST)
        h.session.onStop(CAST)
        h.session.forceLocalTeardown()

        val summary = h.summaries.single()
        assertEquals("stopped", summary["outcome"])
        assertEquals("1200", summary["ttff_ms"])
        assertEquals("3600", summary["watched_s"])
        assertEquals("2", summary["rebuffers"])
        assertEquals("850", summary["rebuffer_ms"])
        assertEquals("14", summary["dropped_frames"])
        assertEquals("dvhe", summary["video"])
        assertEquals("dv", summary["hdr"])
        assertEquals("2160", summary["height"])
        assertEquals("c2_mtk_dvhe_sth_decoder", summary["decoder"])
        assertEquals("60000", summary["peak_kbps"])
        assertEquals("1", summary["startups"])
        assertTrue(summary.getValue("cast").startsWith("c"))
    }

    @Test fun everyEndPathWritesExactlyOne() = runTest {
        val ends: List<Pair<String, (Harness) -> Unit>> = listOf(
            "cancelled" to { h -> h.session.onCancelLoad(CAST) },
            "local_teardown" to { h -> h.session.forceLocalTeardown() },
            "local_teardown" to { h -> h.session.onBackground() },
            "stopped" to { h -> h.session.backToStandby() },
            "control_lost" to { h -> h.session.onControlLost(LEASE, ControlLossReason.CLOSED, KEY) },
            "replaced" to { h -> h.session.onLoadMedia(LEASE, CAST_B, URL, TITLE, DURATION_MS, 0L, null) },
            "failed" to { h ->
                h.player.failPlayback(PlaybackException("io", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
            },
        )
        for ((outcome, end) in ends) {
            val h = active()
            end(h)
            // Whatever else follows must not write a second one.
            h.session.onStop(CAST)
            h.session.forceLocalTeardown()
            val forCast = h.summaries.filter { it["outcome"] == outcome }
            assertEquals("$outcome: ${h.summaries}", 1, forCast.size)
            val castA = h.summaries.filter { it["ttff_ms"] == "1200" }
            assertEquals("$outcome: one for the first cast", 1, castA.size)
        }
    }

    @Test fun aHeldFilmThatIsNeverRescuedEndsAsControlLostOnce() = runTest {
        val h = active()
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        runCurrent()
        assertTrue(h.summaries.isEmpty())
        advanceTimeBy(CastReattachPolicy.ORPHAN_GRACE_MS + 60_000L)
        runCurrent()
        h.session.forceLocalTeardown()
        assertEquals(listOf("control_lost"), h.summaries.map { it["outcome"] })
    }

    @Test fun aReadoptedFilmKeepsItsOneSummaryForItsRealEnd() = runTest {
        val h = active()
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        runCurrent()
        h.session.onReadoptMedia(LEASE + 1L, KEY, CAST, URL)
        h.session.onStop(CAST)
        assertEquals(listOf("stopped"), h.summaries.map { it["outcome"] })
    }

    @Test fun aCastThatNeverStartedAPlayerReportsNoOtherCastsCounters() = runTest {
        val h = harness()
        h.player.stats = STATS
        h.session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        h.session.onCancelLoad(CAST)

        val summary = h.summaries.single()
        assertEquals("cancelled", summary["outcome"])
        assertFalse("no frame, no ttff_ms", summary.containsKey("ttff_ms"))
        assertFalse(summary.containsKey("height"))
        assertEquals("0", summary["rebuffers"])
        assertEquals("none", summary["video"])
        assertEquals("none", summary["decoder"])
        assertEquals("0", summary["startups"])
        assertEquals(0, h.player.statsReads)
    }

    @Test fun aStartupFailureIsOneFailedSummaryWithItsCode() = runTest {
        val h = harness()
        h.session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()
        h.player.failStartup(PlaybackException("codec", null, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        h.session.onStop(CAST)

        val summary = h.summaries.single()
        assertEquals("failed", summary["outcome"])
        assertFalse(summary.containsKey("ttff_ms"))
        assertEquals("true", summary["before_ready"])
        assertTrue(summary.containsKey("code"))
    }

    @Test fun aHeldFilmItsPhoneLetGoEndsAsDroppedByPhoneOnce() = runTest {
        val h = active()
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        runCurrent()
        h.session.onPhoneReturned(KEY, LEASE + 1L)
        advanceTimeBy(CastReattachPolicy.RETURNED_GRACE_MS + 1L)
        runCurrent()
        h.session.forceLocalTeardown()
        assertEquals(listOf("dropped_by_phone"), h.summaries.map { it["outcome"] })
        assertEquals("3600", h.summaries.single()["watched_s"])
    }

    @Test fun aHeldFilmWhosePhoneIsForgottenEndsAsForgottenOnce() = runTest {
        val h = active()
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        runCurrent()
        h.session.onPhoneForgotten(KEY)
        h.session.forceLocalTeardown()
        assertEquals(listOf("forgotten"), h.summaries.map { it["outcome"] })
    }

    /** Each start resets the player's counters; the one summary adds the runs up. */
    @Test fun anOrphanSupersededByTheSameCastAddsBothRunsUp() = runTest {
        val h = active()
        h.session.onControlLost(LEASE, ControlLossReason.DROPPED, KEY)
        runCurrent()
        h.session.onLoadMedia(LEASE + 1L, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()
        h.player.stats = LATER
        advanceTimeBy(500L)
        h.player.renderFirstFrame()
        h.session.onStop(CAST)

        val summary = h.summaries.single()
        assertEquals("stopped", summary["outcome"])
        assertEquals("2", summary["startups"])
        assertEquals("the first frame's time is kept", "1200", summary["ttff_ms"])
        assertEquals("3", summary["rebuffers"])
        assertEquals("1350", summary["rebuffer_ms"])
        assertEquals("21", summary["dropped_frames"])
        assertEquals("3610", summary["watched_s"])
        assertEquals("1080", summary["height"])
        assertEquals("hevc", summary["video"])
    }

    @Test fun aStartupRetryAddsBothAttemptsUp() = runTest {
        val h = harness()
        h.session.onLoadMedia(LEASE, CAST, URL, TITLE, DURATION_MS, 0L, null)
        runCurrent()
        h.player.stats = STATS.copy(playedMs = 0L)
        h.player.failStartup(PlaybackException("io", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(2, h.player.startups)
        h.player.stats = LATER
        h.player.renderFirstFrame()
        h.session.onStop(CAST)

        val summary = h.summaries.single()
        assertEquals("2", summary["startups"])
        assertEquals("3", summary["rebuffers"])
        assertEquals("10", summary["watched_s"])
    }

    private companion object {
        const val KEY = "key-a"
        const val CAST = "cast-a"
        const val CAST_B = "cast-b"
        const val LEASE = 1L
        const val URL = "http://phone.test:8080/v/token"
        const val TITLE = "Film"
        const val DURATION_MS = 7_200_000L
        const val PROBE_MS = 7L

        val STATS = CastStats(
            rebuffers = 2,
            rebufferMs = 850L,
            droppedFrames = 14L,
            playedMs = 3_600_400L,
            videoMimeType = "video/dolby-vision",
            videoCodecs = "dvhe.08.06",
            colorTransfer = 6,
            height = 2160,
            decoderName = "c2.mtk.dvhe.sth.decoder",
            peakBitrate = 60_000_000,
        )

        val LATER = CastStats(
            rebuffers = 1,
            rebufferMs = 500L,
            droppedFrames = 7L,
            playedMs = 10_000L,
            videoMimeType = "video/hevc",
            videoCodecs = null,
            colorTransfer = 6,
            height = 1080,
            decoderName = "c2.mtk.hevc.decoder",
            peakBitrate = 0,
        )
    }
}

package com.flick.sender.net

import org.junit.Assert.assertEquals
import org.junit.Test

class CastSummaryRecorderTest {

    private var now = 0L
    private var served = 0L
    private val lines = mutableListOf<Map<String, Any?>>()
    private val recorder = CastSummaryRecorder(
        clockMs = { now },
        servedBytes = { served },
        sink = { event, fields ->
            assertEquals(CastSummaryRecorder.EVENT, event)
            lines += fields.toMap()
        },
    )

    @Test fun aWatchedCastIsSummarisedOnceWithItsNumbers() {
        served = 5_000_000L
        recorder.begin("a", startedAtMs = 0L)
        now = 2_400L
        recorder.onPlaying("a")
        recorder.onPhase("a", playing = true)
        served = 1_505_000_000L
        now = 62_400L
        recorder.onPhase("a", playing = false)
        now = 70_000L
        recorder.onPhase("a", playing = true)
        recorder.onReconnected("a", dropMs = 900L)
        recorder.onReconnected("a", dropMs = 3_100L)
        now = 80_000L
        recorder.outcome("a", CastSummaryRecorder.STOPPED)
        recorder.finish("a", tvVersion = 501)

        assertEquals(
            listOf(
                mapOf(
                    "outcome" to "stopped",
                    "code" to "none",
                    "start_ms" to 2_400L,
                    "watched_s" to 70L,
                    "served_mb" to 1_500L,
                    "reconnects" to 2,
                    "longest_drop_ms" to 3_100L,
                    "tv_version" to 501,
                ),
            ),
            lines,
        )
    }

    @Test fun overlappingEndPathsRecordExactlyOneLinePerCast() {
        recorder.begin("a", 0L)
        recorder.outcome("a", CastSummaryRecorder.FAILED, "startup_timeout")
        // The terminal's cleanup, then the startup job's own finally, then a stale stop.
        recorder.finish("a", tvVersion = -1)
        recorder.finish("a", tvVersion = -1)
        recorder.outcome("a", CastSummaryRecorder.STOPPED)
        recorder.finish("a", tvVersion = -1)
        // A late begin for a cast already summarised does not reopen it.
        recorder.begin("a", 10L)
        recorder.finish("a", tvVersion = -1)

        assertEquals(1, lines.size)
        assertEquals("failed", lines.single()["outcome"])
        assertEquals("startup_timeout", lines.single()["code"])
        assertEquals(false, "start_ms" in lines.single())
    }

    @Test fun theFirstNamedOutcomeWinsAndNoneNamedIsEnded() {
        recorder.begin("a", 0L)
        recorder.outcome("a", CastSummaryRecorder.TV_STOPPED)
        recorder.outcome("a", CastSummaryRecorder.FAILED, "x")
        recorder.finish("a", -1)
        recorder.begin("b", 0L)
        recorder.finish("b", -1)
        assertEquals(listOf("tv_stopped", "ended"), lines.map { it["outcome"] })
    }

    @Test fun aCastLeftOpenIsSummarisedAsReplacedWhenTheNextBegins() {
        recorder.begin("a", 0L)
        recorder.begin("b", 0L)
        recorder.finish("b", 400)
        assertEquals(listOf("replaced", "ended"), lines.map { it["outcome"] })
    }

    @Test fun anotherCastsEventsAreIgnored() {
        recorder.begin("a", 0L)
        recorder.onPlaying("b")
        recorder.onReconnected("b", 5_000L)
        recorder.outcome("b", CastSummaryRecorder.FAILED)
        recorder.finish("b", 1)
        recorder.finish("a", 1)
        assertEquals(1, lines.size)
        assertEquals("ended", lines.single()["outcome"])
        assertEquals(0, lines.single()["reconnects"])
    }

    @Test fun playingTimeStillRunningAtTheEndCounts() {
        recorder.begin("a", 0L)
        now = 1_000L
        recorder.onPlaying("a")
        recorder.onPhase("a", playing = true)
        recorder.onPhase("a", playing = true)
        now = 31_999L
        recorder.finish("a", -1)
        assertEquals(30L, lines.single()["watched_s"])
    }

    @Test fun timeWithTheControlLinkDownIsNotWatched() {
        recorder.begin("a", 0L)
        now = 1_000L
        recorder.onPlaying("a")
        recorder.onPhase("a", playing = true)
        now = 11_000L
        recorder.onControlLost("a")
        // The reattach takes most of ten minutes; the TV's next PLAYING restarts the clock.
        now = 590_000L
        recorder.onReconnected("a", dropMs = 579_000L)
        recorder.onPhase("a", playing = true)
        now = 600_000L
        recorder.finish("a", -1)
        assertEquals(20L, lines.single()["watched_s"])
        assertEquals(579_000L, lines.single()["longest_drop_ms"])
    }

    @Test fun startTimeIsMeasuredFromTheTapTheRecorderWasGiven() {
        // A retry hold and a second dial sit between the tap and this cast's own start.
        recorder.begin("b", startedAtMs = 0L)
        now = 7_500L
        recorder.onPlaying("b")
        recorder.finish("b", -1)
        assertEquals(7_500L, lines.single()["start_ms"])
    }
}

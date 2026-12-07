package com.flick.sender.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** The process-wide bridge between the control socket and the service holding the locks. */
class CastRestBridgeTest {

    private val woke = mutableListOf<WakeReason>()
    private val listener: (WakeReason) -> Unit = { woke += it }
    private var restingFrames = 0
    private val onRestingFrame: () -> Unit = { restingFrames++ }
    private val t0 = 50_000_000L
    private val minute = 60_000L

    private companion object {
        const val CONTROL = "src/main/java/com/flick/sender/net/ControlClient.kt"
    }

    @Before fun attach() {
        CastRestBridge.end()
        CastRestBridge.attach(listener, onRestingFrame)
    }

    @After fun detach() {
        CastRestBridge.end()
        CastRestBridge.detach(listener)
    }

    @Test fun theListenerHearsOnlyTheWayOutOfARest() {
        rest()
        assertTrue(CastRestBridge.resting.value)

        CastRestBridge.tvPhase("paused", t0 + 16L * minute)
        CastRestBridge.tvPhase("playing", t0 + 16L * minute + 1L)
        CastRestBridge.command(t0 + 16L * minute + 2L)

        assertEquals(listOf(WakeReason.TV_PHASE), woke)
        assertFalse(CastRestBridge.resting.value)
    }

    @Test fun aCommandWakes() {
        rest()
        CastRestBridge.command(t0 + 16L * minute)
        assertEquals(listOf(WakeReason.COMMAND), woke)
    }

    @Test fun theServiceTakingTheLocksItselfIsNotCalledBack() {
        rest()
        assertEquals(WakeReason.SERVING, CastRestBridge.activityTaken(WakeReason.SERVING, t0 + 16L * minute))
        assertTrue(woke.isEmpty())
        assertFalse(CastRestBridge.resting.value)
    }

    @Test fun endedIsNotPaused() {
        CastRestBridge.begin(t0)
        var now = t0
        while (now <= t0 + 30L * minute) {
            CastRestBridge.tvPhase("ended", now)
            now += RestPolicy.TV_RESTING_INTERVAL_MS
        }
        assertNull(CastRestBridge.enterIfDue(t0 + 30L * minute))
    }

    @Test fun aDetachedListenerHearsNothing() {
        CastRestBridge.detach(listener)
        rest()
        CastRestBridge.tvPhase("paused", t0 + 16L * minute)
        CastRestBridge.command(t0 + 16L * minute + 1L)
        assertTrue(woke.isEmpty())
        assertEquals(0, restingFrames)
    }

    @Test fun aQuietTvWakesOnlyARest() {
        CastRestBridge.tvQuiet(t0)
        rest()
        CastRestBridge.tvQuiet(t0 + 16L * minute)
        assertEquals(listOf(WakeReason.TV_QUIET), woke)
        assertFalse(CastRestBridge.resting.value)
        CastRestBridge.tvQuiet(t0 + 16L * minute + 1L)
        assertEquals(listOf(WakeReason.TV_QUIET), woke)
    }

    /** Only frames that leave the cast resting re-arm the watchdog. */
    @Test fun pausedFramesDuringARestAreReported() {
        rest()
        assertEquals(0, restingFrames)
        CastRestBridge.tvPhase("paused", t0 + 15L * minute + 10_000L)
        CastRestBridge.tvPhase("paused", t0 + 15L * minute + 20_000L)
        assertEquals(2, restingFrames)

        CastRestBridge.command(t0 + 16L * minute)
        CastRestBridge.tvPhase("paused", t0 + 16L * minute + 10_000L)
        assertEquals(2, restingFrames)
    }

    @Test fun aPlayingFrameDuringARestWakesWithoutReArming() {
        rest()
        CastRestBridge.tvPhase("playing", t0 + 15L * minute + 10_000L)
        assertEquals(listOf(WakeReason.TV_PHASE), woke)
        assertEquals(0, restingFrames)
    }

    @Test fun endingARestingCastAnswersCastEnded() {
        rest()
        assertEquals(WakeReason.CAST_ENDED, CastRestBridge.end())
        assertFalse(CastRestBridge.resting.value)
        assertTrue(woke.isEmpty())
    }

    /**
     * The control client is the only thing that feeds commands in, and `ping` must never be
     * one: the ping watch and liveness checks would otherwise keep every cast awake.
     */
    @Test fun theControlClientFeedsEveryVerbButPing() {
        val text = generateSequence(File("").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, CONTROL), File(it, "sender/$CONTROL")) }
            .firstOrNull { it.isFile }
            ?.readText()
            ?: throw AssertionError("cannot locate $CONTROL")
        assertTrue(Regex("""if \(verb != "ping"\) \{[^}]*CastRestBridge\.command\(""").containsMatchIn(text))
        assertEquals(1, Regex("""CastRestBridge\.command\(""").findAll(text).count())
    }

    private fun rest() {
        CastRestBridge.begin(t0)
        var now = t0
        while (now <= t0 + 15L * minute) {
            CastRestBridge.tvPhase("paused", now)
            now += RestPolicy.TV_RESTING_INTERVAL_MS
        }
        assertEquals(15L * minute, CastRestBridge.enterIfDue(t0 + 15L * minute))
    }
}

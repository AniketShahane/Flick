package com.flick.sender.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When a control link lost under a playing film is put back rather than the film re-cast.
 *
 * The fault is a Wi-Fi blip of a second or two. It destroys every socket bound to the
 * address of whichever side blipped, while the TV holds tens of seconds of buffer and the
 * receiver keeps the orphaned cast for a grace period of its own. The same window is what
 * carries a film through the outages that outlast that buffer.
 */
class ControlReattachPolicyTest {

    private fun reattaches(
        reachedActive: Boolean = true,
        serverRunning: Boolean = true,
        canDial: Boolean = true,
        address: ServedAddress = ServedAddress.SAME,
        attempt: Int = 1,
    ) = ControlReattachPolicy.reattaches(reachedActive, serverRunning, canDial, address, attempt)

    @Test fun aPlayingCastStillBeingServedIsReattached() {
        assertTrue(reattaches())
    }

    /** The blip the phone itself took: the address is gone for now and may come back. */
    @Test fun anAbsentAddressIsStillWorthWaitingFor() {
        assertTrue(reattaches(address = ServedAddress.ABSENT))
    }

    /** The URL the TV holds names an address this phone no longer has. */
    @Test fun aChangedAddressGoesStraightToTheOldRules() {
        assertFalse(reattaches(address = ServedAddress.CHANGED))
    }

    /** A startup has no film on the TV to keep, and keeps its own one quiet re-dial. */
    @Test fun aStartupIsNeverReattached() {
        assertFalse(reattaches(reachedActive = false))
    }

    @Test fun nothingBeingServedMeansNothingToReattachTo() {
        assertFalse(reattaches(serverRunning = false))
    }

    @Test fun noPairingMeansNoDial() {
        assertFalse(reattaches(canDial = false))
    }

    /** A link that drops as fast as it is put back is surfaced rather than patched forever. */
    @Test fun theStreakIsBounded() {
        assertTrue(reattaches(attempt = ControlReattachPolicy.MAX_ATTEMPTS))
        assertFalse(reattaches(attempt = ControlReattachPolicy.MAX_ATTEMPTS + 1))
    }

    @Test fun theFirstReattachIsAttemptOne() {
        assertEquals(1, ControlReattachPolicy.attempt(emptyList(), nowMs = 5_000L))
    }

    /** Only the reattaches begun inside the last streak window count against the next. */
    @Test fun attemptsAreCountedOverTheWindowNotAsAChain() {
        val window = ControlRecoveryPolicy.STREAK_WINDOW_MS
        val now = 10L * window
        val starts = listOf(now - 3L * window, now - window - 1L, now - window, now - 20_000L, now - 1_000L)

        assertEquals(4, ControlReattachPolicy.attempt(starts, now))
    }

    /** Twice a minute for as long as the film runs: each is put back, and none is refused. */
    @Test fun aLinkThatDropsTwiceAMinuteIsAlwaysPutBack() {
        val starts = ArrayDeque<Long>()
        var now = 1_000L
        repeat(240) {
            val attempt = ControlReattachPolicy.attempt(starts, now)
            assertTrue("drop $it attempt $attempt", reattaches(attempt = attempt))
            starts.addLast(now)
            now += 30_000L
        }
    }

    /** Dropping as fast as it is put back is the loop the bound exists for. */
    @Test fun aLinkThatDropsEverySecondIsSurfaced() {
        val starts = ArrayDeque<Long>()
        var now = 1_000L
        val allowed = (0 until 20).count {
            val ok = reattaches(attempt = ControlReattachPolicy.attempt(starts, now))
            if (ok) starts.addLast(now)
            now += 1_000L
            ok
        }

        assertEquals(ControlReattachPolicy.MAX_ATTEMPTS, allowed)
    }

    /** A dial at the window's very end still has a load to deliver before the TV lets go. */
    @Test fun theWindowClosesInsideTheReceiversGrace() {
        assertTrue(ControlReattachPolicy.WINDOW_MS < ControlReattachPolicy.RECEIVER_ORPHAN_GRACE_MS)
    }

    @Test fun theWindowIsOpenUntilItsEnd() {
        assertTrue(ControlReattachPolicy.open(armedAtMs = 1_000L, nowMs = 1_000L))
        assertTrue(ControlReattachPolicy.open(armedAtMs = 1_000L, nowMs = 1_000L + ControlReattachPolicy.WINDOW_MS - 1))
        assertFalse(ControlReattachPolicy.open(armedAtMs = 1_000L, nowMs = 1_000L + ControlReattachPolicy.WINDOW_MS))
        assertFalse(ControlReattachPolicy.open(armedAtMs = 0L, nowMs = 5_000L))
    }

    @Test fun theServedAddressStillHeldIsTheSame() {
        assertEquals(ServedAddress.SAME, ControlReattachPolicy.address("192.168.42.17", servedOwned = true, interfaceAddress = "192.168.42.17"))
        assertEquals(ServedAddress.SAME, ControlReattachPolicy.address("192.168.42.17", servedOwned = false, interfaceAddress = "192.168.42.17"))
    }

    @Test fun anInterfaceWithNoAddressIsABlip() {
        assertEquals(ServedAddress.ABSENT, ControlReattachPolicy.address("192.168.42.17", servedOwned = false, interfaceAddress = null))
    }

    @Test fun anInterfaceBackOnAnotherAddressHasMoved() {
        assertEquals(ServedAddress.CHANGED, ControlReattachPolicy.address("192.168.42.17", servedOwned = false, interfaceAddress = "192.168.42.88"))
    }

    @Test fun onlyAHeldAddressIsWorthADial() {
        assertTrue(ControlReattachPolicy.dials(ServedAddress.SAME))
        assertFalse(ControlReattachPolicy.dials(ServedAddress.ABSENT))
        assertFalse(ControlReattachPolicy.dials(ServedAddress.CHANGED))
    }

    @Test fun dialsBackOffByDoublingToTheCap() {
        val waits = (0..7).map { ControlReattachPolicy.nextDelayMs(dials = it, addressAbsent = false) }
        assertEquals(listOf(500L, 500L, 1_000L, 2_000L, 4_000L, 8_000L, 8_000L, 8_000L), waits)
    }

    @Test fun aLargeDialCountNeverOverflowsTheCap() {
        assertEquals(ControlReattachPolicy.RETRY_CAP_MS, ControlReattachPolicy.nextDelayMs(dials = 10_000, addressAbsent = false))
    }

    /** The address coming back is the moment to dial, and a doubled wait would sleep past it. */
    @Test fun anAbsentAddressIsPolledAtTheBaseRate() {
        assertEquals(ControlReattachPolicy.RETRY_BASE_MS, ControlReattachPolicy.nextDelayMs(dials = 6, addressAbsent = true))
    }

    @Test fun noWaitSleepsPastTheEndOfTheWindow() {
        assertEquals(3_000L, ControlReattachPolicy.delayWithinWindowMs(8_000L, armedAtMs = 0L, nowMs = ControlReattachPolicy.WINDOW_MS - 3_000L))
        assertEquals(500L, ControlReattachPolicy.delayWithinWindowMs(500L, armedAtMs = 0L, nowMs = 1_000L))
        assertEquals(1L, ControlReattachPolicy.delayWithinWindowMs(8_000L, armedAtMs = 0L, nowMs = ControlReattachPolicy.WINDOW_MS - 1L))
    }

    /** Dialing that goes on past the window keeps its whole wait: one cut to nothing would spin. */
    @Test fun aWaitPastTheWindowIsNeverCutToNothing() {
        val window = ControlReattachPolicy.WINDOW_MS

        assertEquals(8_000L, ControlReattachPolicy.delayWithinWindowMs(8_000L, armedAtMs = 0L, nowMs = window))
        assertEquals(8_000L, ControlReattachPolicy.delayWithinWindowMs(8_000L, armedAtMs = 0L, nowMs = window + 1L))
        assertEquals(500L, ControlReattachPolicy.delayWithinWindowMs(500L, armedAtMs = 0L, nowMs = window + 3_600_000L))
    }

    @Test fun theDialingGoesOnForTheWholeWindowWhateverTheTvIsDoing() {
        assertTrue(ControlReattachPolicy.continues(armedAtMs = 1_000L, nowMs = 1_000L, tvPulling = false))
        assertTrue(ControlReattachPolicy.continues(1_000L, 1_000L + ControlReattachPolicy.WINDOW_MS - 1L, tvPulling = false))
    }

    /** A TV still taking the film is playing it, and giving up would end the server it plays from. */
    @Test fun pastTheWindowTheDialingGoesOnOnlyWhileTheTvIsPulling() {
        val end = 1_000L + ControlReattachPolicy.WINDOW_MS

        assertTrue(ControlReattachPolicy.continues(1_000L, end, tvPulling = true))
        assertTrue(ControlReattachPolicy.continues(1_000L, end + 3_600_000L, tvPulling = true))
        assertFalse(ControlReattachPolicy.continues(1_000L, end, tvPulling = false))
        assertFalse(ControlReattachPolicy.continues(armedAtMs = 0L, nowMs = 5_000L, tvPulling = true))
    }

    /**
     * A playing TV reads in bursts, and the gap between two is nearly the receiver's longest
     * buffer (`BufferBudget.maxBufferMs`, 180 s) for a light file.
     */
    @Test fun aPlayingTvIsStillPullingAcrossItsLongestQuietGap() {
        assertTrue(ControlReattachPolicy.PULLING_WINDOW_MS >= 180_000L)
        assertTrue(ControlReattachPolicy.PULLING_WINDOW_MS > ControlRecoveryPolicy.SERVING_WINDOW_MS)
    }

    /** The first unanswered dials each drop the direct link; minutes of them may not. */
    @Test fun unansweredDialsReleaseTheDirectLinkEagerlyThenSparingly() {
        val spacing = ControlReattachPolicy.LINK_RELEASE_SPACING_MS
        repeat(ControlReattachPolicy.EAGER_LINK_RELEASES) {
            assertTrue(ControlReattachPolicy.releasesLink(releases = it, lastReleaseAtMs = 10_000L, nowMs = 10_500L))
        }
        val spent = ControlReattachPolicy.EAGER_LINK_RELEASES

        assertFalse(ControlReattachPolicy.releasesLink(spent, lastReleaseAtMs = 10_000L, nowMs = 10_000L + spacing - 1L))
        assertTrue(ControlReattachPolicy.releasesLink(spent, lastReleaseAtMs = 10_000L, nowMs = 10_000L + spacing))
    }

    /** A whole window of unanswered dials spends a bounded number of releases. */
    @Test fun aWholeWindowOfUnansweredDialsSpendsFewReleases() {
        var releases = 0
        var lastAt = 0L
        var now = 0L
        var dials = 0
        while (now < ControlReattachPolicy.WINDOW_MS) {
            now += ControlReattachPolicy.nextDelayMs(dials, addressAbsent = false)
            dials += 1
            if (ControlReattachPolicy.releasesLink(releases, lastAt, now)) {
                releases += 1
                lastAt = now
            }
        }

        assertTrue("dials=$dials", dials > 60)
        assertTrue("releases=$releases", releases <= ControlReattachPolicy.EAGER_LINK_RELEASES + 10)
    }

    /** The whole backoff fits the window several times over, so a short blip is met early. */
    /** A window of minutes must not fill the log's ring with one identical line per dial. */
    @Test fun aLongRunOfIdenticalDialsIsLoggedSparingly() {
        var dial = 0
        var logged = 0
        var elapsedMs = 0L
        while (elapsedMs < ControlReattachPolicy.WINDOW_MS) {
            elapsedMs += ControlReattachPolicy.nextDelayMs(dial, addressAbsent = false)
            dial += 1
            if (ControlReattachPolicy.logsDial(dial, sameAnswer = dial > 1)) logged += 1
        }

        assertTrue("dials=$dial", dial > 60)
        assertTrue("logged=$logged", logged <= 20)
    }

    @Test fun theFirstDialsAndEveryChangedAnswerAreLogged() {
        for (dial in 1..ControlReattachPolicy.EAGER_DIAL_LOGS) {
            assertTrue(ControlReattachPolicy.logsDial(dial, sameAnswer = true))
        }
        assertFalse(ControlReattachPolicy.logsDial(ControlReattachPolicy.EAGER_DIAL_LOGS + 1, sameAnswer = true))
        assertTrue(ControlReattachPolicy.logsDial(ControlReattachPolicy.EAGER_DIAL_LOGS + 1, sameAnswer = false))
        assertTrue(ControlReattachPolicy.logsDial(4 * ControlReattachPolicy.DIAL_LOG_EVERY, sameAnswer = true))
    }

    @Test fun theFirstFiveDialsLandInsideTheWindow() {
        val firstFive = (0..4).sumOf { ControlReattachPolicy.nextDelayMs(dials = it, addressAbsent = false) }
        assertTrue(firstFive < ControlReattachPolicy.WINDOW_MS)
    }

    @Test fun aResumeIsTheWayBack() {
        val endpoint = ControlClient.AuthenticatedEndpoint("tv", "key", "Living room", "192.168.42.17", "192.168.42.190", 8765)
        assertEquals(ReattachDial.RESUMED, ControlReattachPolicy.classify(ControlClient.Result.Resumed(endpoint)))
    }

    /** No path yet, or a receiver still holding this phone's own half-open socket. */
    @Test fun aPathNotBackYetIsRetried() {
        listOf(
            ControlClient.Result.Unreachable(fault = DialFault.NO_NETWORK),
            ControlClient.Result.TimedOut(),
            ControlClient.Result.RejectedByTv(),
            ControlClient.Result.Busy,
            ControlClient.Result.Denied("busy"),
            ControlClient.Result.Denied("surface"),
        ).forEach { assertEquals(it.toString(), ReattachDial.RETRY, ControlReattachPolicy.classify(it)) }
    }

    /** The TV answering with a failure ends the window; a further dial would only repeat it. */
    @Test fun aTvThatRefusesEndsTheWindow() {
        listOf(
            ControlClient.Result.Denied("proof"),
            ControlClient.Result.Denied(null),
            ControlClient.Result.ProtocolError(),
            ControlClient.Result.UpdateRequired,
        ).forEach { assertEquals(it.toString(), ReattachDial.REFUSED, ControlReattachPolicy.classify(it)) }
    }

    @Test fun theReloadStartsWhereTheTvLastWas() {
        assertEquals(1_234_000L, ControlReattachPolicy.loadStartMs(confirmedMs = 1_234_000L, wireDurationMs = 7_200_000L))
    }

    /** The receiver closes the socket on startMs > durationMs, which would end the cast. */
    @Test fun theReloadNeverStartsPastTheWireDuration() {
        assertEquals(7_200_000L, ControlReattachPolicy.loadStartMs(confirmedMs = 7_200_040L, wireDurationMs = 7_200_000L))
        assertEquals(0L, ControlReattachPolicy.loadStartMs(confirmedMs = -5L, wireDurationMs = 7_200_000L))
        assertEquals(9_000L, ControlReattachPolicy.loadStartMs(confirmedMs = 9_000L, wireDurationMs = 0L))
    }

    /** A re-adopt answers loadReady with 0/0; anything a startup measured is a fresh start. */
    @Test fun aFreshStartIsToldFromAReadopt() {
        assertFalse(ControlReattachPolicy.restarted(probeLatencyMs = 0L, startupMs = 0L))
        assertTrue(ControlReattachPolicy.restarted(probeLatencyMs = 0L, startupMs = 840L))
        assertTrue(ControlReattachPolicy.restarted(probeLatencyMs = 35L, startupMs = 0L))
    }

    /** The re-cast fallback keeps the serving gate, taken at either end of the reattach. */
    @Test fun theFallbackStillAsksForBytes() {
        assertTrue(ControlReattachPolicy.fallbackServing(servingAtLoss = true, servingNow = false, windowClosed = false))
        assertTrue(ControlReattachPolicy.fallbackServing(servingAtLoss = false, servingNow = true, windowClosed = false))
        assertFalse(ControlReattachPolicy.fallbackServing(servingAtLoss = false, servingNow = false, windowClosed = false))
    }

    /** Ten minutes on, bytes at the loss say nothing: the terminal and its block wait take it. */
    @Test fun bytesAtTheLossAreStaleOnceTheWholeWindowHasRun() {
        assertFalse(ControlReattachPolicy.fallbackServing(servingAtLoss = true, servingNow = false, windowClosed = true))
        assertTrue(ControlReattachPolicy.fallbackServing(servingAtLoss = true, servingNow = true, windowClosed = true))
    }

    /** The window is long enough for the outages that outlast a buffer, not only for blips. */
    @Test fun theWindowOutlastsARouterComingBack() {
        assertTrue(ControlReattachPolicy.WINDOW_MS >= 5L * 60_000L)
    }
}

package com.flick.receiver.library

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketTimeoutException

/**
 * The doorbell's LAN search, its patience before blaming the phone, its slow tail, the reason
 * it gives, and how it reads the TV's own network after standby. Addresses are documentation
 * and 10/8 examples only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvDoorbellSearchTest {

    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val tvId = "EREREREREREREREREREREQ"
    private val keyId = "IiIiIiIiIiIiIiIiIiIiIg"
    private val phoneNonce = "MzMzMzMzMzMzMzMzMzMzMw"

    // --- Which hosts a search tries ---------------------------------------------------------

    @Test
    fun aSlash24IsSearchedWholeWithoutTheTvItsEdgesOrWhatWasTried() {
        val hosts = KnockPolicy.searchHosts("10.0.0.30", 24, "10.0.0.20", setOf("10.0.0.20"))
        assertEquals(254 - 2, hosts.size)
        assertFalse("10.0.0.30" in hosts)
        assertFalse("10.0.0.20" in hosts)
        assertFalse("10.0.0.0" in hosts)
        assertFalse("10.0.0.255" in hosts)
        assertTrue(hosts.all { it.startsWith("10.0.0.") })
        // Nearest the stored phone host or the TV first.
        assertEquals(setOf("10.0.0.19", "10.0.0.21", "10.0.0.29", "10.0.0.31"), hosts.take(4).toSet())
    }

    @Test
    fun aSlash22IsSearchedWhole() {
        val hosts = KnockPolicy.searchHosts("10.0.1.30", 22, null, emptySet())
        assertEquals(1022 - 1, hosts.size)
        assertTrue("10.0.0.1" in hosts)
        assertTrue("10.0.3.254" in hosts)
        assertTrue("10.0.1.0" in hosts)
        assertTrue("10.0.2.255" in hosts)
        assertFalse("10.0.0.0" in hosts)
        assertFalse("10.0.3.255" in hosts)
        assertFalse("10.0.4.1" in hosts)
    }

    @Test
    fun aWidePrefixIsSearchedOnlyInTheSlash24sOfTheTvAndTheStoredHost() {
        val hosts = KnockPolicy.searchHosts("10.0.5.30", 16, "10.0.9.20", emptySet())
        assertEquals(256 + 256 - 1, hosts.size)
        assertTrue(hosts.all { it.startsWith("10.0.5.") || it.startsWith("10.0.9.") })
        // Inside a /16 a /24's .0 and .255 are ordinary hosts.
        assertTrue("10.0.5.0" in hosts)
        assertTrue("10.0.9.255" in hosts)
        // A stored host outside the TV's network names no block of its own.
        val elsewhere = KnockPolicy.searchHosts("10.0.5.30", 16, "10.1.9.20", emptySet())
        assertEquals(255, elsewhere.size)
        // The network and broadcast addresses of the network itself stay out.
        assertFalse("10.0.0.0" in KnockPolicy.searchHosts("10.0.0.30", 16, null, emptySet()))
    }

    @Test
    fun anUnknownPrefixIsASlash24AndNoSearchFromAPointToPointOrPublicAddress() {
        assertEquals(KnockPolicy.searchHosts("10.0.0.30", 24, null, emptySet()), KnockPolicy.searchHosts("10.0.0.30", null, null, emptySet()))
        assertTrue(KnockPolicy.searchHosts("10.0.0.30", 31, null, emptySet()).isEmpty())
        assertTrue(KnockPolicy.searchHosts("10.0.0.30", 32, null, emptySet()).isEmpty())
        assertTrue(KnockPolicy.searchHosts("192.0.2.30", 24, null, emptySet()).isEmpty())
        assertTrue(KnockPolicy.searchHosts("not an address", 24, null, emptySet()).isEmpty())
        assertEquals(listOf("10.0.0.2"), KnockPolicy.searchHosts("10.0.0.1", 30, null, emptySet()))
    }

    @Test
    fun aSearchTriesThePhonesFirstPortEverywhereBeforeItsSecond() {
        assertEquals(listOf(47_670, 47_671), KnockPolicy.SEARCH_PORTS)
        val pairs = KnockPolicy.searchPairs(listOf("10.0.0.1", "10.0.0.2"))
        assertEquals(listOf("10.0.0.1" to 47_670, "10.0.0.2" to 47_670, "10.0.0.1" to 47_671, "10.0.0.2" to 47_671), pairs)
    }

    @Test
    fun aPhoneIsSearchedForEveryTwoMinutesByStartsEveryThirtySecondsByKeysAndEverySixInTheTail() {
        assertTrue(KnockPolicy.searchDue(null, 0, RoundKind.START))
        assertFalse(KnockPolicy.searchDue(1_000, 1_000 + KnockPolicy.SEARCH_GAP_MS - 1, RoundKind.START))
        assertTrue(KnockPolicy.searchDue(1_000, 1_000 + KnockPolicy.SEARCH_GAP_MS, RoundKind.START))
        assertFalse(KnockPolicy.searchDue(1_000, 1_000 + KnockPolicy.SEARCH_GAP_MS - 1, RoundKind.AGAIN))
        assertFalse(KnockPolicy.searchDue(1_000, 1_000 + KnockPolicy.SEARCH_KEY_GAP_MS - 1, RoundKind.KEY))
        assertTrue(KnockPolicy.searchDue(1_000, 1_000 + KnockPolicy.SEARCH_KEY_GAP_MS, RoundKind.KEY))
        assertFalse(KnockPolicy.searchDue(1_000, 1_000 + KnockPolicy.SEARCH_TAIL_GAP_MS - 1, RoundKind.TAIL))
        assertTrue(KnockPolicy.searchDue(1_000, 1_000 + KnockPolicy.SEARCH_TAIL_GAP_MS, RoundKind.TAIL))
        assertEquals(30_000L, KnockPolicy.SEARCH_KEY_GAP_MS)
        assertEquals(360_000L, KnockPolicy.SEARCH_TAIL_GAP_MS)
        assertTrue(KnockPolicy.searchesAfter(null))
        assertTrue(KnockPolicy.searchesAfter(KnockOutcome.UNREACHABLE))
        // Something took the connection at the stored address: the phone, slow or rate-limited.
        listOf(KnockOutcome.NO_HELLO, KnockOutcome.SILENT, KnockOutcome.ANSWERED, KnockOutcome.NO_LAN, KnockOutcome.NO_KEY).forEach {
            assertFalse(it.name, KnockPolicy.searchesAfter(it))
        }
    }

    @Test
    fun anyReplyEndsASearchButOnlyConnectingOrAskingIsRemembered() {
        val replies = setOf(KnockOutcome.ANSWERED, KnockOutcome.ASKED, KnockOutcome.DECLINED)
        KnockOutcome.entries.forEach { assertEquals(it.name, it in replies, KnockPolicy.unprovenCounts(it)) }
        KnockOutcome.entries.forEach {
            assertEquals(it.name, it == KnockOutcome.ANSWERED || it == KnockOutcome.ASKED, KnockPolicy.unprovenFinds(it))
        }
        val greets = replies + KnockOutcome.SILENT + KnockOutcome.NOT_STARTED
        KnockOutcome.entries.forEach { assertEquals(it.name, it in greets, KnockPolicy.greeted(it)) }
    }

    @Test
    fun aSearchReachesASlash24AtBothPortsWithEveryHostSilentButOnlyTheNearestOfASlash22() {
        assertEquals(128, KnockPolicy.SEARCH_CONCURRENCY)
        assertEquals(2_000, KnockPolicy.SEARCH_CONNECT_TIMEOUT_MS)
        assertEquals(12_000L, KnockPolicy.SEARCH_BUDGET_MS)
        val reach = KnockPolicy.searchReach()
        assertEquals(6 * 128, reach)
        val slash24 = KnockPolicy.searchPairs(KnockPolicy.searchHosts("10.0.0.30", 24, "10.0.0.20", setOf("10.0.0.20")))
        assertTrue("a /24 is ${slash24.size} pairs", slash24.size <= reach)
        val slash22 = KnockPolicy.searchPairs(KnockPolicy.searchHosts("10.0.1.30", 22, null, emptySet()))
        // Not a whole /22, nor even its first port: what it reaches is the hosts nearest the TV.
        assertTrue(slash22.size > reach)
        assertTrue(slash22.count { it.second == 47_670 } > reach)
        val reached = slash22.take(reach)
        assertTrue(reached.all { it.second == 47_670 })
        val distance = { host: String -> kotlin.math.abs(host.split('.').let { it[2].toInt() * 256 + it[3].toInt() } - (1 * 256 + 30)) }
        val farthestReached = reached.maxOf { distance(it.first) }
        val nearestMissed = slash22.drop(reach).filter { it.second == 47_670 }.minOf { distance(it.first) }
        assertTrue(farthestReached <= nearestMissed)
    }

    @Test
    fun onlyAPhoneWithNoStoredHostIsSearchOnly() {
        val other = "VVVVVVVVVVVVVVVVVVVVVQ"
        val third = "WWWWWWWWWWWWWWWWWWWWWw"
        val book = mapOf(keyId to KnockAddress("10.0.0.20", 47_670), other to KnockAddress(null, 47_670))
        assertEquals(listOf(other, third), KnockPolicy.searchOnlyTargets(setOf(keyId, other, third), book, emptySet()))
        assertEquals(listOf(third), KnockPolicy.searchOnlyTargets(setOf(keyId, other, third), book, setOf(other)))
        // A host with no port never had a doorbell: it is neither dialled nor searched for.
        assertTrue(KnockPolicy.searchOnlyTargets(setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", null)), emptySet()).isEmpty())
    }

    // --- Patience, the tail and the reason --------------------------------------------------

    @Test
    fun theScreenIsPatientOnlyWhileKnocksAreToComeAndForThirtyFiveSeconds() {
        assertTrue(KnockPolicy.patient(true, 0, KnockPolicy.PATIENCE_MS - 1))
        assertFalse(KnockPolicy.patient(true, 0, KnockPolicy.PATIENCE_MS))
        // Past it, still patient until a second round of the series has ended.
        assertTrue(KnockPolicy.patient(true, 0, KnockPolicy.PATIENCE_MS, roundsDone = 1))
        assertFalse(KnockPolicy.patient(true, 0, KnockPolicy.PATIENCE_MS, roundsDone = 2))
        assertFalse(KnockPolicy.patient(false, 0, KnockPolicy.PATIENCE_MS, roundsDone = 0))
        assertFalse(KnockPolicy.patient(false, 0, 1))
        assertFalse(KnockPolicy.patient(true, null, 1))
        assertEquals(DoorbellFace.WAKING, KnockPolicy.face(0, false, false, false, true, hinted = true, patient = true))
        assertEquals(DoorbellFace.WAKING, KnockPolicy.face(0, true, true, false, true, hinted = false, patient = true))
        assertEquals(DoorbellFace.UNANSWERED, KnockPolicy.face(0, false, false, false, true, hinted = true, patient = false))
        // Patience never makes a quiet screen speak.
        assertEquals(DoorbellFace.QUIET, KnockPolicy.face(0, false, false, false, true, hinted = false, patient = true))
        assertEquals(30_000L, KnockPolicy.CONNECTING_GRACE_MS)
    }

    @Test
    fun theTailKnocksEveryTwoMinutesForHalfAnHourFromTheSeriesStart() {
        assertEquals(KnockPolicy.TAIL_GAP_MS, KnockPolicy.tailWaitMs(0, 0))
        assertEquals(KnockPolicy.TAIL_GAP_MS, KnockPolicy.tailWaitMs(0, KnockPolicy.TAIL_SPAN_MS - KnockPolicy.TAIL_GAP_MS))
        assertNull(KnockPolicy.tailWaitMs(0, KnockPolicy.TAIL_SPAN_MS - KnockPolicy.TAIL_GAP_MS + 1))
        assertNull(KnockPolicy.tailWaitMs(null, 0))
        // Far past the phone's own gate and its six a minute.
        assertTrue(KnockPolicy.TAIL_GAP_MS >= 60_000L)
    }

    @Test
    fun theReasonNamesTheOneThingToFix() {
        assertEquals(KnockReason.NOT_RUNNING, KnockPolicy.reason(listOf(KnockDetail.REFUSED), searchedNothing = true, proofRefusals = 0))
        assertEquals(KnockReason.NOT_RUNNING, KnockPolicy.reason(listOf(KnockDetail.TIMEOUT, KnockDetail.REFUSED), false, 0))
        assertEquals(KnockReason.NOT_FOUND, KnockPolicy.reason(listOf(KnockDetail.TIMEOUT, KnockDetail.NO_ROUTE), true, 0))
        assertEquals(KnockReason.NOT_FOUND, KnockPolicy.reason(emptyList(), searchedNothing = true, proofRefusals = 0))
        assertEquals(KnockReason.GENERIC, KnockPolicy.reason(emptyList(), searchedNothing = false, proofRefusals = 0))
        // A listener that was there and would not greet, or a proof refused once, says nothing specific.
        assertEquals(KnockReason.GENERIC, KnockPolicy.reason(listOf(KnockDetail.REFUSED, KnockDetail.HELLO_TIMEOUT), true, 0))
        assertEquals(KnockReason.GENERIC, KnockPolicy.reason(listOf(KnockDetail.PROOF_CLOSED), true, 1))
        assertEquals(KnockReason.REFUSED, KnockPolicy.reason(listOf(KnockDetail.PROOF_CLOSED), true, 2))
        assertEquals(KnockReason.GENERIC, KnockPolicy.reason(listOf(KnockDetail.PROOF_CLOSED_LATE), true, 0))
    }

    @Test
    fun aCloseIsAProofTurnedAwayOnlyIfItCameSoonAfterBothTheProofAndTheConnect() {
        assertTrue(KnockPolicy.proofTurnedAway(0, 0))
        assertTrue(KnockPolicy.proofTurnedAway(999, 1_799))
        assertFalse(KnockPolicy.proofTurnedAway(1_000, 1_000))
        // An older phone's own 2-s drop, with a slow hello, lands soon after the proof.
        assertFalse(KnockPolicy.proofTurnedAway(400, 1_800))
        assertFalse(KnockPolicy.proofTurnedAway(400, 2_000))
    }

    @Test
    fun aLinkAPingCheckFoundDeadKeepsWhenThePhoneWasLastHeard() {
        // A TV that stayed awake through standby: its clocks agree, and only the check tells.
        val awake = KnockTimes { 90_000L }
        awake.onHeard(keyId, 0)
        awake.onLinkEnded(keyId, 90_000, peerClosed = false, unanswered = true)
        assertEquals(0L, awake.heardAt(keyId))
        // A close from the phone during the check is the phone heard.
        awake.onLinkEnded(keyId, 95_000, peerClosed = true, unanswered = true)
        assertEquals(95_000L, awake.heardAt(keyId))
        // With nothing known before, the end is all there is.
        val fresh = KnockTimes()
        fresh.onLinkEnded(keyId, 7, peerClosed = false, unanswered = true)
        assertEquals(7L, fresh.heardAt(keyId))
    }

    @Test
    fun aPhoneWaitedOnPastItsOwnDeadlineIsNotSilence() {
        // The new phone's deadline is 3.5 s from accepting; its hello and reply each get that long and more.
        assertTrue(KnockPolicy.HELLO_TIMEOUT_MS >= 2_500L)
        assertTrue(KnockPolicy.OK_TIMEOUT_MS >= 3_500L)
        // Still one start round per phone gate.
        assertEquals(6_000L, KnockPolicy.START_GAP_MS)
        assertEquals(6_000L, KnockPolicy.ADMISSION_GAP_MS)
    }

    @Test
    fun aCloseThatCameLateIsNeverAPairingThePhoneDropped() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), againGapsMs = listOf(10_000L, 20_000L)) { _, _ ->
            KnockResult(KnockOutcome.SILENT, KnockDetail.PROOF_CLOSED_LATE)
        }
        lan.start()
        advanceUntilIdle()
        assertEquals(3, lan.lines("knock_round").size)
        assertEquals(DoorbellFace.UNANSWERED, lan.doorbell.face.value)
        assertEquals(KnockReason.GENERIC, lan.doorbell.unansweredReason.value)
    }

    @Test
    fun theEndOfALinkIsWhenThePhoneWasLastHeardUnlessTheTvSleptThrough() {
        var elapsed = 0L
        var up = 0L
        val times = KnockTimes { up }
        times.onHeard(keyId, elapsed)
        // Awake for 100 s on an idle link the phone's Ktor kept alive with pongs: its end is the mark.
        elapsed += 100_000
        up += 100_000
        times.onLinkEnded(keyId, elapsed, peerClosed = false)
        assertEquals(100_000L, times.heardAt(keyId))
        // Asleep for 90 s of the next 100: a link found gone on waking was not heard to its end.
        elapsed += 100_000
        up += 10_000
        times.onLinkEnded(keyId, elapsed, peerClosed = false)
        assertEquals(100_000L, times.heardAt(keyId))
        // A close the phone sent is the phone heard, asleep before it or not.
        elapsed += 100_000
        times.onLinkEnded(keyId, elapsed, peerClosed = true)
        assertEquals(300_000L, times.heardAt(keyId))
        // Nothing known before: the end is all there is.
        times.onLinkEnded("VVVVVVVVVVVVVVVVVVVVVQ", 7, peerClosed = false)
        assertEquals(7L, times.heardAt("VVVVVVVVVVVVVVVVVVVVVQ"))
        // With no uptime clock sleep cannot be told, and the end counts.
        val blind = KnockTimes()
        blind.onHeard(keyId, 0)
        blind.onLinkEnded(keyId, 50_000, peerClosed = false)
        assertEquals(50_000L, blind.heardAt(keyId))
    }

    @Test
    fun aRoundThatReachedAListenerIsNotTailed() = runTest {
        val lan = Lan(
            this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)),
            againGapsMs = listOf(10_000L), tailGapMs = KnockPolicy.TAIL_GAP_MS,
        ) { _, _ -> KnockResult(KnockOutcome.SILENT, KnockDetail.PROOF_TIMEOUT) }
        lan.start()
        advanceUntilIdle()
        assertEquals(listOf("start", "again"), lan.lines("knock_round").map { Regex("trigger=(\\w+)").find(it)!!.groupValues[1] })
    }

    @Test
    fun theTailSearchesAtMostEverySixMinutes() = runTest {
        val lan = Lan(
            this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)),
            againGapsMs = listOf(10_000L), tailGapMs = KnockPolicy.TAIL_GAP_MS,
        ) { _, _ -> refused }
        val searchedAt = mutableListOf<Long>()
        var last: Long? = null
        lan.start()
        while (true) {
            advanceTimeBy(1_000)
            runCurrent()
            val now = lan.times.searchedAt(keyId)
            if (now != last && now != null) searchedAt += now
            last = now
            if (testScheduler.currentTime > KnockPolicy.TAIL_SPAN_MS + 60_000L) break
        }
        assertTrue(lan.lines("knock_round").count { it.contains("trigger=tail") } >= 10)
        assertTrue("searches at $searchedAt", searchedAt.size in 4..6)
        // The start's search, then tail ones no closer than six minutes apart.
        searchedAt.zipWithNext().drop(1).forEach { (a, b) -> assertTrue("$a -> $b", b - a >= KnockPolicy.SEARCH_TAIL_GAP_MS) }
        assertTrue(lan.lines("knock_search").drop(1).all { it.contains("kind=tail") })
    }

    @Test
    fun aKnockMadeAgainThatFoundNoNetworkIsOwedAgainAsOneMadeAgain() = runTest {
        var network = true
        val lan = Lan(
            this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)),
            againGapsMs = listOf(10_000L, 20_000L), prefix = 30,
        ) { _, _ -> if (network) refused else KnockResult(KnockOutcome.NO_LAN, KnockDetail.TV_NETWORK) }
        lan.start()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, lan.lines("knock_round").size)
        network = false
        advanceTimeBy(10_000)
        runCurrent()
        val face = lan.doorbell.face.value
        network = true
        advanceUntilIdle()
        val triggers = lan.lines("knock_round").map { Regex("trigger=(\\w+)").find(it)!!.groupValues[1] }
        assertEquals(listOf("start", "again", "again", "again"), triggers)
        assertTrue(lan.lines("knock_round")[1].contains("outcome=no_lan"))
        // The screen held steady through it, and the series was not begun over: it still ran out.
        assertEquals(DoorbellFace.WAKING, face)
        assertEquals(DoorbellFace.UNANSWERED, lan.doorbell.face.value)
    }

    @Test
    fun aRepairCountsFromWhenThePhoneWasLastHeard() {
        assertTrue(KnockPolicy.mayRepair(null, 0))
        assertFalse(KnockPolicy.mayRepair(10_000, 10_000 + KnockPolicy.REPAIR_QUIET_MS - 1))
        assertTrue(KnockPolicy.mayRepair(10_000, 10_000 + KnockPolicy.REPAIR_QUIET_MS))
        val times = KnockTimes()
        assertNull(times.heardAt(keyId))
        times.onHeard(keyId, 5)
        assertEquals(5L, times.heardAt(keyId))
    }

    @Test
    fun aFoundHostIsForgottenOnceTheBookProvesAnother() {
        val times = KnockTimes()
        times.onFound(keyId, KnockAddress("10.0.0.57", 47_670), proven = 3)
        assertEquals(KnockAddress("10.0.0.57", 47_670), times.foundAt(keyId, 3))
        assertNull(times.foundAt(keyId, 4))
        assertNull(times.foundAt(keyId, 3))
    }

    // --- What a failed connect says ---------------------------------------------------------

    @Test
    fun connectFailuresAreReadFromTheirErrno() {
        assertEquals(KnockDetail.TIMEOUT, KnockErrors.ofConnect(SocketTimeoutException("failed to connect after 2500ms")))
        assertEquals(KnockDetail.REFUSED, KnockErrors.ofConnect(ConnectException("isConnected failed: ECONNREFUSED (Connection refused)")))
        assertEquals(KnockDetail.NO_ROUTE, KnockErrors.ofConnect(NoRouteToHostException("Host unreachable")))
        assertEquals(KnockDetail.NO_ROUTE, KnockErrors.ofConnect(ConnectException("isConnected failed: EHOSTUNREACH (No route to host)")))
        // The TV's own network: Android throws EADDRNOTAVAIL as a no-route exception.
        assertEquals(KnockDetail.TV_NETWORK, KnockErrors.ofConnect(NoRouteToHostException("Address not available")))
        assertEquals(KnockDetail.TV_NETWORK, KnockErrors.ofConnect(ConnectException("connect failed: ENETUNREACH (Network is unreachable)")))
        assertEquals(KnockDetail.TV_NETWORK, KnockErrors.ofConnect(java.net.BindException("bind failed")))
        assertEquals(KnockDetail.TV_NETWORK, KnockErrors.ofConnect(java.io.IOException("x", ConnectException("ENETUNREACH"))))
        assertEquals(KnockDetail.CONNECT_FAILED, KnockErrors.ofConnect(java.io.IOException("something else")))
        assertEquals(KnockOutcome.NO_LAN, KnockErrors.outcomeOf(KnockDetail.TV_NETWORK))
        assertEquals(KnockOutcome.UNREACHABLE, KnockErrors.outcomeOf(KnockDetail.REFUSED))
    }

    @Test
    fun aClosedPortIsRefusedAndAnAddressTheTvDoesNotHoldIsNoLan() = runBlocking {
        val loopback = InetAddress.getLoopbackAddress().hostAddress!!
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val refused = SocketKnockTransport().knockDetailed(loopback, closedPort, loopback, tvId, keyId, key, 2_500, {}) { true }
        assertEquals(KnockResult(KnockOutcome.UNREACHABLE, KnockDetail.REFUSED), refused)
        // 192.0.2.0/24 is documentation space: no machine holds it, so the bind fails as after standby.
        val unbound = SocketKnockTransport().knockDetailed(loopback, closedPort, "192.0.2.1", tvId, keyId, key, 2_500, {}) { true }
        assertEquals(KnockResult(KnockOutcome.NO_LAN, KnockDetail.TV_NETWORK), unbound)
    }

    @Test
    fun aListenerThatClosesOnTheProofIsToldApartFromOneThatSaysNothing() = runBlocking {
        val loopback = InetAddress.getLoopbackAddress()
        // A close at once turns the proof away; one a second and more later is a deadline or a fault.
        listOf(
            Triple(0L, 0L, KnockDetail.PROOF_CLOSED), Triple(0L, 1_500L, KnockDetail.PROOF_CLOSED_LATE),
            Triple(0L, 3_800L, KnockDetail.PROOF_TIMEOUT),
            // An older phone dropping the knock 2 s after accepting it, its hello slow.
            Triple(1_900L, 0L, KnockDetail.PROOF_CLOSED_LATE),
        ).forEach { (helloAfterMs, holdMs, expected) ->
            ServerSocket(0, 1, loopback).use { server ->
                val phone = kotlin.concurrent.thread {
                    server.accept().use { s ->
                        Thread.sleep(helloAfterMs)
                        s.getOutputStream().write("{\"t\":\"knockHello\",\"v\":1,\"phoneNonce\":\"$phoneNonce\"}\n".toByteArray())
                        BufferedReader(InputStreamReader(s.getInputStream())).readLine()
                        Thread.sleep(holdMs)
                    }
                }
                val result = SocketKnockTransport().knockDetailed(
                    loopback.hostAddress!!, server.localPort, loopback.hostAddress!!, tvId, keyId, key, 2_500, {},
                ) { true }
                phone.join()
                assertEquals(KnockResult(KnockOutcome.SILENT, expected), result)
            }
        }
    }

    @Test
    fun aListenerThatNeverGreetsIsAHelloTimeoutAndOneThatHangsUpIsClosed() = runBlocking {
        val loopback = InetAddress.getLoopbackAddress()
        listOf(2_800L to KnockDetail.HELLO_TIMEOUT, 0L to KnockDetail.HELLO_CLOSED).forEach { (holdMs, expected) ->
            ServerSocket(0, 1, loopback).use { server ->
                val phone = kotlin.concurrent.thread { server.accept().use { Thread.sleep(holdMs) } }
                val result = SocketKnockTransport().knockDetailed(
                    loopback.hostAddress!!, server.localPort, loopback.hostAddress!!, tvId, keyId, key, 2_500, {},
                ) { true }
                phone.join()
                assertEquals(KnockResult(KnockOutcome.NO_HELLO, expected), result)
            }
        }
    }

    // --- The doorbell, end to end on virtual time -------------------------------------------

    /** A LAN of fake hosts: [reply] gives what (host, port) does; null is a host that never answers. */
    private class Lan(
        val test: TestScope,
        var paired: Set<String>,
        stored: Map<String, KnockAddress>,
        val againGapsMs: List<Long> = emptyList(),
        val tailGapMs: Long? = null,
        var prefix: Int? = 24,
        /** How much of the elapsed time so far the TV spent asleep: uptime lags it by this. */
        var sleptMs: Long = 0,
        var reply: (host: String, port: Int) -> KnockResult?,
    ) {
        val times = KnockTimes { test.testScheduler.currentTime - sleptMs }
        val attempts = mutableListOf<Triple<Long, String, Int>>()
        val all = mutableListOf<String>()
        var linked: Set<String> = emptySet()
        val book = KnockAddressBook(
            object : KnockAddressStorage {
                val values = HashMap<String, String>()
                override fun loadAll(): Map<String, String> = HashMap(values)
                override fun save(keyId: String, encoded: String) { values[keyId] = encoded }
                override fun remove(keyId: String) { values.remove(keyId) }
                override fun clear() = values.clear()
            },
        ).apply {
            stored.forEach { (id, address) ->
                address.host?.let { recordPeer(id, it) { true } }
                address.port?.let { recordPort(id, it) { true } }
            }
        }
        val doorbell = TvDoorbell(
            book = book,
            pairedKeyIds = { paired },
            linkedKeyIds = { linked },
            keyFor = { "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8" },
            tvId = { "EREREREREREREREREREREQ" },
            localHost = { "10.0.0.30" },
            transport = object : KnockTransport {
                override suspend fun knock(
                    host: String, port: Int, localHost: String, tvId: String, keyId: String, key: String,
                    connectTimeoutMs: Int, connected: () -> Unit, mayProve: () -> Boolean,
                ): KnockOutcome = error("the doorbell asks for details")

                override suspend fun knockDetailed(
                    host: String, port: Int, localHost: String, tvId: String, keyId: String, key: String,
                    connectTimeoutMs: Int, connected: () -> Unit, mayProve: () -> Boolean,
                ): KnockResult {
                    attempts += Triple(test.testScheduler.currentTime, host, port)
                    val result = reply(host, port) ?: run {
                        delay(connectTimeoutMs.toLong())
                        return KnockResult(KnockOutcome.UNREACHABLE, KnockDetail.TIMEOUT)
                    }
                    if (result.outcome == KnockOutcome.UNREACHABLE || result.outcome == KnockOutcome.NO_LAN) return result
                    connected()
                    delay(100)
                    return if (!mayProve()) KnockResult(KnockOutcome.NOT_STARTED) else result
                }
            },
            clock = { test.testScheduler.currentTime },
            scope = test,
            work = StandardTestDispatcher(test.testScheduler),
            times = times,
            journal = { event, fields -> all += (listOf(event) + fields.map { (k, v) -> "$k=$v" }).joinToString(" ") },
            againGapsMs = againGapsMs,
            lostBudget = 0,
            lanPrefix = { prefix },
            tailGapMs = tailGapMs,
        )

        fun start() {
            doorbell.onStarted()
            doorbell.onServer(bound = true, rebound = true)
        }

        fun lines(event: String) = all.filter { it.startsWith("$event ") }
    }

    private val refused = KnockResult(KnockOutcome.UNREACHABLE, KnockDetail.REFUSED)
    private val answered = KnockResult(KnockOutcome.ANSWERED)

    @Test
    fun aPhoneThatMovedIsFoundOnTheLanAndKnockedThereButNotStored() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670))) { host, port ->
            when {
                host == "10.0.0.57" && port == 47_670 -> answered
                else -> refused
            }
        }
        lan.start()
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(DoorbellFace.WAKING, lan.doorbell.face.value)
        val search = lan.lines("knock_search").single()
        assertTrue(search, search.contains("found=true host_changed=true"))
        val round = lan.lines("knock_round").single()
        assertTrue(round, round.startsWith("knock_round trigger=start phones=1 outcome=answered sweep=missed "))
        assertTrue(round, round.contains("stored=true host_changed=true search=found detail=refused"))
        // Never written to the book: only an authenticated socket proves a host.
        assertEquals("10.0.0.20", lan.book.snapshot()[keyId]?.host)
        assertEquals(KnockAddress("10.0.0.57", 47_670), lan.times.foundAt(keyId, lan.book.snapshot()[keyId]!!.proven))

        // The next round knocks the stored, proven host first and the found one only after it.
        lan.attempts.clear()
        advanceTimeBy(KnockPolicy.KEY_GAP_MS)
        lan.doorbell.onIdleKey()
        advanceTimeBy(10_000)
        runCurrent()
        val order = lan.attempts.map { it.second }
        assertEquals("10.0.0.20", order.first())
        assertEquals("10.0.0.57", order.last())
        assertFalse(order.dropLast(1).contains("10.0.0.57"))
        val keyRound = lan.lines("knock_round").last()
        assertTrue(keyRound, keyRound.contains("outcome=answered"))
        assertTrue(keyRound, keyRound.contains("stored=true host_changed=true"))
        // No search: the found host answered.
        assertEquals(1, lan.lines("knock_search").size)
    }

    @Test
    fun aFoundHostIsForgottenWhenItsPhoneAuthenticatesOrWhenItNeverLinks() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 24) { host, port ->
            if (host == "10.0.0.57" && port == 47_670) answered else refused
        }
        lan.start()
        advanceTimeBy(20_000)
        runCurrent()
        val proven = lan.book.snapshot()[keyId]!!.proven
        assertEquals(KnockAddress("10.0.0.57", 47_670), lan.times.foundAt(keyId, proven))
        lan.doorbell.onControlLinked(keyId)
        assertNull(lan.times.foundAt(keyId, proven))

        // Found again by a later start, and this time the phone never connects.
        lan.doorbell.onStopped()
        advanceTimeBy(KnockPolicy.SEARCH_GAP_MS)
        lan.start()
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(KnockAddress("10.0.0.57", 47_670), lan.times.foundAt(keyId, proven))
        advanceTimeBy(KnockPolicy.CONNECTING_GRACE_MS)
        runCurrent()
        assertEquals(1, lan.lines("knock_grace_over").size)
        assertNull(lan.times.foundAt(keyId, proven))
    }

    @Test
    fun aSearchedHostThatAsksIsAFindAndHoldsRoundsOffOnlyForTheAskWindow() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 24) { host, _ ->
            if (host == "10.0.0.21") KnockResult(KnockOutcome.ASKED) else refused
        }
        lan.start()
        advanceTimeBy(20_000)
        runCurrent()
        val search = lan.lines("knock_search").single()
        assertTrue(search, search.contains("found=true host_changed=true"))
        // The search stopped at the reply.
        val askedAt = lan.attempts.first { it.second == "10.0.0.21" }.first
        assertTrue(lan.attempts.all { it.first <= askedAt + 100 })
        assertTrue(lan.lines("knock_round").single().contains("outcome=asked"))
        assertEquals(DoorbellFace.ASKING, lan.doorbell.face.value)
        assertEquals(KnockAddress("10.0.0.21", 47_670), lan.times.foundAt(keyId, lan.book.snapshot()[keyId]!!.proven))
        // The phone shows its prompt: no hint at 35 s, and nothing knocked again meanwhile.
        advanceTimeBy(KnockPolicy.PATIENCE_MS)
        runCurrent()
        assertEquals(DoorbellFace.ASKING, lan.doorbell.face.value)
        assertTrue(lan.lines("knock_face").isEmpty())
        // A rebind waits out the window, and no longer.
        lan.doorbell.onServer(bound = true, rebound = true)
        runCurrent()
        assertEquals(1, lan.lines("knock_round").size)
        advanceTimeBy(KnockPolicy.ASK_WINDOW_MS - KnockPolicy.PATIENCE_MS)
        runCurrent()
        assertEquals(2, lan.lines("knock_round").size)
        assertTrue(lan.lines("knock_round").last().contains("trigger=rebind"))
        lan.doorbell.onStopped()
    }

    @Test
    fun aSearchedHostThatDeclinesEndsTheSearchQuietlyButNeverSwitchesTheStartsOff() = runTest {
        val lan = Lan(
            this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 24,
            againGapsMs = listOf(10_000L), tailGapMs = KnockPolicy.TAIL_GAP_MS,
        ) { host, _ -> if (host == "10.0.0.21") KnockResult(KnockOutcome.DECLINED) else refused }
        lan.start()
        advanceTimeBy(5 * 60_000L)
        runCurrent()
        val search = lan.lines("knock_search").single()
        assertTrue(search, search.contains("found=true"))
        // Heard: no hint, no knock made again, no tail, and the host is not remembered.
        assertEquals(1, lan.lines("knock_round").size)
        assertTrue(lan.lines("knock_round").single().contains("outcome=declined"))
        assertEquals(DoorbellFace.QUIET, lan.doorbell.face.value)
        assertTrue(lan.lines("knock_face").isEmpty())
        assertNull(lan.times.foundAt(keyId, lan.book.snapshot()[keyId]!!.proven))
        // Not the period's answer: a rebind still knocks.
        lan.doorbell.onServer(bound = true, rebound = true)
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(2, lan.lines("knock_round").size)
        assertTrue(lan.lines("knock_round").last().contains("trigger=rebind"))
        lan.doorbell.onStopped()
    }

    @Test
    fun aPhoneThatWakesDuringTheSearchIsStillFoundAtItsStoredAddress() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 24) { host, port ->
            if (host == "10.0.0.20" && port == 47_670 && testScheduler.currentTime >= 12_000) answered else null
        }
        lan.start()
        advanceTimeBy(25_000)
        runCurrent()
        val search = lan.lines("knock_search").single()
        assertTrue(search, search.contains("found=true host_changed=false"))
        assertTrue(lan.lines("knock_round").single().contains("outcome=answered"))
        // Knocked last, once nothing had connected to it this round.
        val storedInSearch = lan.attempts.filter { it.second == "10.0.0.20" && it.third == 47_670 }
        assertEquals(3, storedInSearch.size)
        assertTrue(storedInSearch.last().first >= 12_000)
        // Its own, proven address: nothing to remember as found.
        assertNull(lan.times.foundAt(keyId, lan.book.snapshot()[keyId]!!.proven))
        lan.doorbell.onStopped()
    }

    @Test
    fun aLaterPhoneOfTheRoundKnocksOnlyTheHostsThatGreetedItsFirstSearch() = runTest {
        val other = "VVVVVVVVVVVVVVVVVVVVVQ"
        val lan = Lan(
            this, setOf(keyId, other),
            linkedMapOf(other to KnockAddress("10.0.0.21", 47_670), keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 24,
        ) { host, port ->
            when {
                host == "10.0.0.40" && port != 47_670 -> refused
                // A listener that greets and turns the proof away.
                host == "10.0.0.40" -> KnockResult(KnockOutcome.SILENT, KnockDetail.PROOF_CLOSED)
                host == "10.0.0.20" || host == "10.0.0.21" -> refused
                else -> null
            }
        }
        lan.start()
        advanceUntilIdle()
        val searches = lan.lines("knock_search")
        assertEquals(2, searches.size)
        assertTrue(searches[0], searches[0].contains("greeted_only=false"))
        assertTrue(searches[1], searches[1].contains("hosts=1 tried=1 open=1"))
        assertTrue(searches[1], searches[1].contains("greeted_only=true"))
        // The greeted host was knocked again only past the phone's gate.
        val atForty = lan.attempts.filter { it.second == "10.0.0.40" }.map { it.first }
        assertTrue(atForty.toString(), atForty.size >= 2 && atForty.last() - atForty.first() >= KnockPolicy.ADMISSION_GAP_MS)
        assertEquals(1, lan.lines("knock_round").size)
    }

    @Test
    fun aSearchLeftUnfinishedIsNotCountedAsMade() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 24) { host, _ ->
            if (host == "10.0.0.20") refused else null
        }
        lan.start()
        advanceTimeBy(4_000)
        runCurrent()
        assertTrue(lan.attempts.any { it.second != "10.0.0.20" })
        assertNull(lan.times.searchedAt(keyId))
        lan.doorbell.onStopped()
        assertNull(lan.times.searchedAt(keyId))
        assertTrue(lan.lines("knock_search").isEmpty())
        // The next start searches again.
        advanceTimeBy(1_000)
        lan.start()
        advanceUntilIdle()
        assertEquals(1, lan.lines("knock_search").size)
        assertTrue(lan.times.searchedAt(keyId)!! > 5_000)
    }

    @Test
    fun aSlowFirstRoundStaysWakingUntilTheKnockMadeAgainHasEnded() = runTest {
        val lan = Lan(
            this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), againGapsMs = listOf(20_000L, 20_000L),
        ) { _, _ -> null }
        lan.start()
        advanceTimeBy(KnockPolicy.PATIENCE_MS + 1_000)
        runCurrent()
        // Past 35 s, the first round over, and the retry after it not yet back.
        assertEquals(1, lan.lines("knock_round").size)
        assertEquals(DoorbellFace.WAKING, lan.doorbell.face.value)
        assertTrue(lan.lines("knock_face").isEmpty())
        advanceTimeBy(25_000)
        runCurrent()
        assertEquals(2, lan.lines("knock_round").size)
        assertEquals(DoorbellFace.UNANSWERED, lan.doorbell.face.value)
        assertEquals(KnockReason.NOT_FOUND, lan.doorbell.unansweredReason.value)
        lan.doorbell.onStopped()
    }

    @Test
    fun aSearchStopsAtTheFirstAnswerAndSendsNoOtherProof() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670))) { host, _ ->
            when (host) {
                "10.0.0.21" -> answered
                // Another phone's listener: it greets, and the proof is not its own.
                "10.0.0.22", "10.0.0.19" -> KnockResult(KnockOutcome.SILENT, KnockDetail.PROOF_CLOSED)
                "10.0.0.20" -> refused
                else -> null
            }
        }
        lan.start()
        advanceUntilIdle()
        assertTrue(lan.lines("knock_search").single().contains("found=true"))
        assertTrue(lan.lines("knock_round").single().contains("outcome=answered"))
        // Nothing was dialled once the answer was in, and a proof another phone refused is no reason.
        val answeredAt = lan.attempts.single { it.second == "10.0.0.21" }.first
        assertTrue(lan.attempts.all { it.first <= answeredAt + 100 })
        assertTrue(lan.attempts.size < 2 * 253)
    }

    @Test
    fun aSearchKeepsToItsBudgetAndIsNotRepeatedByAKnockMadeAgainWithinTwoMinutes() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), againGapsMs = listOf(10_000L)) { _, _ -> null }
        lan.start()
        advanceUntilIdle()
        val searches = lan.lines("knock_search")
        assertEquals(1, searches.size)
        val ms = Regex("ms=(\\d+)").find(searches.single())!!.groupValues[1].toLong()
        assertTrue("search took $ms ms", ms <= KnockPolicy.SEARCH_BUDGET_MS)
        assertTrue(searches.single().contains("found=false"))
        // With every host silent it still reached the whole /24 at the first port.
        val searched = lan.attempts.filter { it.second != "10.0.0.20" }
        assertTrue(searched.map { it.second to it.third }.containsAll(
            KnockPolicy.searchHosts("10.0.0.30", 24, "10.0.0.20", setOf("10.0.0.20")).map { it to 47_670 },
        ))
        // The knock made again 10 s later did not search.
        assertEquals(2, lan.lines("knock_round").size)
    }

    @Test
    fun aKeySearchesAtMostEveryThirtySeconds() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 30) { _, _ -> refused }
        lan.start()
        advanceUntilIdle()
        assertEquals(1, lan.lines("knock_search").size)
        val searchedAt = lan.times.searchedAt(keyId)!!
        // A key past its own gap but inside the search's 30 s knocks without searching.
        advanceTimeBy(searchedAt + KnockPolicy.KEY_GAP_MS - testScheduler.currentTime)
        lan.doorbell.onIdleKey()
        advanceUntilIdle()
        assertEquals(2, lan.lines("knock_round").size)
        assertEquals(1, lan.lines("knock_search").size)
        advanceTimeBy(searchedAt + KnockPolicy.SEARCH_KEY_GAP_MS - testScheduler.currentTime)
        lan.doorbell.onIdleKey()
        advanceUntilIdle()
        assertEquals(2, lan.lines("knock_search").size)
        assertTrue(lan.lines("knock_search").last().contains("kind=key"))
    }

    @Test
    fun aSearchSkipsAHostTheTvConnectedToMomentsAgo() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 29) { _, _ -> refused }
        lan.times.onConnected("10.0.0.27", 0)
        lan.start()
        advanceUntilIdle()
        val hosts = lan.attempts.map { it.second }.toSet()
        assertFalse("10.0.0.27" in hosts)
        assertTrue("10.0.0.26" in hosts)
    }

    @Test
    fun aListenerAtTheStoredAddressThatNeverGreetsIsNotSearchedPast() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670))) { _, _ ->
            KnockResult(KnockOutcome.NO_HELLO, KnockDetail.HELLO_TIMEOUT)
        }
        lan.start()
        advanceUntilIdle()
        assertTrue(lan.lines("knock_search").isEmpty())
        assertTrue(lan.attempts.all { it.second == "10.0.0.20" })
    }

    @Test
    fun aPhoneWithNoStoredHostIsSearchedFor() = runTest {
        val lan = Lan(this, setOf(keyId), emptyMap()) { host, port -> if (host == "10.0.0.88" && port == 47_670) answered else refused }
        lan.start()
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(lan.lines("knock_search").single().contains("found=true host_changed=true"))
        assertTrue(lan.lines("knock_round").single().contains("outcome=answered"))
        assertTrue(lan.lines("knock_round").single().contains("stored=false"))
    }

    @Test
    fun aSearchOnlyPhoneIsNotKnockedUntilItsSearchIsDue() = runTest {
        val lan = Lan(this, setOf(keyId), emptyMap()) { _, _ -> refused }
        lan.start()
        advanceUntilIdle()
        // Searched once; the rounds of the next two minutes have nobody to knock.
        assertEquals(1, lan.lines("knock_search").size)
        lan.doorbell.onStopped()
        lan.attempts.clear()
        advanceTimeBy(10_000)
        lan.start()
        advanceUntilIdle()
        assertTrue(lan.attempts.isEmpty())
    }

    @Test
    fun aPhoneNeverProvenHereIsSearchedOncePerStartedPeriodAndNeverByAKnockMadeAgain() = runTest {
        val lan = Lan(this, setOf(keyId), emptyMap(), againGapsMs = listOf(10_000L, 20_000L), tailGapMs = KnockPolicy.TAIL_GAP_MS) { _, _ ->
            refused
        }
        lan.start()
        advanceTimeBy(KnockPolicy.SEARCH_GAP_MS + 1_000)
        runCurrent()
        // Nothing made again knocks it: it has no address but the search's.
        assertEquals(1, lan.lines("knock_search").size)
        assertEquals(1, lan.lines("knock_round").size)
        // A key past every gap in the same period does not search for it again.
        lan.doorbell.onIdleKey()
        advanceUntilIdle()
        assertEquals(1, lan.lines("knock_search").size)
        // A new period may.
        lan.doorbell.onStopped()
        lan.start()
        advanceUntilIdle()
        assertEquals(2, lan.lines("knock_search").size)
    }

    @Test
    fun theReasonComesFromTheMostRecentlyProvenPhoneNotOneNeverProvenHere() = runTest {
        val other = "VVVVVVVVVVVVVVVVVVVVVQ"
        val older = "WWWWWWWWWWWWWWWWWWWWWw"
        // keyId proven last (silent everywhere), older proven before it (refuses), other never proven.
        val lan = Lan(
            this, setOf(keyId, older, other),
            linkedMapOf(older to KnockAddress("10.0.0.21", 47_670), keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 30,
        ) { host, _ -> if (host == "10.0.0.21") refused else null }
        lan.start()
        advanceUntilIdle()
        assertTrue(lan.book.snapshot()[keyId]!!.proven > lan.book.snapshot()[older]!!.proven)
        assertEquals(DoorbellFace.UNANSWERED, lan.doorbell.face.value)
        assertEquals(KnockReason.NOT_FOUND, lan.doorbell.unansweredReason.value)
    }

    @Test
    fun theScreenStaysWakingWhileTheSeriesIsYoungThenSaysFlickIsNotRunning() = runTest {
        val lan = Lan(
            this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), againGapsMs = KnockPolicy.AGAIN_GAPS_MS,
        ) { _, _ -> refused }
        lan.start()
        advanceTimeBy(KnockPolicy.PATIENCE_MS - 1)
        runCurrent()
        assertEquals(DoorbellFace.WAKING, lan.doorbell.face.value)
        assertTrue(lan.lines("knock_round").size >= 2)
        assertTrue(lan.lines("knock_face").isEmpty())
        advanceTimeBy(2)
        runCurrent()
        assertEquals(DoorbellFace.UNANSWERED, lan.doorbell.face.value)
        assertEquals(KnockReason.NOT_RUNNING, lan.doorbell.unansweredReason.value)
        assertEquals(listOf("knock_face face=unanswered reason=not_running"), lan.lines("knock_face"))
    }

    @Test
    fun onlySilenceAndNothingFoundIsNotFound() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670))) { _, _ -> null }
        lan.start()
        advanceUntilIdle()
        assertEquals(DoorbellFace.UNANSWERED, lan.doorbell.face.value)
        assertEquals(KnockReason.NOT_FOUND, lan.doorbell.unansweredReason.value)
    }

    @Test
    fun aProofTurnedAwayInTwoRoundsIsAPairingThePhoneNoLongerHolds() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), againGapsMs = listOf(10_000L)) { _, _ ->
            KnockResult(KnockOutcome.SILENT, KnockDetail.PROOF_CLOSED)
        }
        lan.start()
        advanceTimeBy(5_000)
        runCurrent()
        // One refusal can be the phone's own deadline: still patient, and no search after a listener spoke.
        assertEquals(DoorbellFace.WAKING, lan.doorbell.face.value)
        assertTrue(lan.lines("knock_search").isEmpty())
        advanceUntilIdle()
        assertEquals(DoorbellFace.UNANSWERED, lan.doorbell.face.value)
        assertEquals(KnockReason.REFUSED, lan.doorbell.unansweredReason.value)
    }

    @Test
    fun aPhoneThatAnsweredAndNeverConnectedIsNoLinkAfterThirtySeconds() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670))) { _, _ -> answered }
        lan.start()
        advanceTimeBy(100 + KnockPolicy.CONNECTING_GRACE_MS - 1)
        runCurrent()
        assertEquals(DoorbellFace.WAKING, lan.doorbell.face.value)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(DoorbellFace.UNANSWERED, lan.doorbell.face.value)
        assertEquals(KnockReason.NO_LINK, lan.doorbell.unansweredReason.value)
        assertEquals(1, lan.lines("knock_grace_over").size)
    }

    @Test
    fun anAuthenticatedControlSocketClearsTheScreenAtOnce() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), againGapsMs = listOf(10_000L)) { _, _ -> answered }
        lan.start()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(DoorbellFace.WAKING, lan.doorbell.face.value)
        lan.doorbell.onControlLinked(keyId)
        assertEquals(DoorbellFace.QUIET, lan.doorbell.face.value)
        assertEquals(1_000L, lan.times.heardAt(keyId))
        advanceUntilIdle()
        // Nothing knocked again, no grace ran out.
        assertEquals(1, lan.attempts.size)
        assertTrue(lan.lines("knock_grace_over").isEmpty())
        assertEquals(DoorbellFace.QUIET, lan.doorbell.face.value)
    }

    @Test
    fun afterTheGapsASlowQuietTailKnocksForHalfAnHour() = runTest {
        val lan = Lan(
            this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)),
            againGapsMs = listOf(10_000L), tailGapMs = KnockPolicy.TAIL_GAP_MS, prefix = 30,
        ) { _, _ -> refused }
        lan.start()
        advanceUntilIdle()
        val triggers = lan.lines("knock_round").map { Regex("trigger=(\\w+)").find(it)!!.groupValues[1] }
        assertEquals("start", triggers.first())
        assertEquals("again", triggers[1])
        val tails = triggers.count { it == "tail" }
        // Every 120 s up to 30 min from the series' start.
        assertTrue("tails=$tails", tails in 13..15)
        assertEquals(triggers.size, 2 + tails)
        assertTrue(testScheduler.currentTime <= KnockPolicy.TAIL_SPAN_MS + 60_000L)
    }

    @Test
    fun aTailStopsTheMomentAPhoneLinks() = runTest {
        val lan = Lan(
            this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)),
            againGapsMs = emptyList(), tailGapMs = KnockPolicy.TAIL_GAP_MS, prefix = 30,
        ) { _, _ -> refused }
        lan.start()
        advanceTimeBy(KnockPolicy.TAIL_GAP_MS * 2 + 30_000)
        runCurrent()
        val before = lan.lines("knock_round").size
        assertEquals(3, before)
        lan.linked = setOf(keyId)
        lan.doorbell.onLinkChanged(true, lost = false)
        assertEquals(DoorbellFace.QUIET, lan.doorbell.face.value)
        advanceUntilIdle()
        assertEquals(before, lan.lines("knock_round").size)
    }

    @Test
    fun aPhoneThatAnsweredAndNeverLinkedIsNotTailed() = runTest {
        val lan = Lan(
            this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)),
            againGapsMs = listOf(10_000L), tailGapMs = KnockPolicy.TAIL_GAP_MS,
        ) { _, _ -> answered }
        lan.start()
        advanceUntilIdle()
        assertEquals(listOf("start", "again"), lan.lines("knock_round").map { Regex("trigger=(\\w+)").find(it)!!.groupValues[1] })
    }

    @Test
    fun theTvsOwnNetworkAfterStandbyIsNotTheBatteryAndIsKnockedAgainSoon() = runTest {
        var network = false
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670))) { _, _ ->
            if (network) answered else KnockResult(KnockOutcome.NO_LAN, KnockDetail.TV_NETWORK)
        }
        lan.start()
        advanceTimeBy(3_000)
        runCurrent()
        // Still waking while the start is owed again: no blink to quiet and back.
        assertEquals(DoorbellFace.WAKING, lan.doorbell.face.value)
        assertTrue(lan.lines("knock_round").single().contains("outcome=no_lan"))
        assertTrue(lan.lines("knock_round").single().contains("detail=tv_network"))
        network = true
        // Owed again by itself after the start gap, with no key and no server pass.
        advanceTimeBy(KnockPolicy.START_GAP_MS)
        runCurrent()
        assertEquals(DoorbellFace.WAKING, lan.doorbell.face.value)
        assertTrue(lan.lines("knock_round").last().contains("outcome=answered"))
    }

    @Test
    fun aNetworkThatNeverWorksIsKnockedAgainOnlySoOften() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670))) { _, _ ->
            KnockResult(KnockOutcome.NO_LAN, KnockDetail.TV_NETWORK)
        }
        lan.start()
        advanceUntilIdle()
        assertEquals(1 + KnockPolicy.NO_LAN_ROUNDS, lan.lines("knock_round").size)
        assertEquals(listOf("knock_skip reason=no_lan"), lan.lines("knock_skip"))
        // Spent: the screen stops saying it is waking the phone.
        assertEquals(DoorbellFace.QUIET, lan.doorbell.face.value)
        // An address change owes it afresh.
        lan.doorbell.onServer(bound = true, rebound = true)
        advanceUntilIdle()
        assertEquals(2 + 2 * KnockPolicy.NO_LAN_ROUNDS, lan.lines("knock_round").size)
    }

    @Test
    fun aRepairTooSoonAfterThePhoneWasHeardIsJournaled() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), prefix = 30) { _, _ -> refused }
        lan.times.onHeard(keyId, 0)
        val repairing = TvDoorbell(
            book = lan.book, pairedKeyIds = { setOf(keyId) }, linkedKeyIds = { emptySet() }, keyFor = { key }, tvId = { tvId },
            localHost = { "10.0.0.30" },
            transport = object : KnockTransport {
                override suspend fun knock(
                    host: String, port: Int, localHost: String, tvId: String, keyId: String, key: String,
                    connectTimeoutMs: Int, connected: () -> Unit, mayProve: () -> Boolean,
                ): KnockOutcome = KnockOutcome.UNREACHABLE
            },
            clock = { testScheduler.currentTime }, scope = this, work = StandardTestDispatcher(testScheduler), times = lan.times,
            journal = { event, fields -> lan.all += (listOf(event) + fields.map { (k, v) -> "$k=$v" }).joinToString(" ") },
            againGapsMs = emptyList(), repair = { true }, tailGapMs = null,
        )
        advanceTimeBy(20_000)
        repairing.onStarted()
        repairing.onServer(bound = true, rebound = true)
        advanceUntilIdle()
        assertEquals(listOf("knock_repair skip=too_soon heard_s=21"), lan.lines("knock_repair"))
    }
}

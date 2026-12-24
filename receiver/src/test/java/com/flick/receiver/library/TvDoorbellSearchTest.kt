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
    fun aPhoneIsSearchedForAtMostOnceEveryTwoMinutesUnlessByKey() {
        assertTrue(KnockPolicy.searchDue(null, 0, byKey = false))
        assertFalse(KnockPolicy.searchDue(1_000, 1_000 + KnockPolicy.SEARCH_GAP_MS - 1, byKey = false))
        assertTrue(KnockPolicy.searchDue(1_000, 1_000 + KnockPolicy.SEARCH_GAP_MS, byKey = false))
        assertTrue(KnockPolicy.searchDue(1_000, 1_001, byKey = true))
        assertTrue(KnockPolicy.searchesAfter(null))
        assertTrue(KnockPolicy.searchesAfter(KnockOutcome.UNREACHABLE))
        assertTrue(KnockPolicy.searchesAfter(KnockOutcome.NO_HELLO))
        listOf(KnockOutcome.SILENT, KnockOutcome.ANSWERED, KnockOutcome.NO_LAN, KnockOutcome.NO_KEY).forEach {
            assertFalse(it.name, KnockPolicy.searchesAfter(it))
        }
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
        listOf(0L to KnockDetail.PROOF_CLOSED, 2_600L to KnockDetail.PROOF_TIMEOUT).forEach { (holdMs, expected) ->
            ServerSocket(0, 1, loopback).use { server ->
                val phone = kotlin.concurrent.thread {
                    server.accept().use { s ->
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
        listOf(1_800L to KnockDetail.HELLO_TIMEOUT, 0L to KnockDetail.HELLO_CLOSED).forEach { (holdMs, expected) ->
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
        paired: Set<String>,
        stored: Map<String, KnockAddress>,
        val againGapsMs: List<Long> = emptyList(),
        val tailGapMs: Long? = null,
        var prefix: Int? = 24,
        var reply: (host: String, port: Int) -> KnockResult?,
    ) {
        val times = KnockTimes()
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

        // The next round goes straight to the found host.
        lan.attempts.clear()
        advanceTimeBy(KnockPolicy.KEY_GAP_MS)
        lan.doorbell.onIdleKey()
        advanceTimeBy(500)
        runCurrent()
        assertEquals("10.0.0.57", lan.attempts.first().second)
        assertTrue(lan.lines("knock_round").last().contains("stored=false"))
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
    fun aSearchKeepsToItsBudgetAndIsNotRepeatedWithinTwoMinutesUnlessByKey() = runTest {
        val lan = Lan(this, setOf(keyId), mapOf(keyId to KnockAddress("10.0.0.20", 47_670)), againGapsMs = listOf(10_000L)) { _, _ -> null }
        lan.start()
        advanceUntilIdle()
        val searches = lan.lines("knock_search")
        assertEquals(1, searches.size)
        val ms = Regex("ms=(\\d+)").find(searches.single())!!.groupValues[1].toLong()
        assertTrue("search took $ms ms", ms <= KnockPolicy.SEARCH_BUDGET_MS)
        assertTrue(searches.single().contains("found=false"))
        // The knock made again 10 s later did not search.
        assertEquals(2, lan.lines("knock_round").size)
        // A key does.
        lan.doorbell.onIdleKey()
        advanceUntilIdle()
        assertEquals(2, lan.lines("knock_search").size)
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
        assertEquals(DoorbellFace.QUIET, lan.doorbell.face.value)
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

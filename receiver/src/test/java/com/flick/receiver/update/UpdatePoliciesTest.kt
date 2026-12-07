package com.flick.receiver.update

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePoliciesTest {

    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val tvId = "dHYtaWQtMDAwMDAwMDAwMA"
    private val keyId = "a2V5LWlkLTAwMDAwMDAwMA"
    private val clientNonce = "Y2xpZW50LW5vbmNlLTAwMA"
    private val serverNonce = "c2VydmVyLW5vbmNlLTAwMA"
    private val clientProof = "dZgT8hGb1xsalk3ZgL-3pkmMlVz3jvsRyzvVKK0bhI8"
    private val serverProof = "JT4draTByt5sTmISiBeXkzcd4-77cpyRzaPOHW6qqPo"
    private val wrongProof = "A".repeat(43)

    // --- Handshake ------------------------------------------------------------

    private fun machine(findKey: (String, String) -> String? = { t, k -> if (t == tvId && k == keyId) key else null }) =
        UpdateHandshake(tvId, "192.168.1.20", "192.168.1.30", 42421, findKey) { serverNonce }

    private val hello = UpdatePhoneFrame.Hello(tvId, keyId, clientNonce)

    @Test
    fun theFixtureHandshakeAuthenticatesWithTheServerProof() {
        val m = machine()
        val reply = m.onFrame(hello) as UpdateHandshake.Step.Reply
        assertEquals(
            UpdateFrames.challenge(tvId, keyId, clientNonce, serverNonce, "192.168.1.20", "192.168.1.30", 42421),
            reply.frame,
        )
        val step = m.onFrame(UpdatePhoneFrame.Proof(clientNonce, serverNonce, clientProof))
        assertEquals(UpdateHandshake.Step.Authenticated(keyId, UpdateFrames.ready(serverNonce, serverProof)), step)
    }

    @Test
    fun anUnknownPairingOrTvIsDenied() {
        assertEquals(UpdateHandshake.Step.Deny, machine { _, _ -> null }.onFrame(hello))
        assertEquals(UpdateHandshake.Step.Deny, machine().onFrame(UpdatePhoneFrame.Hello(keyId, keyId, clientNonce)))
    }

    @Test
    fun aWrongProofIsDeniedAndTheChallengeIsSpent() {
        val m = machine()
        m.onFrame(hello)
        assertEquals(UpdateHandshake.Step.Deny, m.onFrame(UpdatePhoneFrame.Proof(clientNonce, serverNonce, wrongProof)))
        // One proof per challenge: the right proof after a wrong one gets nowhere.
        assertEquals(UpdateHandshake.Step.Violation, m.onFrame(UpdatePhoneFrame.Proof(clientNonce, serverNonce, clientProof)))
    }

    @Test
    fun mismatchedEchoesAreDenied() {
        val m = machine()
        m.onFrame(hello)
        assertEquals(UpdateHandshake.Step.Deny, m.onFrame(UpdatePhoneFrame.Proof(serverNonce, serverNonce, clientProof)))
    }

    @Test
    fun aProofBeforeAHelloOrASecondHelloIsDenied() {
        assertEquals(UpdateHandshake.Step.Deny, machine().onFrame(UpdatePhoneFrame.Proof(clientNonce, serverNonce, clientProof)))
        val m = machine()
        m.onFrame(hello)
        assertEquals(UpdateHandshake.Step.Deny, m.onFrame(hello))
    }

    @Test
    fun theThirdUnknownFrameBeforeAuthenticationCloses() {
        val m = machine()
        assertEquals(UpdateHandshake.Step.Ignore, m.onFrame(UpdatePhoneFrame.Unknown("a")))
        assertEquals(UpdateHandshake.Step.Ignore, m.onFrame(UpdatePhoneFrame.Unknown("b")))
        assertEquals(UpdateHandshake.Step.Violation, m.onFrame(UpdatePhoneFrame.Unknown("c")))
    }

    @Test
    fun sessionFramesMalformedFramesAndTvFramesBeforeAuthenticationAreViolations() {
        val offer = UpdatePhoneFrame.Offer(UpdateOffer(2, "1.0.2", 1, "a".repeat(64)))
        for (frame in listOf(offer, UpdatePhoneFrame.Cancel, UpdatePhoneFrame.Malformed, UpdatePhoneFrame.OutOfPlace("updStatus"))) {
            assertEquals(frame.toString(), UpdateHandshake.Step.Violation, machine().onFrame(frame))
        }
    }

    @Test
    fun aDeniedMachineAcceptsNothingMore() {
        val m = machine { _, _ -> null }
        m.onFrame(hello)
        assertEquals(UpdateHandshake.Step.Violation, m.onFrame(UpdatePhoneFrame.Unknown("a")))
    }

    // --- Offer decision -------------------------------------------------------

    private class Facts(
        var busy: Boolean = false,
        var running: Long = 1240,
        var free: Long = 10L * 1024 * 1024 * 1024,
        var front: Boolean = true,
        var allowed: Boolean = true,
    ) : UpdateOfferFacts {
        val asked = mutableListOf<String>()
        var frontTimeout = -1L
        override suspend fun busy(): Boolean = busy.also { asked += "busy" }
        override fun runningVersionCode(): Long = running.also { asked += "version" }
        override fun freeCacheBytes(): Long = free.also { asked += "free" }
        override suspend fun bringToFront(timeoutMs: Long): Boolean = front.also {
            asked += "front"
            frontTimeout = timeoutMs
        }
        override fun installAllowed(): Boolean = allowed.also { asked += "allowed" }
    }

    private fun offer(versionCode: Long = 1244, size: Long = 13_631_488) = UpdateOffer(versionCode, "1.0.$versionCode", size, "a".repeat(64))

    private fun decide(offer: UpdateOffer, facts: Facts) = runBlocking { UpdateOfferPolicy.decide(offer, facts) }

    @Test
    fun aGoodOfferIsAcceptedAfterEveryCheckInOrder() {
        val facts = Facts()
        assertNull(decide(offer(), facts))
        assertEquals(listOf("busy", "version", "free", "front", "allowed"), facts.asked)
        assertEquals(5_000L, facts.frontTimeout)
    }

    @Test
    fun eachRefusalWinsOverEveryLaterOne() {
        // Everything wrong at once: the first check answers.
        val all = Facts(busy = true, running = 9999, free = 0, front = false, allowed = false)
        assertEquals(UpdateRefusal.BUSY, decide(offer(size = 0), all))
        assertEquals(listOf("busy"), all.asked)

        val notNewer = Facts(running = 9999, free = 0, front = false, allowed = false)
        assertEquals(UpdateRefusal.NOT_NEWER, decide(offer(size = 0), notNewer))

        val tooLarge = Facts(free = 0, front = false, allowed = false)
        assertEquals(UpdateRefusal.TOO_LARGE, decide(offer(size = 0), tooLarge))
        assertEquals(listOf("busy", "version"), tooLarge.asked)

        val storage = Facts(free = 0, front = false, allowed = false)
        assertEquals(UpdateRefusal.STORAGE, decide(offer(), storage))
        assertTrue("never brought forward for an offer already refused", "front" !in storage.asked)

        val notOpen = Facts(front = false, allowed = false)
        assertEquals(UpdateRefusal.NOT_OPEN, decide(offer(), notOpen))
        assertTrue("allowed" !in notOpen.asked)

        assertEquals(UpdateRefusal.INSTALL_BLOCKED, decide(offer(), Facts(allowed = false)))
    }

    @Test
    fun theVersionMustBeStrictlyNewer() {
        assertEquals(UpdateRefusal.NOT_NEWER, decide(offer(versionCode = 1240), Facts()))
        assertEquals(UpdateRefusal.NOT_NEWER, decide(offer(versionCode = 1), Facts()))
        assertNull(decide(offer(versionCode = 1241), Facts()))
    }

    @Test
    fun theSizeBoundsAreInclusive() {
        assertEquals(UpdateRefusal.TOO_LARGE, decide(offer(size = 0), Facts()))
        assertEquals(UpdateRefusal.TOO_LARGE, decide(offer(size = -5), Facts()))
        assertEquals(UpdateRefusal.TOO_LARGE, decide(offer(size = 268_435_457), Facts()))
        assertNull(decide(offer(size = 1), Facts()))
        assertNull(decide(offer(size = 268_435_456), Facts()))
    }

    @Test
    fun storageNeedsTheSizePlusSixtyFourMebibytes() {
        val size = 10_000_000L
        val needed = size + 64L * 1024 * 1024
        assertEquals(UpdateRefusal.STORAGE, decide(offer(size = size), Facts(free = needed - 1)))
        assertNull(decide(offer(size = size), Facts(free = needed)))
    }

    // --- Transfer accounting ----------------------------------------------------

    @Test
    fun exactlyTheOfferedSizeCompletes() {
        val t = UpdateTransfer(size = 20_000, startedAtMs = 0)
        assertEquals(UpdateTransfer.Verdict.MORE, t.onFrame(16_384, 10))
        assertEquals(UpdateTransfer.Verdict.COMPLETE, t.onFrame(3_616, 20))
        assertEquals(20_000L, t.received)
        // Nothing may follow the last byte.
        assertEquals(UpdateTransfer.Verdict.VIOLATION, t.onFrame(1, 30))
    }

    @Test
    fun aFrameCarryingPastTheSizeIsAViolation() {
        val t = UpdateTransfer(size = 100, startedAtMs = 0)
        assertEquals(UpdateTransfer.Verdict.MORE, t.onFrame(60, 1))
        assertEquals(UpdateTransfer.Verdict.VIOLATION, t.onFrame(41, 2))
        assertEquals(60L, t.received)
    }

    @Test
    fun framesMustCarryOneToSixteenKibibytes() {
        assertEquals(UpdateTransfer.Verdict.VIOLATION, UpdateTransfer(100_000, 0).onFrame(0, 1))
        assertEquals(UpdateTransfer.Verdict.VIOLATION, UpdateTransfer(100_000, 0).onFrame(16_385, 1))
        assertEquals(UpdateTransfer.Verdict.MORE, UpdateTransfer(100_000, 0).onFrame(16_384, 1))
        assertEquals(UpdateTransfer.Verdict.COMPLETE, UpdateTransfer(1, 0).onFrame(1, 1))
    }

    @Test
    fun aGapOverFifteenSecondsTimesOut() {
        val t = UpdateTransfer(size = 100, startedAtMs = 1_000)
        assertEquals(15_000L, t.waitBudgetMs(1_000))
        assertEquals(UpdateTransfer.Verdict.MORE, t.onFrame(10, 16_000))
        assertEquals(15_000L, t.waitBudgetMs(16_000))
        assertEquals(UpdateTransfer.Verdict.TIMEOUT, t.onFrame(10, 31_001))
    }

    @Test
    fun aFirstFrameMoreThanFifteenSecondsAfterAcceptTimesOut() {
        val t = UpdateTransfer(size = 100, startedAtMs = 0)
        assertTrue(t.expired(15_001))
        assertEquals(UpdateTransfer.Verdict.TIMEOUT, t.onFrame(10, 15_001))
    }

    @Test
    fun theWholeTransferHasOneHundredEightySeconds() {
        val t = UpdateTransfer(size = 1_000_000, startedAtMs = 0)
        var now = 0L
        while (now < 175_000) {
            now += 10_000
            assertEquals(UpdateTransfer.Verdict.MORE, t.onFrame(1, now))
        }
        // Frames keep coming every 10 s, but the total budget is nearly spent.
        assertEquals(180_000L - now, t.waitBudgetMs(now))
        assertEquals(UpdateTransfer.Verdict.TIMEOUT, t.onFrame(1, 180_001))
    }

    // --- Verification -------------------------------------------------------------

    private val ownCerts = setOf("c".repeat(64))
    private val running = RunningFacts("com.flick.receiver", 1240, ownCerts)
    private val goodOffer = UpdateOffer(1244, "1.0.1244", 100, "a".repeat(64))
    private val goodArchive = ArchiveFacts("com.flick.receiver", 1244, ownCerts)

    private fun verify(
        sha: String = goodOffer.sha256,
        archive: ArchiveFacts? = goodArchive,
        runningFacts: RunningFacts = running,
        onInspect: () -> Unit = {},
    ) = UpdateVerification.verify(goodOffer, sha, runningFacts) {
        onInspect()
        archive
    }

    @Test
    fun aGoodArchivePasses() {
        assertNull(verify())
    }

    @Test
    fun theHashIsCheckedBeforeAndroidParsesAnything() {
        var inspected = false
        assertEquals(UpdateFailure.HASH, verify(sha = "b".repeat(64), archive = null) { inspected = true })
        assertTrue(!inspected)
    }

    @Test
    fun verificationFailuresComeInContractOrder() {
        assertEquals(UpdateFailure.PARSE, verify(archive = null))
        assertEquals(UpdateFailure.PARSE, verify(archive = goodArchive.copy(certificateDigests = emptySet())))
        // Wrong package, wrong signer and wrong version at once: package answers.
        assertEquals(
            UpdateFailure.PACKAGE,
            verify(archive = ArchiveFacts("com.other", 1, setOf("d".repeat(64)))),
        )
        assertEquals(UpdateFailure.SIGNATURE, verify(archive = goodArchive.copy(versionCode = 1, certificateDigests = setOf("d".repeat(64)))))
        assertEquals(UpdateFailure.VERSION, verify(archive = goodArchive.copy(versionCode = 1243)))
    }

    @Test
    fun theSignerSetMustMatchExactly() {
        val extra = goodArchive.copy(certificateDigests = ownCerts + "d".repeat(64))
        assertEquals(UpdateFailure.SIGNATURE, verify(archive = extra))
        val multi = setOf("c".repeat(64), "d".repeat(64))
        assertNull(verify(archive = goodArchive.copy(certificateDigests = multi), runningFacts = running.copy(certificateDigests = multi)))
    }

    @Test
    fun anUnreadableRunningSignerNeverPasses() {
        assertEquals(
            UpdateFailure.SIGNATURE,
            verify(archive = goodArchive.copy(certificateDigests = setOf("e".repeat(64))), runningFacts = running.copy(certificateDigests = emptySet())),
        )
        assertEquals(UpdateFailure.SIGNATURE, verify(runningFacts = running.copy(certificateDigests = emptySet())))
    }

    @Test
    fun theArchiveVersionMustEqualTheOfferAndBeNewer() {
        assertEquals(UpdateFailure.VERSION, verify(archive = goodArchive.copy(versionCode = 1245)))
        val offerNotNewer = UpdateVerification.verify(goodOffer, goodOffer.sha256, running.copy(versionCode = 1244)) { goodArchive }
        assertEquals(UpdateFailure.VERSION, offerNotNewer)
    }

    // --- Install marker -------------------------------------------------------

    @Test
    fun aMarkerIsFreshForItsOwnBuildForUnderTenMinutes() {
        val at = 1_800_000_000_000L
        val marker = InstallMarker(1244, at)
        assertTrue(InstallMarkerPolicy.fresh(marker, 1244, at))
        assertTrue(InstallMarkerPolicy.fresh(marker, 1244, at + 599_999))
        assertTrue(!InstallMarkerPolicy.fresh(marker, 1244, at + 600_000))
        assertTrue(!InstallMarkerPolicy.fresh(marker, 1245, at + 1_000))
        assertTrue(!InstallMarkerPolicy.fresh(null, 1244, at))
        // A clock that went backwards is never fresh.
        assertTrue(!InstallMarkerPolicy.fresh(marker, 1244, at - 1))
    }

    @Test
    fun outcomesAreTheJournalsWords() {
        assertEquals("refused:install_blocked", UpdateOutcome.refused(UpdateRefusal.INSTALL_BLOCKED))
        assertEquals("failed:hash", UpdateOutcome.failed(UpdateFailure.HASH))
    }
}

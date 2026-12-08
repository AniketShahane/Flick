package com.flick.sender.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateExchangeTest {

    private class FakeWire(private val gate: Channel<Unit>? = null) : UpdateWire {
        val incoming = Channel<WireFrame>(Channel.UNLIMITED)
        val texts = mutableListOf<String>()
        val binaries = mutableListOf<ByteArray>()
        val closes = mutableListOf<Short>()
        var onText: (String) -> Unit = {}
        var onBinary: (Long) -> Unit = {}

        /** Thrown by the send of this frame index (0-based), as a dead socket's send would. */
        var failBinaryAt: Int = -1
        var failWith: Throwable = IOException("reset")

        fun tv(text: String) {
            incoming.trySend(WireFrame.Text(text))
        }

        fun end() {
            incoming.trySend(WireFrame.End)
        }

        fun closeFrame() {
            incoming.trySend(WireFrame.Closed)
        }

        val sentBytes: Long get() = binaries.sumOf { it.size.toLong() }

        override suspend fun sendText(text: String) {
            texts += text
            onText(text)
        }

        override suspend fun sendBinary(bytes: ByteArray) {
            if (binaries.size == failBinaryAt) throw failWith
            gate?.receive()
            binaries += bytes
            onBinary(sentBytes)
            yield()
        }

        override suspend fun receive(): WireFrame = incoming.receive()

        override suspend fun close(code: Short) {
            closes += code
        }
    }

    private class FakeBuild(val data: ByteArray, override val manifest: CarriedTvManifest) : CarriedTvBuild {
        var read = 0L
        override fun open(): InputStream = object : InputStream() {
            private val inner = ByteArrayInputStream(data)
            override fun read(): Int = inner.read().also { if (it >= 0) read++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len).also { if (it > 0) read += it }
        }
    }

    private val data = ByteArray(40_000) { (it * 31).toByte() }
    private fun build(bytes: ByteArray = data, size: Long = data.size.toLong()) =
        FakeBuild(bytes, CarriedTvManifest(1244, "1.0.1244", size, "ab".repeat(32)))

    private fun handshakeQueued(wire: FakeWire, status: Int = 1240) {
        wire.tv(Fixture.challenge())
        wire.tv(Fixture.ready())
        wire.tv(Fixture.status(status))
    }

    private suspend fun authenticate(wire: FakeWire): UpdateExchange.Auth =
        UpdateExchange(wire, Fixture.target).authenticate(Fixture.CLIENT_NONCE)

    @Test
    fun theHandshakeSendsTheFixtureProofAndReadsTheStatus() = runTest {
        val wire = FakeWire()
        handshakeQueued(wire)
        assertEquals(UpdateExchange.Auth.Ok(TvBuildStatus(1240, "1.0.1240", true, false)), authenticate(wire))
        assertEquals(
            listOf(
                UpdateFrames.hello(Fixture.TV_ID, Fixture.KEY_ID, Fixture.CLIENT_NONCE),
                UpdateFrames.proof(Fixture.CLIENT_NONCE, Fixture.SERVER_NONCE, Fixture.CLIENT_PROOF),
            ),
            wire.texts,
        )
        assertTrue(wire.closes.isEmpty())
    }

    @Test
    fun everyChallengeMismatchClosesWithNothingMoreSent() = runTest {
        val other = "T3RoZXItdmFsdWUtMDAwMA"
        val challenges = listOf(
            Fixture.challenge(tvId = other),
            Fixture.challenge(keyId = other),
            Fixture.challenge(clientNonce = other),
            Fixture.challenge(serverNonce = Fixture.CLIENT_NONCE),
            Fixture.challenge(peerIp = "192.168.1.21"),
            Fixture.challenge(host = "192.168.1.31"),
            Fixture.challenge(port = 42422),
        )
        for (challenge in challenges) {
            val wire = FakeWire()
            wire.tv(challenge)
            wire.tv(Fixture.ready())
            assertEquals(challenge, UpdateExchange.Auth.Broken("mismatch"), authenticate(wire))
            assertEquals(1, wire.texts.size)
            assertEquals(listOf(CloseCodes.NORMAL), wire.closes)
        }
    }

    @Test
    fun aBadServerProofIsCaughtBeforeTheStatusIsRead() = runTest {
        for (ready in listOf(Fixture.ready(proof = Fixture.CLIENT_PROOF), Fixture.ready(serverNonce = "T3RoZXItdmFsdWUtMDAwMA"))) {
            val wire = FakeWire()
            wire.tv(Fixture.challenge())
            wire.tv(ready)
            wire.tv(Fixture.status(1240))
            assertEquals(UpdateExchange.Auth.Broken("server_proof"), authenticate(wire))
            assertEquals(2, wire.texts.size)
            assertEquals(listOf(CloseCodes.NORMAL), wire.closes)
            assertTrue("status must stay unread", wire.incoming.tryReceive().isSuccess)
        }
    }

    @Test
    fun aDenialEndsTheHandshake() = runTest {
        val wire = FakeWire()
        wire.tv("""{"t":"updDenied","v":1}""")
        assertEquals(UpdateExchange.Auth.Broken("denied"), authenticate(wire))
        assertEquals(1, wire.texts.size)
    }

    @Test
    fun anUnknownFrameBeforeTheProofIsAFailure() = runTest {
        val wire = FakeWire()
        wire.tv("""{"t":"updLater","v":1}""")
        assertEquals(UpdateExchange.Auth.Broken("challenge"), authenticate(wire))
        assertEquals(1, wire.texts.size)
        assertEquals(listOf(CloseCodes.VIOLATED), wire.closes)
    }

    @Test
    fun afterTheProofUnknownTypesAreSkippedAndMalformedOnesClose1008() = runTest {
        val skipping = FakeWire()
        skipping.tv(Fixture.challenge())
        skipping.tv(Fixture.ready())
        skipping.tv("""{"t":"updLater","v":1}""")
        skipping.tv(Fixture.status(9))
        assertTrue(authenticate(skipping) is UpdateExchange.Auth.Ok)

        val malformed = FakeWire()
        malformed.tv(Fixture.challenge())
        malformed.tv(Fixture.ready())
        malformed.tv("""{"t":"updStatus","v":1}""")
        assertEquals(UpdateExchange.Auth.Broken("malformed"), authenticate(malformed))
        assertEquals(listOf(CloseCodes.VIOLATED), malformed.closes)

        val binary = FakeWire()
        binary.tv(Fixture.challenge())
        binary.tv(Fixture.ready())
        binary.incoming.trySend(WireFrame.Other)
        assertEquals(UpdateExchange.Auth.Broken("binary"), authenticate(binary))
    }

    private suspend fun TestScope.install(
        wire: FakeWire,
        build: FakeBuild = build(),
        cancel: () -> Boolean = { false },
        events: MutableList<InstallEvent> = mutableListOf(),
    ): UpdateOutcome {
        handshakeQueued(wire)
        val exchange = UpdateExchange(wire, Fixture.target)
        assertTrue(exchange.authenticate(Fixture.CLIENT_NONCE) is UpdateExchange.Auth.Ok)
        return exchange.install(build, StandardTestDispatcher(testScheduler), cancel) { events += it }
    }

    private fun FakeWire.acceptOffers() {
        onText = { if (it.contains("updOffer")) tv("""{"t":"updAccept","v":1}""") }
    }

    @Test
    fun aFullInstallStreamsFramesOfAtMost16KiBAndEndsRestarting() = runTest {
        val wire = FakeWire()
        val events = mutableListOf<InstallEvent>()
        wire.acceptOffers()
        wire.onBinary = { total ->
            if (total == data.size.toLong()) {
                wire.tv("""{"t":"updInstalling","v":1}""")
                wire.end()
            }
        }
        val fake = build()
        assertEquals(UpdateOutcome.Restarting, install(wire, fake, events = events))
        assertEquals(UpdateFrames.offer(fake.manifest), wire.texts[2])
        assertEquals(3, wire.texts.size)
        assertEquals(listOf(16_384, 16_384, 7_232), wire.binaries.map { it.size })
        assertArrayEquals(data, wire.binaries.reduce { a, b -> a + b })
        assertEquals(
            listOf(
                InstallEvent.Accepted(40_000L),
                InstallEvent.Sent(16_384L, 40_000L),
                InstallEvent.Sent(32_768L, 40_000L),
                InstallEvent.Sent(40_000L, 40_000L),
                InstallEvent.Installing,
            ),
            events,
        )
    }

    @Test
    fun aRefusalSendsNoBytes() = runTest {
        val wire = FakeWire()
        wire.onText = { if (it.contains("updOffer")) wire.tv("""{"t":"updRefused","v":1,"reason":"install_blocked"}""") }
        assertEquals(UpdateOutcome.Refused(UpdateRefusal.INSTALL_BLOCKED), install(wire))
        assertTrue(wire.binaries.isEmpty())
        assertEquals(listOf(CloseCodes.NORMAL), wire.closes)
    }

    @Test
    fun aFailureDuringTheTransferStopsTheBytes() = runTest {
        val wire = FakeWire()
        wire.acceptOffers()
        wire.onBinary = { if (it == 16_384L) wire.tv("""{"t":"updFailed","v":1,"reason":"timeout"}""") }
        assertEquals(UpdateOutcome.Failed(UpdateFailure.TIMEOUT), install(wire))
        assertEquals(1, wire.binaries.size)
    }

    @Test
    fun aFailedVerificationIsReported() = runTest {
        val wire = FakeWire()
        wire.acceptOffers()
        wire.onBinary = { if (it == data.size.toLong()) wire.tv("""{"t":"updFailed","v":1,"reason":"signature"}""") }
        assertEquals(UpdateOutcome.Failed(UpdateFailure.SIGNATURE), install(wire))
    }

    @Test
    fun aConfirmationScreenThenAnInstallFailure() = runTest {
        val wire = FakeWire()
        val events = mutableListOf<InstallEvent>()
        wire.acceptOffers()
        wire.onBinary = {
            if (it == data.size.toLong()) {
                wire.tv("""{"t":"updInstalling","v":1}""")
                wire.tv("""{"t":"updLater","v":1}""")
                wire.tv("""{"t":"updConfirm","v":1}""")
                wire.tv("""{"t":"updFailed","v":1,"reason":"install"}""")
            }
        }
        assertEquals(UpdateOutcome.Failed(UpdateFailure.INSTALL), install(wire, events = events))
        assertEquals(listOf(InstallEvent.Installing, InstallEvent.Confirm), events.takeLast(2))
    }

    @Test
    fun cancellingSendsUpdCancelAndNothingElse() = runTest {
        val wire = FakeWire()
        wire.acceptOffers()
        var cancel = false
        wire.onBinary = { cancel = true }
        val previous = wire.onText
        wire.onText = {
            previous(it)
            if (it == UpdateFrames.cancel()) wire.tv("""{"t":"updFailed","v":1,"reason":"cancelled"}""")
        }
        assertEquals(UpdateOutcome.Cancelled, install(wire, cancel = { cancel }))
        assertEquals(1, wire.binaries.size)
        assertEquals(UpdateFrames.cancel(), wire.texts.last())
        assertEquals(listOf(CloseCodes.NORMAL), wire.closes)
    }

    @Test
    fun aCarriedApkShorterThanItsManifestIsCancelled() = runTest {
        val wire = FakeWire()
        wire.acceptOffers()
        val outcome = install(wire, build(bytes = data.copyOf(20_000), size = 40_000L))
        assertEquals(UpdateOutcome.Broken("asset"), outcome)
        assertEquals(20_000L, wire.sentBytes)
        assertEquals(UpdateFrames.cancel(), wire.texts.last())
    }

    @Test
    fun aMalformedFrameMidTransferCloses1008() = runTest {
        val wire = FakeWire()
        wire.acceptOffers()
        wire.onBinary = { if (it == 16_384L) wire.tv("""{"t":"updAccept","v":7}""") }
        assertEquals(UpdateOutcome.Broken("malformed"), install(wire))
        assertEquals(listOf(CloseCodes.VIOLATED), wire.closes)
    }

    @Test
    fun anUnknownFrameMidTransferIsIgnored() = runTest {
        val wire = FakeWire()
        wire.acceptOffers()
        wire.onBinary = {
            if (it == 16_384L) wire.tv("""{"t":"updLater","v":1}""")
            if (it == data.size.toLong()) {
                wire.tv("""{"t":"updInstalling","v":1}""")
                wire.end()
            }
        }
        assertEquals(UpdateOutcome.Restarting, install(wire))
    }

    @Test
    fun aSocketThatEndsBeforeInstallingIsNotAnInstall() = runTest {
        val wire = FakeWire()
        wire.acceptOffers()
        wire.onBinary = { if (it == data.size.toLong()) wire.end() }
        assertEquals(UpdateOutcome.Broken("closed"), install(wire))
    }

    @Test
    fun theApkIsReadOnlyAsFastAsTheSocketTakesIt() = runTest {
        val gate = Channel<Unit>()
        val wire = FakeWire(gate)
        wire.acceptOffers()
        wire.onBinary = { if (it == data.size.toLong()) { wire.tv("""{"t":"updInstalling","v":1}"""); wire.end() } }
        val fake = build()
        val run = async { install(wire, fake) }
        runCurrent()
        assertEquals(16_384L, fake.read)
        assertEquals(0L, wire.sentBytes)
        gate.send(Unit)
        runCurrent()
        assertEquals(32_768L, fake.read)
        assertEquals(16_384L, wire.sentBytes)
        gate.send(Unit)
        gate.send(Unit)
        assertEquals(UpdateOutcome.Restarting, run.await())
    }

    @Test
    fun aSendThatDiesWithItsOwnCancellationIsALostSocketNotACancel() = runTest {
        for (thrown in listOf<Throwable>(CancellationException("socket closed"), IOException("reset"))) {
            val wire = FakeWire()
            wire.acceptOffers()
            wire.failBinaryAt = 1
            wire.failWith = thrown
            assertEquals(thrown.toString(), UpdateOutcome.Broken("write"), install(wire))
            assertEquals(1, wire.binaries.size)
        }
    }

    @Test
    fun aSendThatMakesNoProgressFor15SecondsEndsTheAttempt() = runTest {
        val gate = Channel<Unit>()
        val wire = FakeWire(gate)
        wire.acceptOffers()
        val run = async { install(wire) }
        runCurrent()
        advanceTimeBy(UpdateExchange.SEND_STALL_MS - 1)
        runCurrent()
        assertTrue("still waiting just under 15 s", !run.isCompleted)
        advanceTimeBy(UpdateExchange.LAST_WORD_MS + 2)
        runCurrent()
        assertEquals(UpdateOutcome.Broken("stalled"), run.await())
        assertEquals(listOf(CloseCodes.NORMAL), wire.closes)
        assertTrue(wire.binaries.isEmpty())
    }

    @Test
    fun aCloseFrameAfterInstallingMeansTheInstallDidNotHappen() = runTest {
        val wire = FakeWire()
        val events = mutableListOf<InstallEvent>()
        wire.acceptOffers()
        wire.onBinary = {
            if (it == data.size.toLong()) {
                wire.tv("""{"t":"updInstalling","v":1}""")
                wire.closeFrame()
            }
        }
        assertEquals(UpdateOutcome.Unfinished, install(wire, events = events))
        assertEquals(InstallEvent.Installing, events.last())
    }

    @Test
    fun aCloseFrameBeforeInstallingIsALostSocket() = runTest {
        val wire = FakeWire()
        wire.acceptOffers()
        wire.onBinary = { if (it == data.size.toLong()) wire.closeFrame() }
        assertEquals(UpdateOutcome.Broken("closed"), install(wire))
    }

    @Test
    fun cancellingBeforeTheAnswerHangsUpWithoutUpdCancel() = runTest {
        val wire = FakeWire()
        var cancel = false
        val run = async { install(wire, cancel = { cancel }) }
        runCurrent()
        cancel = true
        advanceTimeBy(UpdateExchange.CANCEL_POLL_MS + 1)
        runCurrent()
        assertEquals(UpdateOutcome.Cancelled, run.await())
        assertTrue(wire.texts.none { it == UpdateFrames.cancel() })
        assertTrue(wire.binaries.isEmpty())
        assertEquals(listOf(CloseCodes.NORMAL), wire.closes)
    }

    @Test
    fun anUnansweredOfferStillTimesOutAfter20Seconds() = runTest {
        val wire = FakeWire()
        val started = currentTime
        assertEquals(UpdateOutcome.Broken("answer_timeout"), install(wire))
        assertEquals(UpdateExchange.ANSWER_MS, currentTime - started)
    }

    @Test
    fun repeatedConfirmationsDoNotExtendTheInstallDeadline() = runTest {
        val wire = FakeWire()
        wire.acceptOffers()
        wire.onBinary = { if (it == data.size.toLong()) wire.tv("""{"t":"updInstalling","v":1}""") }
        val run = async { install(wire) }
        runCurrent()
        repeat(12) {
            advanceTimeBy(60_000L)
            wire.tv("""{"t":"updConfirm","v":1}""")
            runCurrent()
        }
        assertEquals(UpdateOutcome.Broken("install_timeout"), run.await())
    }
}

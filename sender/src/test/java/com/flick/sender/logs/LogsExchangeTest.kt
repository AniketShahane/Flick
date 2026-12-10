package com.flick.sender.logs

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LogsExchangeTest {

    private class FakeWire : LogsWire {
        val incoming = Channel<LogsWireFrame>(Channel.UNLIMITED)
        val texts = mutableListOf<String>()
        val closes = mutableListOf<Short>()

        fun tv(text: String) { incoming.trySend(LogsWireFrame.Text(text)) }
        fun bytes(bytes: ByteArray) { incoming.trySend(LogsWireFrame.Binary(bytes)) }

        override suspend fun sendText(text: String) { texts += text }
        var received = 0

        override suspend fun receive(): LogsWireFrame = incoming.receive().also { received++ }
        override suspend fun close(code: Short) { closes += code }
    }

    private val report = "== snapshot\napp: 1.0.1244\n== journal\n(none)\n".repeat(400)
    private val raw = report.toByteArray(Charsets.UTF_8)
    private val gz = LogsFixture.gzip(raw)

    private fun handshake(wire: FakeWire) {
        wire.tv(LogsFixture.challenge())
        wire.tv(LogsFixture.ready())
    }

    private fun sendPayload(wire: FakeWire, bytes: ByteArray = gz, frame: Int = 1000) {
        var at = 0
        while (at < bytes.size) {
            val end = minOf(bytes.size, at + frame)
            wire.bytes(bytes.copyOfRange(at, end))
            at = end
        }
    }

    private suspend fun run(wire: FakeWire): LogsOutcome {
        val exchange = LogsExchange(wire, LogsFixture.target)
        return when (val auth = exchange.authenticate(LogsFixture.CLIENT_NONCE)) {
            LogsExchange.Auth.Ok -> exchange.fetch()
            LogsExchange.Auth.Denied -> LogsOutcome.Denied
            is LogsExchange.Auth.Broken -> LogsOutcome.Broken(auth.reason)
        }
    }

    private fun begin(size: Int = gz.size, rawSize: Int = raw.size, sha: String = LogsPayload.sha256Hex(gz)) =
        LogsFixture.begin(size, rawSize, sha)

    @Test
    fun theHappyPathSendsTheFixtureProofAndReturnsTheReport() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(begin())
        sendPayload(wire)
        wire.tv(LogsFixture.END)
        val outcome = run(wire)
        assertTrue(outcome is LogsOutcome.Fetched)
        val logs = (outcome as LogsOutcome.Fetched).logs
        assertEquals(report, logs.text)
        assertEquals(1244, logs.versionCode)
        assertEquals("1.0.1244", logs.versionName)
        assertEquals(1765246503120L, logs.nowMs)
        assertEquals(
            listOf(
                LogsFrames.hello(LogsFixture.TV_ID, LogsFixture.KEY_ID, LogsFixture.CLIENT_NONCE),
                LogsFrames.proof(LogsFixture.CLIENT_NONCE, LogsFixture.SERVER_NONCE, LogsFixture.CLIENT_PROOF),
                LogsFrames.request(),
            ),
            wire.texts,
        )
        assertEquals(listOf(LogsCloseCodes.NORMAL), wire.closes)
    }

    @Test
    fun theReceiversFramesByteForByteFetchEndToEnd() = runTest {
        // Literal frames in the field order receiver/.../logs/LogsFrames.kt writes them: a
        // change on either side of the wire breaks this test.
        val sha = LogsPayload.sha256Hex(gz)
        val tvFrames = listOf(
            """{"t":"logChallenge","v":1,"tvId":"dHYtaWQtMDAwMDAwMDAwMA","keyId":"a2V5LWlkLTAwMDAwMDAwMA",""" +
                """"clientNonce":"Y2xpZW50LW5vbmNlLTAwMA","serverNonce":"c2VydmVyLW5vbmNlLTAwMA",""" +
                """"peerIp":"192.168.1.20","serverHost":"192.168.1.30","serverPort":42421}""",
            """{"t":"logReady","v":1,"serverNonce":"c2VydmVyLW5vbmNlLTAwMA",""" +
                """"proof":"Qlvd3MqWHv6tzmXNBuOrbaUDBwQA6ZM0ViXPfZbu1sI"}""",
            """{"t":"logBegin","v":1,"versionCode":1244,"versionName":"1.0.1244","nowMs":1765246503120,""" +
                """"size":${gz.size},"rawSize":${raw.size},"sha256":"$sha"}""",
        )
        val wire = FakeWire()
        tvFrames.forEach(wire::tv)
        sendPayload(wire, frame = 16_384)
        wire.tv("""{"t":"logEnd","v":1}""")
        val outcome = run(wire)
        val logs = (outcome as LogsOutcome.Fetched).logs
        assertEquals(report, logs.text)
        assertEquals(1765246503120L, logs.nowMs)
        assertEquals(
            listOf(
                """{"t":"logHello","v":1,"tvId":"dHYtaWQtMDAwMDAwMDAwMA","keyId":"a2V5LWlkLTAwMDAwMDAwMA",""" +
                    """"clientNonce":"Y2xpZW50LW5vbmNlLTAwMA"}""",
                """{"t":"logProof","v":1,"clientNonce":"Y2xpZW50LW5vbmNlLTAwMA","serverNonce":"c2VydmVyLW5vbmNlLTAwMA",""" +
                    """"proof":"TzQ8l8nXxgzMalXf0LnU2mTfXZUBZa-LQwOtuOrX7SU"}""",
                """{"t":"logRequest","v":1}""",
            ),
            wire.texts,
        )
        assertEquals(listOf(LogsCloseCodes.NORMAL), wire.closes)
    }

    @Test
    fun thePhoneReadsItsClockWhenLogBeginArrives() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(begin())
        sendPayload(wire)
        wire.tv(LogsFixture.END)
        // Each frame received moves the phone's clock a second on: logBegin is the third.
        val exchange = LogsExchange(wire, LogsFixture.target, wallClock = { 1_000L * wire.received })
        assertEquals(LogsExchange.Auth.Ok, exchange.authenticate(LogsFixture.CLIENT_NONCE))
        val logs = (exchange.fetch() as LogsOutcome.Fetched).logs
        assertEquals(3_000L, logs.receivedAtMs)
    }

    @Test
    fun everyChallengeMismatchClosesBeforeAProof() = runTest {
        val other = "T3RoZXItdmFsdWUtMDAwMA"
        val challenges = listOf(
            LogsFixture.challenge(tvId = other),
            LogsFixture.challenge(keyId = other),
            LogsFixture.challenge(clientNonce = other),
            LogsFixture.challenge(serverNonce = LogsFixture.CLIENT_NONCE),
            LogsFixture.challenge(peerIp = "192.168.1.21"),
            LogsFixture.challenge(host = "192.168.1.31"),
            LogsFixture.challenge(port = 42422),
        )
        for (challenge in challenges) {
            val wire = FakeWire()
            wire.tv(challenge)
            assertEquals(challenge, LogsOutcome.Broken("mismatch"), run(wire))
            assertEquals(1, wire.texts.size)
            assertEquals(listOf(LogsCloseCodes.NORMAL), wire.closes)
        }
    }

    @Test
    fun aBadServerProofIsADenialAndNothingIsRequested() = runTest {
        val wire = FakeWire()
        wire.tv(LogsFixture.challenge())
        wire.tv(LogsFixture.ready(proof = LogsFixture.CLIENT_PROOF))
        assertEquals(LogsOutcome.Denied, run(wire))
        assertEquals(2, wire.texts.size)
        assertEquals(listOf(LogsCloseCodes.NORMAL), wire.closes)
    }

    @Test
    fun aDeniedHandshakeIsADenial() = runTest {
        val wire = FakeWire()
        wire.tv(LogsFixture.DENIED)
        assertEquals(LogsOutcome.Denied, run(wire))
        val second = FakeWire()
        second.tv(LogsFixture.challenge())
        second.tv(LogsFixture.DENIED)
        assertEquals(LogsOutcome.Denied, run(second))
    }

    @Test
    fun aFrameOtherThanTheChallengeViolates() = runTest {
        val wire = FakeWire()
        wire.tv(LogsFixture.ready())
        assertEquals(LogsOutcome.Broken("challenge"), run(wire))
        assertEquals(listOf(LogsCloseCodes.VIOLATED), wire.closes)
    }

    @Test
    fun moreBytesThanSizeViolates() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(begin(size = gz.size - 1))
        sendPayload(wire)
        assertEquals(LogsOutcome.Broken("overrun"), run(wire))
        assertEquals(listOf(LogsCloseCodes.VIOLATED), wire.closes)
    }

    @Test
    fun bytesAfterTheLastViolate() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(begin())
        sendPayload(wire)
        wire.bytes(byteArrayOf(1))
        assertEquals(LogsOutcome.Broken("overrun"), run(wire))
    }

    @Test
    fun logEndBeforeEveryByteViolates() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(begin())
        wire.bytes(gz.copyOfRange(0, 10))
        wire.tv(LogsFixture.END)
        assertEquals(LogsOutcome.Broken("short"), run(wire))
        assertEquals(listOf(LogsCloseCodes.VIOLATED), wire.closes)
    }

    @Test
    fun anEmptyOrOversizeBinaryFrameViolates() = runTest {
        for (frame in listOf(ByteArray(0), ByteArray(16_385))) {
            val wire = FakeWire()
            handshake(wire)
            wire.tv(begin(size = 100_000))
            wire.bytes(frame)
            assertEquals(LogsOutcome.Broken("frame_size"), run(wire))
        }
    }

    @Test
    fun aWrongHashIsRejected() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(begin(sha = "00".repeat(32)))
        sendPayload(wire)
        wire.tv(LogsFixture.END)
        assertEquals(LogsOutcome.Broken("sha"), run(wire))
    }

    @Test
    fun aWrongRawSizeIsRejected() = runTest {
        for (rawSize in listOf(raw.size - 1, raw.size + 1)) {
            val wire = FakeWire()
            handshake(wire)
            wire.tv(begin(rawSize = rawSize))
            sendPayload(wire)
            wire.tv(LogsFixture.END)
            assertEquals(LogsOutcome.Broken("raw_size"), run(wire))
        }
    }

    @Test
    fun anInflateBombStopsAtTheCap() = runTest {
        val bomb = LogsFixture.gzip(ByteArray(6 * 1024 * 1024))
        val wire = FakeWire()
        handshake(wire)
        wire.tv(LogsFixture.begin(bomb.size, 4_194_304, LogsPayload.sha256Hex(bomb)))
        sendPayload(wire, bomb, 16_384)
        wire.tv(LogsFixture.END)
        assertEquals(LogsOutcome.Broken("raw_size"), run(wire))
        assertEquals(4_194_305, LogsPayload.inflate(bomb, 4_194_304)!!.size)
        assertEquals(101, LogsPayload.inflate(bomb, 100)!!.size)
    }

    @Test
    fun notGzipAndNotUtf8AreRejected() = runTest {
        val junk = ByteArray(64) { it.toByte() }
        val wire = FakeWire()
        handshake(wire)
        wire.tv(LogsFixture.begin(junk.size, 10, LogsPayload.sha256Hex(junk)))
        wire.bytes(junk)
        wire.tv(LogsFixture.END)
        assertEquals(LogsOutcome.Broken("inflate"), run(wire))

        val latin = byteArrayOf(0x41, 0xFF.toByte(), 0x42)
        val latinGz = LogsFixture.gzip(latin)
        val second = FakeWire()
        handshake(second)
        second.tv(LogsFixture.begin(latinGz.size, latin.size, LogsPayload.sha256Hex(latinGz)))
        second.bytes(latinGz)
        second.tv(LogsFixture.END)
        assertEquals(LogsOutcome.Broken("utf8"), run(second))
    }

    @Test
    fun unknownTypesAreIgnoredAfterAuthentication() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv("""{"t":"logSoon","v":1}""")
        wire.tv(begin())
        wire.tv("""{"t":"logProgress","v":1,"n":3}""")
        sendPayload(wire)
        wire.tv("""{"t":"logSoon","v":7}""")
        wire.tv(LogsFixture.END)
        assertTrue(run(wire) is LogsOutcome.Fetched)
    }

    @Test
    fun aKnownFrameOutOfPlaceViolates() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(LogsFixture.END)
        assertEquals(LogsOutcome.Broken("unexpected"), run(wire))
        assertEquals(listOf(LogsCloseCodes.VIOLATED), wire.closes)

        val second = FakeWire()
        handshake(second)
        second.tv(LogsFixture.ready())
        assertEquals(LogsOutcome.Broken("unexpected"), run(second))

        val third = FakeWire()
        handshake(third)
        third.tv("""{"t":"logBegin","v":1}""")
        assertEquals(LogsOutcome.Broken("malformed"), run(third))

        val fourth = FakeWire()
        handshake(fourth)
        fourth.bytes(byteArrayOf(1))
        assertEquals(LogsOutcome.Broken("binary"), run(fourth))
    }

    @Test
    fun logFailedEndsTheFetch() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(LogsFixture.FAILED)
        assertEquals(LogsOutcome.Broken("tv_failed"), run(wire))
        assertEquals(listOf(LogsCloseCodes.NORMAL), wire.closes)
    }

    @Test
    fun aSocketThatEndsIsBroken() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(begin())
        wire.incoming.trySend(LogsWireFrame.End)
        assertEquals(LogsOutcome.Broken("closed"), run(wire))
    }

    @Test
    fun fifteenSecondsWithoutAFrameGivesUp() = runTest {
        val wire = FakeWire()
        handshake(wire)
        val outcome = run(wire)
        assertEquals(LogsOutcome.Broken("idle"), outcome)
        assertEquals(LogsExchange.IDLE_MS, currentTime)
        assertEquals(listOf(LogsCloseCodes.NORMAL), wire.closes)
    }

    @Test
    fun thirtySecondsInAllGivesUpEvenWhileBytesTrickle() = runTest {
        val wire = FakeWire()
        handshake(wire)
        wire.tv(begin())
        trickle(wire)
        val outcome = run(wire)
        assertEquals(LogsOutcome.Broken("timeout"), outcome)
        assertEquals(LogsExchange.TOTAL_MS, currentTime)
    }

    private fun TestScope.trickle(wire: FakeWire) {
        launch {
            var at = 0
            while (at < gz.size - 1) {
                delay(10_000)
                wire.bytes(byteArrayOf(gz[at]))
                at++
            }
        }
    }
}

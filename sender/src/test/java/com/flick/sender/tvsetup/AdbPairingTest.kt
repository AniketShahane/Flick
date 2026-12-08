package com.flick.sender.tvsetup

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbPairingTest {

    private class Packet(val version: Int, val type: Int, val payload: ByteArray)

    private fun readPacket(input: DataInputStream): Packet {
        val header = ByteArray(6).also { input.readFully(it) }
        val b = ByteBuffer.wrap(header)
        val version = b.get().toInt()
        val type = b.get().toInt()
        val size = b.getInt()
        val payload = ByteArray(size).also { input.readFully(it) }
        return Packet(version, type, payload)
    }

    private fun rawHeader(out: OutputStream, version: Int, type: Int, size: Int) {
        out.write(ByteBuffer.allocate(6).put(version.toByte()).put(type.toByte()).putInt(size).array())
        out.flush()
    }

    private enum class Peer { Honest, ShortPeerInfo, HangsUpBeforePeerInfo }

    /** adbd's server side: Bob, with [code] as the code it shows. Like adbd, it sends its PeerInfo first. */
    private fun fakeAdbd(code: String, peer: Peer = Peer.Honest, seen: MutableList<ByteArray>? = null): (Socket) -> Unit = fakeAdbd@{ socket ->
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val theirs = readPacket(input)
        assertEquals(1, theirs.version)
        assertEquals(0, theirs.type)
        assertEquals(32, theirs.payload.size)
        val bob = Spake2(Spake2.Role.Bob, AdbPairing.SERVER_NAME, AdbPairing.CLIENT_NAME)
        AdbPairing.writePacket(output, 0, bob.generateMessage(code.toByteArray() + FIXED_EKM))
        val cipher = PairingCipher(bob.processMessage(theirs.payload)!!)
        when (peer) {
            Peer.Honest -> AdbPairing.writePacket(output, 1, cipher.encrypt(ByteArray(8192).also { it[0] = 1 }))
            Peer.ShortPeerInfo -> AdbPairing.writePacket(output, 1, cipher.encrypt(ByteArray(100)))
            Peer.HangsUpBeforePeerInfo -> Unit
        }
        val info = readPacket(input)
        assertEquals(1, info.type)
        assertEquals(8192 + 16, info.payload.size)
        val plain = try {
            cipher.decrypt(info.payload)
        } catch (e: javax.crypto.AEADBadTagException) {
            null
        }
        if (plain != null) seen?.add(plain)
        // Everything the client sent has been read, so closing now cannot reset its reads.
        if (peer == Peer.HangsUpBeforePeerInfo) return@fakeAdbd
        drainToEof(input)
    }

    private fun pairWith(handler: (Socket) -> Unit, code: String = "123456", readTimeoutMs: Int = 5_000): PairOutcome =
        LoopbackServer(handler).use { server ->
            val outcome = AdbPairing.pair(server.endpoint, code, testIdentity, FakeTls(), server.connector(readTimeoutMs))
            server.finish()
            outcome
        }

    @Test fun pairsWithTheRightCodeAndSendsOurKey() {
        val seen = mutableListOf<ByteArray>()
        assertEquals(PairOutcome.Paired, pairWith(fakeAdbd("123456", seen = seen)))
        val info = seen.single()
        assertEquals(8192, info.size)
        assertEquals(0, info[0].toInt())
        val end = (1 until info.size).first { info[it] == 0.toByte() }
        val line = String(info, 1, end - 1, Charsets.UTF_8)
        val (b64, name) = line.split(' ', limit = 2)
        assertEquals(testIdentity.name, name)
        assertArrayEquals(adbPublicKey(testIdentity.keyPair.public as RSAPublicKey), Base64.getDecoder().decode(b64))
        assertTrue((end until info.size).all { info[it] == 0.toByte() })
    }

    @Test fun wrongCodeWhenTheirPeerInfoFailsToDecrypt() {
        assertEquals(PairOutcome.WrongCode, pairWith(fakeAdbd("654321")))
    }

    @Test fun aConnectionLostBeforeTheirPeerInfoIsANetworkFailure() {
        assertEquals(PairOutcome.Failed("io"), pairWith(fakeAdbd("123456", Peer.HangsUpBeforePeerInfo)))
        assertEquals(PairOutcome.Failed("io"), pairWith(fakeAdbd("654321", Peer.HangsUpBeforePeerInfo)))
    }

    @Test fun peerInfoOfTheWrongSizeFails() {
        assertEquals(PairOutcome.Failed("peer_info_size"), pairWith(fakeAdbd("123456", Peer.ShortPeerInfo)))
    }

    @Test fun differentKeyingMaterialMeansWrongCode() {
        val outcome = LoopbackServer(fakeAdbd("123456")).use { server ->
            val tls = FakeTls(ByteArray(64) { 9 })
            AdbPairing.pair(server.endpoint, "123456", testIdentity, tls, server.connector()).also { server.finish() }
        }
        assertEquals(PairOutcome.WrongCode, outcome)
    }

    private fun afterTheirSpake(block: (DataInputStream, OutputStream) -> Unit): (Socket) -> Unit = { socket ->
        val input = DataInputStream(socket.getInputStream())
        readPacket(input)
        block(input, socket.getOutputStream())
        drainToEof(input)
    }

    @Test fun badVersionFails() {
        assertEquals(PairOutcome.Failed("header_version"), pairWith(afterTheirSpake { _, out -> rawHeader(out, 2, 0, 32) }))
    }

    @Test fun unknownTypeFails() {
        assertEquals(PairOutcome.Failed("header_type"), pairWith(afterTheirSpake { _, out -> rawHeader(out, 1, 7, 32) }))
    }

    @Test fun oversizedPayloadFails() {
        assertEquals(PairOutcome.Failed("header_size"), pairWith(afterTheirSpake { _, out -> rawHeader(out, 1, 0, 16385) }))
        assertEquals(PairOutcome.Failed("header_size"), pairWith(afterTheirSpake { _, out -> rawHeader(out, 1, 0, -1) }))
        assertEquals(PairOutcome.Failed("header_size"), pairWith(afterTheirSpake { _, out -> rawHeader(out, 1, 0, 0) }))
    }

    @Test fun peerInfoInsteadOfSpakeFails() {
        assertEquals(
            PairOutcome.Failed("unexpected_packet"),
            pairWith(afterTheirSpake { _, out -> AdbPairing.writePacket(out, 1, ByteArray(32)) }),
        )
    }

    @Test fun aSpakeMessageOffTheCurveFails() {
        val bad = (2..200).asSequence().map { Spake2.toLittleEndian32(java.math.BigInteger.valueOf(it.toLong())) }
            .first { Spake2.Point.decode(it) == null }
        assertEquals(PairOutcome.Failed("spake2"), pairWith(afterTheirSpake { _, out -> AdbPairing.writePacket(out, 0, bad) }))
        assertEquals(
            PairOutcome.Failed("spake2"),
            pairWith(afterTheirSpake { _, out -> AdbPairing.writePacket(out, 0, ByteArray(33)) }),
        )
    }

    @Test fun closingBeforeAnsweringFails() {
        assertEquals(PairOutcome.Failed("io"), pairWith({ s: Socket ->
            val input = DataInputStream(s.getInputStream())
            readPacket(input)
            s.shutdownOutput()
            drainToEof(input)
        }))
    }

    @Test fun silenceTimesOut() {
        assertEquals(
            PairOutcome.Failed("timeout"),
            pairWith(afterTheirSpake { _, _ -> }, readTimeoutMs = 300),
        )
    }

    @Test fun connectFailureFails() {
        val outcome = AdbPairing.pair(AdbEndpoint("127.0.0.1", 1), "123456", testIdentity, FakeTls()) {
            throw IOException("refused")
        }
        assertEquals(PairOutcome.Failed("connect"), outcome)
    }

    @Test fun tlsFailureFailsAndClosesTheSocket() {
        LoopbackServer { s -> drainToEof(s.getInputStream()) }.use { server ->
            var socket: Socket? = null
            val outcome = AdbPairing.pair(
                server.endpoint, "123456", testIdentity, { _, _ -> throw SSLHandshakeException("no") },
            ) { ep -> server.connector()(ep).also { socket = it } }
            server.finish()
            assertEquals(PairOutcome.Failed("tls"), outcome)
            assertTrue(socket!!.isClosed)
        }
    }

    @Test fun codesAreValidatedBeforeAnyNetworkIo() {
        for (bad in listOf("", "12345", "1234567", "12345a", " 123456", "123456\n", "١٢٣٤٥٦", "12 456")) {
            var connected = false
            val outcome = AdbPairing.pair(AdbEndpoint("127.0.0.1", 1), bad, testIdentity, FakeTls()) {
                connected = true
                throw IOException()
            }
            assertEquals(PairOutcome.Failed("bad_code"), outcome)
            assertFalse(connected)
        }
    }

    @Test fun hkdfMatchesRfc5869() {
        val okm1 = hkdfSha256(
            ByteArray(22) { 0x0b },
            unhex("000102030405060708090a0b0c"),
            unhex("f0f1f2f3f4f5f6f7f8f9"),
            42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hex(okm1),
        )
        val okm3 = hkdfSha256(ByteArray(22) { 0x0b }, null, ByteArray(0), 42)
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            hex(okm3),
        )
    }

    @Test fun cipherCountersAdvanceIndependently() {
        val key = ByteArray(64) { it.toByte() }
        val a = PairingCipher(key)
        val b = PairingCipher(key)
        val first = a.encrypt(byteArrayOf(1, 2, 3))
        val second = a.encrypt(byteArrayOf(1, 2, 3))
        assertFalse(first.contentEquals(second))
        assertArrayEquals(byteArrayOf(1, 2, 3), b.decrypt(first))
        assertArrayEquals(byteArrayOf(1, 2, 3), b.decrypt(second))
        val c = PairingCipher(key)
        try {
            c.decrypt(second)
            throw AssertionError("decrypted out of order")
        } catch (_: javax.crypto.AEADBadTagException) {
        }
    }
}

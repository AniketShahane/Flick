package com.flick.sender.tvsetup

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The adb client's bytes against AOSP adb's own definitions (android11-release), written out
 * here by hand rather than taken from the classes under test:
 *
 * - `pairing_connection.cpp`: `struct PairingPacketHeader { uint8_t version; uint8_t type;
 *   uint32_t payload; }`, sent packed with `payload` through `htonl`; `kCurrentKeyHeaderVersion
 *   = 1`; type SPAKE2_MSG = 0, PEER_INFO = 1; `kMaxPeerInfoSize = 8192`.
 * - `aes_128_gcm.cpp`: key = HKDF-SHA256(key material, no salt, "adb pairing_auth aes-128-gcm
 *   key"), 16 bytes; the 12-byte nonce is zeros with the 64-bit sequence number `memcpy`d into
 *   its start (little-endian on every Android ABI), one sequence per direction from 0.
 * - `adb.h` / `types.h`: `struct amessage` of six little-endian u32s (command, arg0, arg1,
 *   data_length, data_check, magic = command ^ 0xffffffff); A_CNXN 0x4e584e43, A_OPEN
 *   0x4e45504f, A_STLS 0x534c5453, A_VERSION 0x01000001, A_STLS_VERSION 0x01000000,
 *   MAX_PAYLOAD 1024 * 1024. `data_check` is the byte sum of the payload
 *   (`calculate_apacket_checksum`), which this client always fills in.
 */
class AdbGoldenBytesTest {

    // --- Pairing ---------------------------------------------------------------------------

    @Test fun aPairingPacketHeaderIsVersionTypeAndABigEndianLength() {
        val payload = ByteArray(8_192 + 16) { it.toByte() }
        val out = ByteArrayOutputStream()
        AdbPairing.writePacket(out, AdbPairing.TYPE_PEER_INFO, payload)
        val expected = byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x20, 0x10) + payload
        assertArrayEquals(expected, out.toByteArray())

        val spake = ByteArrayOutputStream()
        AdbPairing.writePacket(spake, AdbPairing.TYPE_SPAKE2_MSG, ByteArray(32))
        assertArrayEquals(byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x20) + ByteArray(32), spake.toByteArray())
    }

    @Test fun theFirstPacketOnTheWireIsAVersion1Spake2Message() {
        val header = AtomicReference<ByteArray>()
        val outcome = LoopbackServer { socket ->
            val input = DataInputStream(socket.getInputStream())
            header.set(ByteArray(6).also(input::readFully))
            input.readFully(ByteArray(32))
        }.use { server ->
            AdbPairing.pair(server.endpoint, "123456", testIdentity, FakeTls(), server.connector()).also { server.finish() }
        }
        // The ed25519 SPAKE2 message BoringSSL's SPAKE2_generate_msg writes is 32 bytes.
        assertArrayEquals(byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x20), header.get())
        assertTrue(outcome is PairOutcome.Failed)
    }

    @Test fun peerInfoIsSealedWithAes128GcmUnderTheHkdfKeyAndALittleEndianCounterNonce() {
        val keyMaterial = ByteArray(64) { (it * 7 + 3).toByte() }
        val plain0 = ByteArray(8_192) { (it % 251).toByte() }
        val plain1 = "second message".toByteArray(Charsets.US_ASCII)

        val key = specHkdf16(keyMaterial, "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII))
        val nonce0 = ByteArray(12)
        val nonce1 = ByteArray(12).also { it[0] = 0x01 }
        val expected0 = specSeal(key, nonce0, plain0)
        val expected1 = specSeal(key, nonce1, plain1)
        assertEquals("GCM appends a 16-byte tag", plain0.size + 16, expected0.size)

        val ours = PairingCipher(keyMaterial)
        assertArrayEquals("counter 0", expected0, ours.encrypt(plain0))
        assertArrayEquals("counter 1", expected1, ours.encrypt(plain1))

        // The same instance decrypts from its own counter 0: the directions never share one.
        assertArrayEquals(plain0, ours.decrypt(expected0))

        // The other direction keeps its own sequence from 0.
        val theirs = PairingCipher(keyMaterial)
        assertArrayEquals(plain0, theirs.decrypt(expected0))
        assertArrayEquals(plain1, theirs.decrypt(expected1))
    }

    @Test fun hkdfMatchesRfc5869TestCase3() {
        // RFC 5869 A.3: SHA-256, zero-length salt and info.
        val okm = hkdfSha256(ByteArray(22) { 0x0b }, null, ByteArray(0), 42)
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            okm.joinToString("") { "%02x".format(it.toInt() and 0xff) },
        )
    }

    // --- Transport -------------------------------------------------------------------------

    @Test fun cnxnStlsAndOpenGoOutAsAdbHasThem() {
        val cnxn = AtomicReference<ByteArray>()
        val stls = AtomicReference<ByteArray>()
        val open = AtomicReference<ByteArray>()
        val openArg0 = AtomicReference<Long>()
        LoopbackServer { socket ->
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            cnxn.set(readMessage(input))
            output.write(message(A_STLS, A_STLS_VERSION, 0, ByteArray(0)))
            stls.set(readMessage(input))
            // FakeTls keeps the plain socket, so the device's CNXN follows as if over TLS.
            output.write(message(A_CNXN, A_VERSION, MAX_PAYLOAD, "device::features=cmd".toByteArray(Charsets.US_ASCII)))
            val opened = readMessage(input)
            open.set(opened)
            val localId = le32At(opened, 4)
            openArg0.set(localId)
            // CLSE(0, local): the device refuses the stream.
            output.write(message(0x45534c43, 0, localId, ByteArray(0)))
            drainToEof(input)
        }.use { server ->
            val shell = AdbConnector.connect(server.endpoint, testIdentity, FakeTls(), server.connector())
            try {
                shell.exec("echo hi")
                fail("a refused OPEN returned output")
            } catch (_: IOException) {
            } finally {
                shell.close()
            }
            server.finish()
        }

        val banner = "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb,abb_exec"
            .toByteArray(Charsets.US_ASCII)
        assertArrayEquals(
            le32(0x4e584e43) + le32(0x01000001) + le32(0x00100000) + le32(banner.size.toLong()) +
                le32(byteSum(banner)) + le32(0x4e584e43L xor 0xffffffffL) + banner,
            cnxn.get(),
        )
        assertArrayEquals(
            le32(0x534c5453) + le32(0x01000000) + le32(0) + le32(0) + le32(0) + le32(0x534c5453L xor 0xffffffffL),
            stls.get(),
        )
        val service = "exec:echo hi\u0000".toByteArray(Charsets.UTF_8)
        assertEquals("the first stream's local id", 1L, openArg0.get())
        assertArrayEquals(
            le32(0x4e45504f) + le32(1) + le32(0) + le32(service.size.toLong()) + le32(byteSum(service)) +
                le32(0x4e45504fL xor 0xffffffffL) + service,
            open.get(),
        )
    }

    private companion object {
        const val A_CNXN = 0x4e584e43L
        const val A_STLS = 0x534c5453L
        const val A_VERSION = 0x01000001L
        const val A_STLS_VERSION = 0x01000000L
        const val MAX_PAYLOAD = 1024L * 1024L

        fun le32(value: Long): ByteArray = byteArrayOf(
            (value and 0xff).toByte(),
            ((value shr 8) and 0xff).toByte(),
            ((value shr 16) and 0xff).toByte(),
            ((value shr 24) and 0xff).toByte(),
        )

        fun le32At(bytes: ByteArray, offset: Int): Long =
            (0 until 4).fold(0L) { acc, i -> acc or ((bytes[offset + i].toLong() and 0xff) shl (8 * i)) }

        fun byteSum(bytes: ByteArray): Long = bytes.fold(0L) { acc, b -> acc + (b.toLong() and 0xff) }

        fun message(command: Long, arg0: Long, arg1: Long, payload: ByteArray): ByteArray =
            le32(command) + le32(arg0) + le32(arg1) + le32(payload.size.toLong()) + le32(byteSum(payload)) +
                le32(command xor 0xffffffffL) + payload

        /** One whole message, header and payload, exactly as it arrived. */
        fun readMessage(input: DataInputStream): ByteArray {
            val header = ByteArray(24).also(input::readFully)
            val length = le32At(header, 12).toInt()
            return header + ByteArray(length).also(input::readFully)
        }

        /** RFC 5869 with a zero salt of HashLen bytes, one block: the 16-byte AES key. */
        fun specHkdf16(ikm: ByteArray, info: ByteArray): ByteArray {
            val extract = Mac.getInstance("HmacSHA256")
            extract.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
            val prk = extract.doFinal(ikm)
            val expand = Mac.getInstance("HmacSHA256")
            expand.init(SecretKeySpec(prk, "HmacSHA256"))
            expand.update(info)
            expand.update(0x01.toByte())
            return expand.doFinal().copyOf(16)
        }

        fun specSeal(key: ByteArray, nonce: ByteArray, plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            return cipher.doFinal(plain)
        }
    }
}

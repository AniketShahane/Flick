package com.flick.sender.tvsetup

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AdbIdentitiesTest {

    private val pub get() = testIdentity.keyPair.public as RSAPublicKey

    @Test fun keyIsRsa2048WithF4() {
        assertEquals(2048, pub.modulus.bitLength())
        assertEquals(BigInteger.valueOf(65537), pub.publicExponent)
        assertEquals("flick-test", testIdentity.name)
    }

    @Test fun certificateParsesVerifiesAndCarriesTheKey() {
        val cert = testIdentity.certificate
        val reparsed = CertificateFactory.getInstance("X.509")
            .generateCertificate(cert.encoded.inputStream()) as X509Certificate
        reparsed.verify(pub)
        reparsed.checkValidity()
        assertEquals(3, reparsed.version)
        assertEquals("SHA256withRSA", reparsed.sigAlgName)
        assertEquals("CN=adb", reparsed.subjectX500Principal.name)
        assertEquals(reparsed.subjectX500Principal, reparsed.issuerX500Principal)
        assertTrue(reparsed.serialNumber.signum() > 0)
        assertArrayEquals(pub.encoded, reparsed.publicKey.encoded)
        val now = System.currentTimeMillis()
        assertTrue(reparsed.notBefore.time < now && reparsed.notAfter.time > now + 300L * 86_400_000)
    }

    @Test fun derLengthsAndOidsEncodeCanonically() {
        assertArrayEquals(byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), Der.oid("2.5.4.3"))
        assertEquals(
            "06092a864886f70d01010b",
            hex(Der.oid("1.2.840.113549.1.1.11")),
        )
        assertEquals("047f", hex(Der.tlv(0x04, ByteArray(0x7f))).take(4))
        assertEquals("048180", hex(Der.tlv(0x04, ByteArray(0x80))).take(6))
        assertEquals("04820100", hex(Der.tlv(0x04, ByteArray(0x100))).take(8))
        assertEquals("020100", hex(Der.integer(BigInteger.ZERO)))
        assertEquals("02020080", hex(Der.integer(BigInteger.valueOf(128))))
    }

    @Test fun adbStructHasTheDocumentedLayout() {
        val struct = adbPublicKey(pub)
        assertEquals(524, struct.size)
        val b = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, b.getInt(0))

        val n = pub.modulus
        val n0inv = b.getInt(4).toLong() and 0xffffffffL
        val r32 = BigInteger.ONE.shiftLeft(32)
        assertEquals(r32 - BigInteger.ONE, n.mod(r32).multiply(BigInteger.valueOf(n0inv)).mod(r32))

        assertEquals(n, le(struct, 8, 256))
        assertEquals(BigInteger.ONE.shiftLeft(2048).pow(2).mod(n), le(struct, 264, 256))
        assertEquals(65537, b.getInt(520))
    }

    @Test fun keyLineRoundTripsToTheSameKey() {
        val line = adbPublicKeyLine(pub, "flick-test")
        assertEquals(0, line.last().toInt())
        val text = String(line, 0, line.size - 1, Charsets.UTF_8)
        val (b64, name) = text.split(' ', limit = 2)
        assertEquals("flick-test", name)
        val struct = Base64.getDecoder().decode(b64)
        assertArrayEquals(adbPublicKey(pub), struct)
        assertEquals(pub.modulus, le(struct, 8, 256))
        assertEquals(pub.publicExponent.toInt(), ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN).getInt(520))
        assertEquals(4 * ((524 + 2) / 3), b64.length)
    }

    @Test fun keyLineRefusesNamesThatWouldBreakAdbKeys() {
        for (bad in listOf("", "a\nb", "a\u0000b", "x".repeat(65))) {
            try {
                adbPublicKeyLine(pub, bad)
                fail("accepted ${bad.length}-char name")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun identitiesAreFresh() {
        val other = newAdbIdentity("flick-test")
        assertTrue((other.keyPair.public as RSAPublicKey).modulus != pub.modulus)
        assertTrue(other.certificate.serialNumber != testIdentity.certificate.serialNumber)
    }

    private fun le(b: ByteArray, offset: Int, len: Int) =
        BigInteger(1, b.copyOfRange(offset, offset + len).reversedArray())
}

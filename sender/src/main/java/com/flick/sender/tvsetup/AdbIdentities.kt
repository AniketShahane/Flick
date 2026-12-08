package com.flick.sender.tvsetup

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAKeyGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val CERT_COMMON_NAME = "adb"
private const val DAY_MS = 24L * 60 * 60 * 1000

/** A fresh RSA-2048 identity with a self-signed certificate; [name] is what the TV lists for this key. */
fun newAdbIdentity(name: String): AdbIdentity {
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
    val keyPair = generator.generateKeyPair()
    return AdbIdentity(keyPair, selfSignedCertificate(keyPair, System.currentTimeMillis()), name)
}

internal fun selfSignedCertificate(keyPair: KeyPair, nowMs: Long): X509Certificate {
    val serialBytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
    serialBytes[0] = (serialBytes[0].toInt() and 0x7f or 0x01).toByte()
    val name = Der.sequence(
        Der.set(Der.sequence(Der.oid(OID_COMMON_NAME), Der.utf8(CERT_COMMON_NAME))),
    )
    val algorithm = Der.sequence(Der.oid(OID_SHA256_WITH_RSA), Der.NULL)
    val tbs = Der.sequence(
        Der.explicit(0, Der.integer(BigInteger.valueOf(2))),
        Der.integer(BigInteger(1, serialBytes)),
        algorithm,
        name,
        Der.sequence(Der.utcTime(nowMs - DAY_MS), Der.utcTime(nowMs + 365 * DAY_MS)),
        name,
        keyPair.public.encoded,
    )
    val signer = Signature.getInstance("SHA256withRSA")
    signer.initSign(keyPair.private)
    signer.update(tbs)
    val certificate = Der.sequence(tbs, algorithm, Der.bitString(signer.sign()))
    return CertificateFactory.getInstance("X.509")
        .generateCertificate(certificate.inputStream()) as X509Certificate
}

private const val OID_COMMON_NAME = "2.5.4.3"
private const val OID_SHA256_WITH_RSA = "1.2.840.113549.1.1.11"

/** The handful of DER encodings a self-signed certificate needs. */
internal object Der {
    val NULL = byteArrayOf(0x05, 0x00)

    fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val n = content.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xff) }
            else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xff); out.write(n and 0xff) }
        }
        out.write(content)
        return out.toByteArray()
    }

    fun sequence(vararg parts: ByteArray): ByteArray = tlv(0x30, concat(parts))

    fun set(vararg parts: ByteArray): ByteArray = tlv(0x31, concat(parts))

    fun explicit(tagNumber: Int, inner: ByteArray): ByteArray = tlv(0xa0 or tagNumber, inner)

    fun integer(v: BigInteger): ByteArray = tlv(0x02, v.toByteArray())

    fun bitString(bytes: ByteArray): ByteArray = tlv(0x03, byteArrayOf(0) + bytes)

    fun utf8(s: String): ByteArray = tlv(0x0c, s.toByteArray(Charsets.UTF_8))

    /** UTCTime is valid for years up to 2049; a certificate from this code never reaches that. */
    fun utcTime(ms: Long): ByteArray {
        val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(0x17, format.format(Date(ms)).toByteArray(Charsets.US_ASCII))
    }

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((arcs[0] * 40 + arcs[1]).toInt())
        for (arc in arcs.drop(2)) {
            val groups = ArrayList<Int>()
            var v = arc
            do {
                groups.add((v and 0x7f).toInt())
                v = v ushr 7
            } while (v != 0L)
            for (i in groups.indices.reversed()) out.write(if (i > 0) groups[i] or 0x80 else groups[i])
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun concat(parts: Array<out ByteArray>): ByteArray {
        val out = ByteArrayOutputStream(parts.sumOf { it.size })
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }
}

internal const val ADB_PUBKEY_MODULUS_BYTES = 256
internal const val ADB_PUBKEY_STRUCT_BYTES = 3 * 4 + 2 * ADB_PUBKEY_MODULUS_BYTES

/**
 * adb's `RSAPublicKey` struct (android_pubkey.cpp): modulus_size_words, n0inv = -1/n mod 2^32,
 * modulus LE, rr = (2^2048)^2 mod n LE, exponent — every field little-endian.
 */
fun adbPublicKey(pub: RSAPublicKey): ByteArray {
    val n = pub.modulus
    require(n.bitLength() == 2048) { "adb keys are RSA-2048" }
    val out = ByteArray(ADB_PUBKEY_STRUCT_BYTES)
    putIntLe(out, 0, ADB_PUBKEY_MODULUS_BYTES / 4)
    val r32 = BigInteger.ONE.shiftLeft(32)
    val n0inv = r32 - n.mod(r32).modInverse(r32)
    putIntLe(out, 4, n0inv.toLong().toInt())
    putLe(out, 8, n)
    putLe(out, 8 + ADB_PUBKEY_MODULUS_BYTES, BigInteger.ONE.shiftLeft(4096).mod(n))
    putIntLe(out, 8 + 2 * ADB_PUBKEY_MODULUS_BYTES, pub.publicExponent.toInt())
    return out
}

/** `<base64 struct> <name>\0`, the form adbd stores in adb_keys and expects in pairing PeerInfo. */
fun adbPublicKeyLine(pub: RSAPublicKey, name: String): ByteArray {
    // adbd appends this line to adb_keys, one key per line.
    require(name.length in 1..64 && name.none { it.isISOControl() }) { "bad key name" }
    return (Base64.getEncoder().encodeToString(adbPublicKey(pub)) + " " + name + "\u0000").toByteArray(Charsets.UTF_8)
}

private fun putIntLe(out: ByteArray, offset: Int, v: Int) {
    for (i in 0 until 4) out[offset + i] = (v ushr (8 * i)).toByte()
}

private fun putLe(out: ByteArray, offset: Int, v: BigInteger) {
    val be = v.toByteArray()
    for (i in 0 until minOf(ADB_PUBKEY_MODULUS_BYTES, be.size)) out[offset + i] = be[be.size - 1 - i]
}

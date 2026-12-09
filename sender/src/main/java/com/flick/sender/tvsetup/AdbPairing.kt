package com.flick.sender.tvsetup

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.interfaces.RSAPublicKey
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The client side of `adb pair` (adb's pairing_connection.cpp and pairing_auth.cpp). */
object AdbPairing {
    // Short, because setup tries every open port on the TV and only one of them is the pairing
    // server, which answers each step at once.
    const val CONNECT_TIMEOUT_MS = 5_000
    const val READ_TIMEOUT_MS = 6_000

    internal const val EKM_LABEL = "adb-label\u0000"
    internal const val EKM_LENGTH = 64
    internal val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
    internal val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)

    internal const val HEADER_VERSION = 1
    internal const val HEADER_SIZE = 6
    internal const val TYPE_SPAKE2_MSG = 0
    internal const val TYPE_PEER_INFO = 1
    internal const val PEER_INFO_SIZE = 8192
    internal const val MAX_PAYLOAD = 2 * PEER_INFO_SIZE
    internal const val PEER_INFO_RSA_PUB_KEY = 0

    private val CODE = Regex("[0-9]{6}")

    /** Pairs [identity] with the pairing service at [endpoint] using the 6-digit [code]. Blocking. */
    fun pair(
        endpoint: AdbEndpoint,
        code: String,
        identity: AdbIdentity,
        tls: AdbTls,
        connect: (AdbEndpoint) -> Socket = { openAdbSocket(it, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS) },
    ): PairOutcome {
        if (!CODE.matches(code)) return PairOutcome.Failed("bad_code")
        val peerInfo = try {
            peerInfoOf(identity)
        } catch (_: IllegalArgumentException) {
            return PairOutcome.Failed("bad_identity")
        }

        val socket = try {
            connect(endpoint)
        } catch (e: IOException) {
            return PairOutcome.Failed("connect", e)
        }
        var connection: AdbTlsConnection? = null
        try {
            connection = try {
                tls.upgrade(socket, identity)
            } catch (e: IOException) {
                return PairOutcome.Failed("tls", e)
            }
            return exchange(connection, code, peerInfo)
        } catch (e: SocketTimeoutException) {
            return PairOutcome.Failed("timeout", e)
        } catch (e: IOException) {
            return PairOutcome.Failed("io", e)
        } catch (e: GeneralSecurityException) {
            return PairOutcome.Failed("crypto", e)
        } finally {
            peerInfo.fill(0)
            closeQuietly(connection)
            closeQuietly(socket)
        }
    }

    private class Failure(val token: String) : Exception(token)

    private fun exchange(connection: AdbTlsConnection, code: String, peerInfo: ByteArray): PairOutcome {
        val input = DataInputStream(connection.input)
        val output = connection.output

        val ekm = connection.exportKeyingMaterial(EKM_LABEL, EKM_LENGTH)
        if (ekm.size != EKM_LENGTH) return PairOutcome.Failed("ekm")
        // The keying material binds the PAKE to this TLS session, so a relay cannot splice it.
        val password = code.toByteArray(Charsets.US_ASCII) + ekm
        ekm.fill(0)
        val spake = Spake2(Spake2.Role.Alice, CLIENT_NAME, SERVER_NAME)
        val ourMessage = spake.generateMessage(password)
        password.fill(0)

        var cipher: PairingCipher? = null
        try {
            writePacket(output, TYPE_SPAKE2_MSG, ourMessage)
            val theirMessage = readPacket(input, TYPE_SPAKE2_MSG)
            // Setup offers this exchange to every open port; one that echoes bytes would agree on the key.
            if (theirMessage.contentEquals(ourMessage)) return PairOutcome.Failed("echo")
            val keyMaterial = spake.processMessage(theirMessage) ?: return PairOutcome.Failed("spake2")
            cipher = PairingCipher(keyMaterial)
            keyMaterial.fill(0)

            writePacket(output, TYPE_PEER_INFO, cipher.encrypt(peerInfo))
            // adbd sends its PeerInfo before reading ours, so a wrong code shows up as a tag
            // failure below; a connection that breaks while reading it is a network loss.
            val theirPeerInfo = readPacket(input, TYPE_PEER_INFO)
            val plain = try {
                cipher.decrypt(theirPeerInfo)
            } catch (_: AEADBadTagException) {
                return PairOutcome.WrongCode
            }
            if (plain.size != PEER_INFO_SIZE) return PairOutcome.Failed("peer_info_size")
            plain.fill(0)
            return PairOutcome.Paired
        } catch (f: Failure) {
            return PairOutcome.Failed(f.token)
        } finally {
            cipher?.destroy()
        }
    }

    internal fun peerInfoOf(identity: AdbIdentity): ByteArray {
        val line = adbPublicKeyLine(identity.keyPair.public as RSAPublicKey, identity.name)
        require(line.size <= PEER_INFO_SIZE - 1)
        val info = ByteArray(PEER_INFO_SIZE)
        info[0] = PEER_INFO_RSA_PUB_KEY.toByte()
        line.copyInto(info, 1)
        return info
    }

    internal fun writePacket(output: OutputStream, type: Int, payload: ByteArray) {
        val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
            .put(HEADER_VERSION.toByte()).put(type.toByte()).putInt(payload.size).array()
        output.write(header + payload)
        output.flush()
    }

    private fun readPacket(input: DataInputStream, expectedType: Int): ByteArray {
        val header = ByteArray(HEADER_SIZE)
        input.readFully(header)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val version = buffer.get().toInt() and 0xff
        val type = buffer.get().toInt() and 0xff
        val size = buffer.getInt()
        if (version != HEADER_VERSION) throw Failure("header_version")
        if (type != TYPE_SPAKE2_MSG && type != TYPE_PEER_INFO) throw Failure("header_type")
        if (size <= 0 || size > MAX_PAYLOAD) throw Failure("header_size")
        if (type != expectedType) throw Failure("unexpected_packet")
        val payload = ByteArray(size)
        input.readFully(payload)
        return payload
    }
}

/**
 * adb pairing's AES-128-GCM: key = HKDF-SHA256(SPAKE2 key, no salt, fixed info), and a 12-byte
 * IV holding a per-direction 64-bit little-endian message counter.
 */
internal class PairingCipher(keyMaterial: ByteArray) {
    private val key = hkdfSha256(keyMaterial, null, INFO, 16)
    private var encryptCounter = 0L
    private var decryptCounter = 0L

    fun encrypt(plain: ByteArray): ByteArray = run(Cipher.ENCRYPT_MODE, encryptCounter++, plain)

    fun decrypt(sealed: ByteArray): ByteArray = run(Cipher.DECRYPT_MODE, decryptCounter++, sealed)

    fun destroy() = key.fill(0)

    private fun run(mode: Int, counter: Long, data: ByteArray): ByteArray {
        val iv = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(counter).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(data)
    }

    companion object {
        private val INFO = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII)
    }
}

/** RFC 5869 HKDF with HMAC-SHA256; a null [salt] means HashLen zero bytes. */
internal fun hkdfSha256(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray {
    require(length in 1..255 * 32)
    val extract = Mac.getInstance("HmacSHA256")
    extract.init(SecretKeySpec(if (salt == null || salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
    val prk = extract.doFinal(ikm)
    val expand = Mac.getInstance("HmacSHA256")
    expand.init(SecretKeySpec(prk, "HmacSHA256"))
    val out = ByteArray(length)
    var previous = ByteArray(0)
    var offset = 0
    var counter = 1
    while (offset < length) {
        expand.update(previous)
        expand.update(info)
        expand.update(counter.toByte())
        previous = expand.doFinal()
        val n = minOf(previous.size, length - offset)
        previous.copyInto(out, offset, 0, n)
        offset += n
        counter++
    }
    prk.fill(0)
    previous.fill(0)
    return out
}

/**
 * A plain TCP socket to [endpoint] with Nagle off, a bounded connect and a read timeout.
 * [onCreated] sees the socket before the connect blocks.
 */
internal fun openAdbSocket(
    endpoint: AdbEndpoint,
    connectTimeoutMs: Int,
    readTimeoutMs: Int,
    onCreated: (Socket) -> Unit = {},
): Socket {
    val socket = Socket()
    try {
        onCreated(socket)
        socket.tcpNoDelay = true
        socket.soTimeout = readTimeoutMs
        socket.connect(InetSocketAddress(endpoint.host, endpoint.port), connectTimeoutMs)
        return socket
    } catch (e: IOException) {
        try { socket.close() } catch (_: IOException) {}
        throw e
    }
}

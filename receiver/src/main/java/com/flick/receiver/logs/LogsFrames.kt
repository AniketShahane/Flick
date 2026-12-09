package com.flick.receiver.logs

import com.flick.receiver.library.LibraryWire
import com.flick.receiver.net.StrictJson
import com.flick.receiver.net.StrictJsonValue
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The TV's half of logs channel v1. `docs/design/logs-channel.md` is the contract; the §10
 * fixtures pin the transcript.
 */
object LogsWire {
    const val VERSION = 1L
    const val MAX_FRAME_BYTES = 16 * 1024

    /** §5.3: the most `rawSize` and `size` may each be. */
    const val MAX_REPORT_BYTES = 4 * 1024 * 1024
}

object LogsAuth {
    private const val LABEL = "Flick-Logs-V1"
    private val nonceShape = Regex("[A-Za-z0-9_-]{22}")
    private val proofShape = Regex("[A-Za-z0-9_-]{43}")

    fun nonce(value: String?): Boolean = value != null && nonceShape.matches(value)

    fun proofValue(value: String?): Boolean = value != null && proofShape.matches(value)

    fun randomNonce(random: SecureRandom = SecureRandom()): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))

    /** §5.2: each field as a four-byte big-endian length, then its UTF-8 bytes. */
    fun transcript(
        role: String, tvId: String, keyId: String, clientNonce: String, serverNonce: String,
        peerIp: String, serverHost: String, serverPort: Int,
    ): ByteArray {
        val fields = listOf(
            LABEL, role, LogsWire.VERSION.toString(), tvId, keyId, clientNonce, serverNonce,
            peerIp, serverHost, serverPort.toString(),
        )
        val out = ByteArrayOutputStream()
        fields.forEach { field ->
            val bytes = field.toByteArray(StandardCharsets.UTF_8)
            out.write(ByteBuffer.allocate(4).putInt(bytes.size).array())
            out.write(bytes)
        }
        return out.toByteArray()
    }

    /** [role] is `client` for the phone's `logProof` and `server` for the TV's `logReady`. */
    fun proof(
        key: String, role: String, tvId: String, keyId: String, clientNonce: String, serverNonce: String,
        peerIp: String, serverHost: String, serverPort: Int,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Base64.getUrlDecoder().decode(key), "HmacSHA256"))
        val digest = mac.doFinal(transcript(role, tvId, keyId, clientNonce, serverNonce, peerIp, serverHost, serverPort))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun constantTimeEquals(expected: String, actual: String): Boolean =
        MessageDigest.isEqual(expected.toByteArray(StandardCharsets.US_ASCII), actual.toByteArray(StandardCharsets.US_ASCII))
}

/** Text frames the phone sends, as the TV reads them. */
sealed interface LogsPhoneFrame {
    data class Hello(val tvId: String, val keyId: String, val clientNonce: String) : LogsPhoneFrame
    data class Proof(val clientNonce: String, val serverNonce: String, val proof: String) : LogsPhoneFrame
    data object Request : LogsPhoneFrame

    /** A well-formed frame of a type the TV sends, never the phone: out of place wherever it arrives. */
    data class OutOfPlace(val type: String) : LogsPhoneFrame

    /** A type this TV does not know (§5.4). */
    data class Unknown(val type: String) : LogsPhoneFrame

    /** A known type with a bad field or a `v` other than 1, or not one JSON object. */
    data object Malformed : LogsPhoneFrame

    companion object {
        private val PhoneTypes = setOf("logHello", "logProof", "logRequest")
        private val TvTypes = setOf("logChallenge", "logReady", "logDenied", "logBegin", "logEnd", "logFailed")

        fun parse(text: String): LogsPhoneFrame {
            if (text.toByteArray(StandardCharsets.UTF_8).size > LogsWire.MAX_FRAME_BYTES) return Malformed
            val o = StrictJson.objectOnly(text) ?: return Malformed
            val type = o.text("t") ?: return Malformed
            if (type !in PhoneTypes && type !in TvTypes) return Unknown(type)
            if (o.whole("v") != LogsWire.VERSION) return Malformed
            return when (type) {
                "logHello" -> {
                    val tvId = o.text("tvId")?.takeIf(LogsAuth::nonce)
                    val keyId = o.text("keyId")?.takeIf(LogsAuth::nonce)
                    val client = o.text("clientNonce")?.takeIf(LogsAuth::nonce)
                    if (tvId == null || keyId == null || client == null) Malformed else Hello(tvId, keyId, client)
                }
                "logProof" -> {
                    val client = o.text("clientNonce")?.takeIf(LogsAuth::nonce)
                    val server = o.text("serverNonce")?.takeIf(LogsAuth::nonce)
                    val proof = o.text("proof")?.takeIf(LogsAuth::proofValue)
                    if (client == null || server == null || proof == null) Malformed else Proof(client, server, proof)
                }
                "logRequest" -> Request
                else -> OutOfPlace(type)
            }
        }

        private fun StrictJsonValue.Obj.text(key: String): String? = (fields[key] as? StrictJsonValue.Str)?.value

        private fun StrictJsonValue.Obj.whole(key: String): Long? =
            (fields[key] as? StrictJsonValue.Num)?.token?.let(LibraryWire::integer)
    }
}

/** Frames the TV sends. */
object LogsFrames {
    private const val V = LogsWire.VERSION

    fun challenge(
        tvId: String, keyId: String, clientNonce: String, serverNonce: String,
        peerIp: String, serverHost: String, serverPort: Int,
    ): String = Json().str("t", "logChallenge").num("v", V).str("tvId", tvId).str("keyId", keyId)
        .str("clientNonce", clientNonce).str("serverNonce", serverNonce).str("peerIp", peerIp)
        .str("serverHost", serverHost).num("serverPort", serverPort.toLong()).build()

    fun ready(serverNonce: String, proof: String): String =
        Json().str("t", "logReady").num("v", V).str("serverNonce", serverNonce).str("proof", proof).build()

    fun denied(): String = Json().str("t", "logDenied").num("v", V).build()

    fun begin(versionCode: Long, versionName: String, nowMs: Long, size: Long, rawSize: Long, sha256: String): String =
        Json().str("t", "logBegin").num("v", V).num("versionCode", versionCode).str("versionName", versionName)
            .num("nowMs", nowMs).num("size", size).num("rawSize", rawSize).str("sha256", sha256).build()

    fun end(): String = Json().str("t", "logEnd").num("v", V).build()

    fun failed(): String = Json().str("t", "logFailed").num("v", V).build()

    /** One flat object in field order, with JSON string escaping. */
    private class Json {
        private val out = StringBuilder("{")
        private var first = true

        fun str(key: String, value: String): Json = field(key) { quote(value) }

        fun num(key: String, value: Long): Json = field(key) { out.append(value) }

        fun build(): String = out.append('}').toString()

        private inline fun field(key: String, value: () -> Unit): Json {
            if (!first) out.append(',')
            first = false
            quote(key)
            out.append(':')
            value()
            return this
        }

        private fun quote(value: String) {
            out.append('"')
            for (c in value) {
                when {
                    c == '"' -> out.append("\\\"")
                    c == '\\' -> out.append("\\\\")
                    c.code < 0x20 -> out.append("\\u").append(String.format("%04x", c.code))
                    else -> out.append(c)
                }
            }
            out.append('"')
        }
    }
}

/**
 * The TV's half of the logs handshake (§5.2, step for step update channel §3), one instance
 * per socket. Pure: the server sends what [onFrame] returns and closes on [Step.Deny] and
 * [Step.Violation]. A denial changes nothing in the pairing store.
 */
class LogsHandshake(
    private val tvId: String,
    private val peerIp: String,
    private val serverHost: String,
    private val serverPort: Int,
    private val findKey: (tvId: String, keyId: String) -> String?,
    private val newNonce: () -> String,
) {
    sealed interface Step {
        data class Reply(val frame: String) : Step

        /** Send `logDenied`, then close 1008. */
        data object Deny : Step

        /** Close 1008 without a word: the frame was malformed or out of place. */
        data object Violation : Step

        /** An unknown type; the six-second deadline still bounds the handshake. */
        data object Ignore : Step

        /** Proven. [readyFrame] is the `logReady` to send. */
        data class Authenticated(val keyId: String, val readyFrame: String) : Step
    }

    private class Challenge(val keyId: String, val key: String, val clientNonce: String, val serverNonce: String)

    private var helloSeen = false
    private var challenge: Challenge? = null
    private var finished = false
    private var ignored = 0

    fun onFrame(frame: LogsPhoneFrame): Step {
        if (finished) return Step.Violation
        return when (frame) {
            is LogsPhoneFrame.Hello -> hello(frame)
            is LogsPhoneFrame.Proof -> proof(frame)
            is LogsPhoneFrame.Unknown -> if (++ignored >= MAX_IGNORED) finish(Step.Violation) else Step.Ignore
            else -> finish(Step.Violation)
        }
    }

    private fun hello(frame: LogsPhoneFrame.Hello): Step {
        if (helloSeen) return finish(Step.Deny)
        helloSeen = true
        if (frame.tvId != tvId) return finish(Step.Deny)
        val key = findKey(frame.tvId, frame.keyId) ?: return finish(Step.Deny)
        val serverNonce = newNonce()
        challenge = Challenge(frame.keyId, key, frame.clientNonce, serverNonce)
        return Step.Reply(
            LogsFrames.challenge(tvId, frame.keyId, frame.clientNonce, serverNonce, peerIp, serverHost, serverPort),
        )
    }

    private fun proof(frame: LogsPhoneFrame.Proof): Step {
        // Consumed before anything is compared: one proof per challenge, whatever was wrong with it.
        val issued = challenge ?: return finish(Step.Deny)
        challenge = null
        if (frame.clientNonce != issued.clientNonce || frame.serverNonce != issued.serverNonce) return finish(Step.Deny)
        val expected = runCatching {
            LogsAuth.proof(issued.key, "client", tvId, issued.keyId, issued.clientNonce, issued.serverNonce, peerIp, serverHost, serverPort)
        }.getOrNull() ?: return finish(Step.Deny)
        if (!LogsAuth.constantTimeEquals(expected, frame.proof)) return finish(Step.Deny)
        val server = LogsAuth.proof(issued.key, "server", tvId, issued.keyId, issued.clientNonce, issued.serverNonce, peerIp, serverHost, serverPort)
        return finish(Step.Authenticated(issued.keyId, LogsFrames.ready(issued.serverNonce, server)))
    }

    private fun finish(step: Step): Step {
        finished = true
        challenge = null
        return step
    }

    companion object {
        /** The third ignored frame before authentication closes the socket. */
        const val MAX_IGNORED = 3
    }
}

/** §5.1 and §5.3 limits. */
object LogsLimits {
    const val MAX_PREAUTH_CONNECTIONS = 2
    const val MAX_PREAUTH_CONNECTIONS_PER_PEER = 1
    const val MAX_SESSIONS = 2
    const val AUTH_TIMEOUT_MS = 6_000L
    const val REQUEST_TO_END_MS = 30_000L
}

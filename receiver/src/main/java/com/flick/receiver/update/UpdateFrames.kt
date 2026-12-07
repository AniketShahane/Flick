package com.flick.receiver.update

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
 * The TV's half of update channel v1. `docs/design/update-channel.md` is the contract, frozen
 * for as long as either app ships; the §11 fixtures pin the transcript.
 */
object UpdateWire {
    const val VERSION = 1L
    const val MAX_FRAME_BYTES = 16 * 1024
    const val MAX_SIZE = 268_435_456L
    const val MAX_VERSION_NAME = 64
}

object UpdateAuth {
    private const val LABEL = "Flick-Update-V1"
    private val nonceShape = Regex("[A-Za-z0-9_-]{22}")
    private val proofShape = Regex("[A-Za-z0-9_-]{43}")

    fun nonce(value: String?): Boolean = value != null && nonceShape.matches(value)

    fun proofValue(value: String?): Boolean = value != null && proofShape.matches(value)

    fun randomNonce(random: SecureRandom = SecureRandom()): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))

    /** §3: each field as a four-byte big-endian length, then its UTF-8 bytes. */
    fun transcript(
        role: String, tvId: String, keyId: String, clientNonce: String, serverNonce: String,
        peerIp: String, serverHost: String, serverPort: Int,
    ): ByteArray {
        val fields = listOf(
            LABEL, role, UpdateWire.VERSION.toString(), tvId, keyId, clientNonce, serverNonce,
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

    /** [role] is `client` for the phone's `updProof` and `server` for the TV's `updReady`. */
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

/** §5 `updRefused` reasons, in the order the TV checks them. */
enum class UpdateRefusal(val wire: String) {
    BUSY("busy"),
    NOT_NEWER("not_newer"),
    TOO_LARGE("too_large"),
    STORAGE("storage"),
    NOT_OPEN("not_open"),
    INSTALL_BLOCKED("install_blocked"),
}

/** §7 `updFailed` reasons. */
enum class UpdateFailure(val wire: String) {
    HASH("hash"),
    PARSE("parse"),
    PACKAGE("package"),
    SIGNATURE("signature"),
    VERSION("version"),
    STORAGE("storage"),
    TIMEOUT("timeout"),
    CANCELLED("cancelled"),
    INSTALL("install"),
}

data class UpdateOffer(val versionCode: Long, val versionName: String, val size: Long, val sha256: String)

/** Text frames the phone sends, as the TV reads them. */
sealed interface UpdatePhoneFrame {
    data class Hello(val tvId: String, val keyId: String, val clientNonce: String) : UpdatePhoneFrame
    data class Proof(val clientNonce: String, val serverNonce: String, val proof: String) : UpdatePhoneFrame
    data class Offer(val offer: UpdateOffer) : UpdatePhoneFrame
    data object Cancel : UpdatePhoneFrame

    /** A well-formed frame of a type the TV sends, never the phone: out of place wherever it arrives. */
    data class OutOfPlace(val type: String) : UpdatePhoneFrame

    /** A type this TV does not know (§10). */
    data class Unknown(val type: String) : UpdatePhoneFrame

    /** A known type with a bad field or a `v` other than 1, or not one JSON object. */
    data object Malformed : UpdatePhoneFrame

    companion object {
        private val Sha256Hex = Regex("[0-9a-f]{64}")

        private val PhoneTypes = setOf("updHello", "updProof", "updOffer", "updCancel")
        private val TvTypes = setOf(
            "updChallenge", "updReady", "updDenied", "updStatus", "updAccept", "updRefused",
            "updInstalling", "updConfirm", "updFailed",
        )

        fun parse(text: String): UpdatePhoneFrame {
            if (text.toByteArray(StandardCharsets.UTF_8).size > UpdateWire.MAX_FRAME_BYTES) return Malformed
            val o = StrictJson.objectOnly(text) ?: return Malformed
            val type = o.text("t") ?: return Malformed
            val known = type in PhoneTypes || type in TvTypes
            if (!known) return Unknown(type)
            if (o.whole("v") != UpdateWire.VERSION) return Malformed
            return when (type) {
                "updHello" -> {
                    val tvId = o.text("tvId")?.takeIf(UpdateAuth::nonce)
                    val keyId = o.text("keyId")?.takeIf(UpdateAuth::nonce)
                    val client = o.text("clientNonce")?.takeIf(UpdateAuth::nonce)
                    if (tvId == null || keyId == null || client == null) Malformed else Hello(tvId, keyId, client)
                }
                "updProof" -> {
                    val client = o.text("clientNonce")?.takeIf(UpdateAuth::nonce)
                    val server = o.text("serverNonce")?.takeIf(UpdateAuth::nonce)
                    val proof = o.text("proof")?.takeIf(UpdateAuth::proofValue)
                    if (client == null || server == null || proof == null) Malformed else Proof(client, server, proof)
                }
                "updOffer" -> {
                    // A size out of range is a refusal (§5 too_large), not a malformed frame.
                    val versionCode = o.whole("versionCode")
                    val versionName = o.text("versionName")?.takeIf(::versionName)
                    val size = o.whole("size")
                    val sha256 = o.text("sha256")?.takeIf { Sha256Hex.matches(it) }
                    if (versionCode == null || versionName == null || size == null || sha256 == null) {
                        Malformed
                    } else {
                        Offer(UpdateOffer(versionCode, versionName, size, sha256))
                    }
                }
                "updCancel" -> Cancel
                else -> OutOfPlace(type)
            }
        }

        /** §4: 1–64 printable ASCII characters. */
        fun versionName(value: String): Boolean =
            value.length in 1..UpdateWire.MAX_VERSION_NAME && value.all { it.code in 0x20..0x7e }

        private fun StrictJsonValue.Obj.text(key: String): String? = (fields[key] as? StrictJsonValue.Str)?.value

        private fun StrictJsonValue.Obj.whole(key: String): Long? =
            (fields[key] as? StrictJsonValue.Num)?.token?.let(LibraryWire::integer)
    }
}

/** Frames the TV sends. */
object UpdateFrames {
    private const val V = UpdateWire.VERSION

    fun challenge(
        tvId: String, keyId: String, clientNonce: String, serverNonce: String,
        peerIp: String, serverHost: String, serverPort: Int,
    ): String = Json().str("t", "updChallenge").num("v", V).str("tvId", tvId).str("keyId", keyId)
        .str("clientNonce", clientNonce).str("serverNonce", serverNonce).str("peerIp", peerIp)
        .str("serverHost", serverHost).num("serverPort", serverPort.toLong()).build()

    fun ready(serverNonce: String, proof: String): String =
        Json().str("t", "updReady").num("v", V).str("serverNonce", serverNonce).str("proof", proof).build()

    fun denied(): String = Json().str("t", "updDenied").num("v", V).build()

    fun status(versionCode: Long, versionName: String, installAllowed: Boolean, busy: Boolean): String =
        Json().str("t", "updStatus").num("v", V).num("versionCode", versionCode).str("versionName", versionName)
            .bool("installAllowed", installAllowed).bool("busy", busy).build()

    fun accept(): String = Json().str("t", "updAccept").num("v", V).build()

    fun refused(reason: UpdateRefusal): String = Json().str("t", "updRefused").num("v", V).str("reason", reason.wire).build()

    fun installing(): String = Json().str("t", "updInstalling").num("v", V).build()

    fun confirm(): String = Json().str("t", "updConfirm").num("v", V).build()

    fun failed(reason: UpdateFailure): String = Json().str("t", "updFailed").num("v", V).str("reason", reason.wire).build()

    /** One flat object in field order, with JSON string escaping. */
    private class Json {
        private val out = StringBuilder("{")
        private var first = true

        fun str(key: String, value: String): Json = field(key) { quote(value) }

        fun num(key: String, value: Long): Json = field(key) { out.append(value) }

        fun bool(key: String, value: Boolean): Json = field(key) { out.append(value) }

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

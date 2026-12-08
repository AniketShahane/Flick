package com.flick.sender.update

import com.flick.sender.library.LibraryJsonReader
import com.flick.sender.library.LibraryJsonWriter
import com.flick.sender.library.bool
import com.flick.sender.library.long
import com.flick.sender.library.str
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The phone's half of update channel v1. `docs/design/update-channel.md` is the contract and
 * it is frozen: every frame, field, enum and limit here stays as written (§1).
 */
internal object UpdateProtocol {
    const val VERSION = 1
    const val PATH = "/update"
    const val MAX_FRAME_BYTES = 16 * 1024
    const val MAX_APK_BYTES = 268_435_456L
    const val VERSION_NAME_MAX = 64

    private val idShape = Regex("[A-Za-z0-9_-]{22}")
    private val proofShape = Regex("[A-Za-z0-9_-]{43}")
    private val sha256Shape = Regex("[0-9a-f]{64}")
    val ipv4 = Regex("^(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(?:\\.(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}$")

    fun idValue(value: String?): Boolean = value != null && idShape.matches(value)
    fun proofValue(value: String?): Boolean = value != null && proofShape.matches(value)
    fun sha256Value(value: String?): Boolean = value != null && sha256Shape.matches(value)

    /** §4: 1–64 printable ASCII characters. */
    fun versionNameValue(value: String?): Boolean =
        value != null && value.length in 1..VERSION_NAME_MAX && value.all { it in ' '..'~' }

    fun versionCodeValue(value: Long?): Boolean = value != null && value in 1L..Int.MAX_VALUE.toLong()

    fun randomNonce(random: SecureRandom = SecureRandom()): String =
        base64(ByteArray(16).also(random::nextBytes))

    fun utf8Size(text: String): Int = text.toByteArray(StandardCharsets.UTF_8).size

    internal fun base64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/** §3's transcript and proofs. Ids and nonces enter as their text, never decoded; the key is decoded. */
internal object UpdateAuth {
    const val LABEL = "Flick-Update-V1"
    const val CLIENT = "client"
    const val SERVER = "server"

    fun transcript(
        role: String, tvId: String, keyId: String, clientNonce: String, serverNonce: String,
        peerIp: String, serverHost: String, serverPort: Int,
    ): ByteArray {
        val fields = listOf(
            LABEL, role, UpdateProtocol.VERSION.toString(), tvId, keyId, clientNonce, serverNonce,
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

    fun proof(
        key: String, role: String, tvId: String, keyId: String, clientNonce: String, serverNonce: String,
        peerIp: String, serverHost: String, serverPort: Int,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Base64.getUrlDecoder().decode(key), "HmacSHA256"))
        return UpdateProtocol.base64(
            mac.doFinal(transcript(role, tvId, keyId, clientNonce, serverNonce, peerIp, serverHost, serverPort)),
        )
    }

    fun constantTimeEquals(expected: String, actual: String): Boolean =
        MessageDigest.isEqual(expected.toByteArray(StandardCharsets.US_ASCII), actual.toByteArray(StandardCharsets.US_ASCII))
}

/** §5's refusal reasons, exactly as the TV sends them. */
enum class UpdateRefusal(val wire: String) {
    BUSY("busy"),
    NOT_NEWER("not_newer"),
    INSTALL_BLOCKED("install_blocked"),
    TOO_LARGE("too_large"),
    STORAGE("storage"),
    NOT_OPEN("not_open");

    companion object {
        fun of(wire: String?): UpdateRefusal? = entries.firstOrNull { it.wire == wire }
    }
}

/** §6–7's failure reasons, exactly as the TV sends them. */
enum class UpdateFailure(val wire: String) {
    HASH("hash"),
    PARSE("parse"),
    PACKAGE("package"),
    SIGNATURE("signature"),
    VERSION("version"),
    STORAGE("storage"),
    TIMEOUT("timeout"),
    CANCELLED("cancelled"),
    INSTALL("install");

    companion object {
        fun of(wire: String?): UpdateFailure? = entries.firstOrNull { it.wire == wire }
    }
}

/** §4: the build the TV is running and whether it could take one now. */
data class TvBuildStatus(
    val versionCode: Int,
    val versionName: String,
    val installAllowed: Boolean,
    val busy: Boolean,
)

/** Frames the phone sends. */
internal object UpdateFrames {
    private const val V = UpdateProtocol.VERSION

    fun hello(tvId: String, keyId: String, clientNonce: String): String = LibraryJsonWriter()
        .str("t", "updHello").num("v", V).str("tvId", tvId).str("keyId", keyId).str("clientNonce", clientNonce).build()

    fun proof(clientNonce: String, serverNonce: String, proof: String): String = LibraryJsonWriter()
        .str("t", "updProof").num("v", V).str("clientNonce", clientNonce).str("serverNonce", serverNonce)
        .str("proof", proof).build()

    fun offer(manifest: CarriedTvManifest): String = LibraryJsonWriter()
        .str("t", "updOffer").num("v", V).num("versionCode", manifest.versionCode)
        .str("versionName", manifest.versionName).num("size", manifest.size).str("sha256", manifest.sha256).build()

    fun cancel(): String = LibraryJsonWriter().str("t", "updCancel").num("v", V).build()
}

/** Frames the TV sends, as the phone reads them. */
internal sealed interface TvUpdateFrame {
    data class Challenge(
        val tvId: String, val keyId: String, val clientNonce: String, val serverNonce: String,
        val peerIp: String, val serverHost: String, val serverPort: Int,
    ) : TvUpdateFrame

    data class Ready(val serverNonce: String, val proof: String) : TvUpdateFrame
    data object Denied : TvUpdateFrame
    data class Status(val status: TvBuildStatus) : TvUpdateFrame
    data object Accept : TvUpdateFrame
    data class Refused(val reason: UpdateRefusal) : TvUpdateFrame
    data object Installing : TvUpdateFrame
    data object Confirm : TvUpdateFrame
    data class Failed(val reason: UpdateFailure) : TvUpdateFrame

    /** A type this phone does not know: ignored after authentication (§10). */
    data class Unknown(val type: String) : TvUpdateFrame

    /** A known type with a bad field or a `v` other than 1, or not a JSON object: closes with 1008. */
    data object Malformed : TvUpdateFrame

    companion object {
        private val KnownTypes = setOf(
            "updChallenge", "updReady", "updDenied", "updStatus", "updAccept", "updRefused",
            "updInstalling", "updConfirm", "updFailed",
        )

        fun parse(text: String): TvUpdateFrame {
            if (UpdateProtocol.utf8Size(text) > UpdateProtocol.MAX_FRAME_BYTES) return Malformed
            val o = LibraryJsonReader.objectOnly(text) ?: return Malformed
            val type = o.str("t") ?: return Malformed
            val known = type in KnownTypes
            if (o.long("v") != UpdateProtocol.VERSION.toLong()) return if (known) Malformed else Unknown(type)
            return when (type) {
                "updChallenge" -> {
                    val tvId = o.str("tvId")?.takeIf(UpdateProtocol::idValue)
                    val keyId = o.str("keyId")?.takeIf(UpdateProtocol::idValue)
                    val client = o.str("clientNonce")?.takeIf(UpdateProtocol::idValue)
                    val server = o.str("serverNonce")?.takeIf(UpdateProtocol::idValue)
                    val peerIp = o.str("peerIp")?.takeIf(UpdateProtocol.ipv4::matches)
                    val host = o.str("serverHost")?.takeIf(UpdateProtocol.ipv4::matches)
                    val port = o.long("serverPort")?.takeIf { it in 1L..65_535L }?.toInt()
                    if (tvId == null || keyId == null || client == null || server == null ||
                        peerIp == null || host == null || port == null
                    ) Malformed else Challenge(tvId, keyId, client, server, peerIp, host, port)
                }
                "updReady" -> {
                    val server = o.str("serverNonce")?.takeIf(UpdateProtocol::idValue)
                    val proof = o.str("proof")?.takeIf(UpdateProtocol::proofValue)
                    if (server == null || proof == null) Malformed else Ready(server, proof)
                }
                "updDenied" -> Denied
                "updStatus" -> {
                    val code = o.long("versionCode")?.takeIf(UpdateProtocol::versionCodeValue)?.toInt()
                    val name = o.str("versionName")?.takeIf(UpdateProtocol::versionNameValue)
                    val allowed = o.bool("installAllowed")
                    val busy = o.bool("busy")
                    if (code == null || name == null || allowed == null || busy == null) Malformed
                    else Status(TvBuildStatus(code, name, allowed, busy))
                }
                "updAccept" -> Accept
                "updRefused" -> UpdateRefusal.of(o.str("reason"))?.let(::Refused) ?: Malformed
                "updInstalling" -> Installing
                "updConfirm" -> Confirm
                "updFailed" -> UpdateFailure.of(o.str("reason"))?.let(::Failed) ?: Malformed
                else -> Unknown(type)
            }
        }
    }
}

package com.flick.sender.logs

import com.flick.sender.library.LibraryJsonReader
import com.flick.sender.library.LibraryJsonWriter
import com.flick.sender.library.long
import com.flick.sender.library.str
import com.flick.sender.update.UpdateProtocol
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The phone's half of the logs channel. `docs/design/logs-channel.md` §5 is the contract. */
internal object LogsProtocol {
    const val VERSION = 1
    const val PATH = "/logs"
    const val MAX_FRAME_BYTES = 16 * 1024
    const val MAX_BYTES = 4 * 1024 * 1024
}

/** §5.2: update channel §3's transcript under its own label, so neither proof replays on the other channel. */
internal object LogsAuth {
    const val LABEL = "Flick-Logs-V1"
    const val CLIENT = "client"
    const val SERVER = "server"

    fun transcript(
        role: String, tvId: String, keyId: String, clientNonce: String, serverNonce: String,
        peerIp: String, serverHost: String, serverPort: Int,
    ): ByteArray {
        val fields = listOf(
            LABEL, role, LogsProtocol.VERSION.toString(), tvId, keyId, clientNonce, serverNonce,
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

/** Frames the phone sends. */
internal object LogsFrames {
    private const val V = LogsProtocol.VERSION

    fun hello(tvId: String, keyId: String, clientNonce: String): String = LibraryJsonWriter()
        .str("t", "logHello").num("v", V).str("tvId", tvId).str("keyId", keyId).str("clientNonce", clientNonce).build()

    fun proof(clientNonce: String, serverNonce: String, proof: String): String = LibraryJsonWriter()
        .str("t", "logProof").num("v", V).str("clientNonce", clientNonce).str("serverNonce", serverNonce)
        .str("proof", proof).build()

    fun request(): String = LibraryJsonWriter().str("t", "logRequest").num("v", V).build()
}

/** §5.3's `logBegin`: what the TV is about to send. */
internal data class LogBegin(
    val versionCode: Int,
    val versionName: String,
    val nowMs: Long,
    val size: Int,
    val rawSize: Int,
    val sha256: String,
)

/** Frames the TV sends, as the phone reads them. */
internal sealed interface TvLogsFrame {
    data class Challenge(
        val tvId: String, val keyId: String, val clientNonce: String, val serverNonce: String,
        val peerIp: String, val serverHost: String, val serverPort: Int,
    ) : TvLogsFrame

    data class Ready(val serverNonce: String, val proof: String) : TvLogsFrame
    data object Denied : TvLogsFrame
    data class Begin(val begin: LogBegin) : TvLogsFrame
    data object End : TvLogsFrame
    data object Failed : TvLogsFrame

    /** A type this phone does not know: ignored after authentication (§5.4). */
    data class Unknown(val type: String) : TvLogsFrame

    /** A known type with a bad field or a `v` other than 1, or not a JSON object: closes with 1008. */
    data object Malformed : TvLogsFrame

    companion object {
        private val KnownTypes = setOf("logChallenge", "logReady", "logDenied", "logBegin", "logEnd", "logFailed")

        fun parse(text: String): TvLogsFrame {
            if (UpdateProtocol.utf8Size(text) > LogsProtocol.MAX_FRAME_BYTES) return Malformed
            val o = LibraryJsonReader.objectOnly(text) ?: return Malformed
            val type = o.str("t") ?: return Malformed
            val known = type in KnownTypes
            if (o.long("v") != LogsProtocol.VERSION.toLong()) return if (known) Malformed else Unknown(type)
            return when (type) {
                "logChallenge" -> {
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
                "logReady" -> {
                    val server = o.str("serverNonce")?.takeIf(UpdateProtocol::idValue)
                    val proof = o.str("proof")?.takeIf(UpdateProtocol::proofValue)
                    if (server == null || proof == null) Malformed else Ready(server, proof)
                }
                "logDenied" -> Denied
                "logBegin" -> {
                    val code = o.long("versionCode")?.takeIf(UpdateProtocol::versionCodeValue)?.toInt()
                    val name = o.str("versionName")?.takeIf(UpdateProtocol::versionNameValue)
                    val nowMs = o.long("nowMs")?.takeIf { it > 0L }
                    val size = o.long("size")?.takeIf { it in 1L..LogsProtocol.MAX_BYTES.toLong() }?.toInt()
                    val rawSize = o.long("rawSize")?.takeIf { it in 1L..LogsProtocol.MAX_BYTES.toLong() }?.toInt()
                    val sha = o.str("sha256")?.takeIf(UpdateProtocol::sha256Value)
                    if (code == null || name == null || nowMs == null || size == null || rawSize == null || sha == null) Malformed
                    else Begin(LogBegin(code, name, nowMs, size, rawSize, sha))
                }
                "logEnd" -> End
                "logFailed" -> Failed
                else -> Unknown(type)
            }
        }
    }
}

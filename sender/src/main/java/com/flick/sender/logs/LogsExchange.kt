package com.flick.sender.logs

import com.flick.sender.library.LibraryLink
import com.flick.sender.update.UpdateProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** One frame off the logs socket, as the exchange sees it. */
internal sealed interface LogsWireFrame {
    data class Text(val text: String) : LogsWireFrame

    class Binary(val bytes: ByteArray) : LogsWireFrame

    /** A fragmented frame: never valid from the TV. */
    data object Other : LogsWireFrame

    /** The socket ended without a Close frame. */
    data object End : LogsWireFrame

    /** The TV sent a Close frame. */
    data object Closed : LogsWireFrame
}

/** The socket under a [LogsExchange]. Ktor's in the app, a scripted one in tests. */
internal interface LogsWire {
    suspend fun sendText(text: String)
    suspend fun receive(): LogsWireFrame
    suspend fun close(code: Short)
}

internal object LogsCloseCodes {
    const val NORMAL: Short = 1000
    const val VIOLATED: Short = 1008
}

/** One TV's verified report, as it arrived. [receivedAtMs] is the phone's clock when `logBegin` arrived. */
internal class FetchedLogs(
    val versionCode: Int,
    val versionName: String,
    val nowMs: Long,
    val gzip: ByteArray,
    val text: String,
    val receivedAtMs: Long,
)

/** How one logs session ended. */
internal sealed interface LogsOutcome {
    class Fetched(val logs: FetchedLogs) : LogsOutcome

    /** HTTP 404 on the upgrade: a TV from before the logs channel. */
    data object Unsupported : LogsOutcome

    /** The TV does not know this phone's pairing, or the phone refused the TV's proof. */
    data object Denied : LogsOutcome

    /** Anything else. Log text only. */
    data class Broken(val reason: String) : LogsOutcome
}

/**
 * The frames of one logs session (contract §5.2–5.4) over a [LogsWire]. Knows nothing of
 * Ktor, so every rule here runs under test.
 */
internal class LogsExchange(
    private val wire: LogsWire,
    private val target: LibraryLink.Target,
    private val log: (String) -> Unit = {},
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    sealed interface Auth {
        data object Ok : Auth
        data object Denied : Auth
        data class Broken(val reason: String) : Auth
    }

    /** §5.2. On every failure the socket has been closed and nothing past the failing step was sent. */
    suspend fun authenticate(clientNonce: String = UpdateProtocol.randomNonce()): Auth {
        wire.sendText(LogsFrames.hello(target.tvId, target.keyId, clientNonce))
        val challenge = when (val frame = receivePreAuth()) {
            is TvLogsFrame.Challenge -> frame
            TvLogsFrame.Denied -> return denied()
            null -> return Auth.Broken("closed")
            else -> return refuse("challenge", LogsCloseCodes.VIOLATED)
        }
        // The proof covers only facts this phone already holds from its authenticated control
        // session, so any disagreement ends the session before a proof is computed.
        if (challenge.tvId != target.tvId || challenge.keyId != target.keyId ||
            challenge.clientNonce != clientNonce || challenge.serverNonce == clientNonce ||
            challenge.peerIp != target.peerIp || challenge.serverHost != target.host ||
            challenge.serverPort != target.port
        ) {
            return refuse("mismatch", LogsCloseCodes.NORMAL)
        }
        val clientProof = LogsAuth.proof(
            target.key, LogsAuth.CLIENT, target.tvId, target.keyId, clientNonce, challenge.serverNonce,
            target.peerIp, target.host, target.port,
        )
        wire.sendText(LogsFrames.proof(clientNonce, challenge.serverNonce, clientProof))
        val ready = when (val frame = receivePreAuth()) {
            is TvLogsFrame.Ready -> frame
            TvLogsFrame.Denied -> return denied()
            null -> return Auth.Broken("closed")
            else -> return refuse("ready", LogsCloseCodes.VIOLATED)
        }
        val expected = LogsAuth.proof(
            target.key, LogsAuth.SERVER, target.tvId, target.keyId, clientNonce, challenge.serverNonce,
            target.peerIp, target.host, target.port,
        )
        if (ready.serverNonce != challenge.serverNonce || !LogsAuth.constantTimeEquals(expected, ready.proof)) {
            log("handshake failed reason=server_proof")
            wire.close(LogsCloseCodes.NORMAL)
            return Auth.Denied
        }
        return Auth.Ok
    }

    /**
     * §5.3, after [authenticate]: one request, then `logBegin`, exactly `size` bytes and
     * `logEnd`. Gives up after [IDLE_MS] without a frame or [TOTAL_MS] in all.
     */
    suspend fun fetch(): LogsOutcome {
        wire.sendText(LogsFrames.request())
        return withTimeoutOrNull(TOTAL_MS) { transfer() } ?: end("timeout", LogsCloseCodes.NORMAL)
    }

    private suspend fun transfer(): LogsOutcome {
        val begin = when (val next = receiveAuthenticated()) {
            is Inbound.Frame -> when (val f = next.frame) {
                is TvLogsFrame.Begin -> f.begin
                TvLogsFrame.Failed -> return end("tv_failed", LogsCloseCodes.NORMAL)
                else -> return end("unexpected", LogsCloseCodes.VIOLATED)
            }
            is Inbound.Bytes -> return end("binary", LogsCloseCodes.VIOLATED)
            is Inbound.Stop -> return next.outcome
        }
        // §5.3: the skew compares the TV's `nowMs` with this moment, not with whenever the
        // transfer finishes.
        val beganAtMs = wallClock()
        val gzip = ByteArrayOutputStream(begin.size)
        while (gzip.size() < begin.size) {
            when (val next = receiveAuthenticated()) {
                is Inbound.Bytes -> {
                    val bytes = next.bytes
                    if (bytes.isEmpty() || bytes.size > LogsProtocol.MAX_FRAME_BYTES) {
                        return end("frame_size", LogsCloseCodes.VIOLATED)
                    }
                    if (gzip.size().toLong() + bytes.size > begin.size) return end("overrun", LogsCloseCodes.VIOLATED)
                    gzip.write(bytes)
                }
                is Inbound.Frame -> return when (next.frame) {
                    TvLogsFrame.Failed -> end("tv_failed", LogsCloseCodes.NORMAL)
                    TvLogsFrame.End -> end("short", LogsCloseCodes.VIOLATED)
                    else -> end("unexpected", LogsCloseCodes.VIOLATED)
                }
                is Inbound.Stop -> return next.outcome
            }
        }
        when (val next = receiveAuthenticated()) {
            is Inbound.Frame -> when (next.frame) {
                TvLogsFrame.End -> Unit
                TvLogsFrame.Failed -> return end("tv_failed", LogsCloseCodes.NORMAL)
                else -> return end("unexpected", LogsCloseCodes.VIOLATED)
            }
            is Inbound.Bytes -> return end("overrun", LogsCloseCodes.VIOLATED)
            is Inbound.Stop -> return next.outcome
        }
        wire.close(LogsCloseCodes.NORMAL)
        val bytes = gzip.toByteArray()
        return when (val verified = LogsPayload.verify(begin, bytes)) {
            is LogsPayload.Result.Ok -> {
                log("received raw=${begin.rawSize} gz=${begin.size}")
                LogsOutcome.Fetched(FetchedLogs(begin.versionCode, begin.versionName, begin.nowMs, bytes, verified.text, beganAtMs))
            }
            is LogsPayload.Result.Bad -> {
                log("rejected reason=${verified.reason}")
                LogsOutcome.Broken(verified.reason)
            }
        }
    }

    private suspend fun receive(): LogsWireFrame? = try {
        withTimeoutOrNull(IDLE_MS) { wire.receive() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        LogsWireFrame.End
    }

    /** Before the proof has passed: any frame not a handshake frame is a failure. Null is an ended socket. */
    private suspend fun receivePreAuth(): TvLogsFrame? = when (val frame = wire.receive()) {
        is LogsWireFrame.Text -> TvLogsFrame.parse(frame.text)
        is LogsWireFrame.Binary, LogsWireFrame.Other -> TvLogsFrame.Malformed
        LogsWireFrame.End, LogsWireFrame.Closed -> null
    }

    /** After the proof: unknown types are skipped (§5.4), and handshake frames are violations. */
    private suspend fun receiveAuthenticated(): Inbound {
        while (true) {
            val frame = when (val raw = receive()) {
                null -> return Inbound.Stop(end("idle", LogsCloseCodes.NORMAL))
                is LogsWireFrame.Text -> TvLogsFrame.parse(raw.text)
                is LogsWireFrame.Binary -> return Inbound.Bytes(raw.bytes)
                LogsWireFrame.Other -> return Inbound.Stop(end("fragmented", LogsCloseCodes.VIOLATED))
                LogsWireFrame.End, LogsWireFrame.Closed -> return Inbound.Stop(LogsOutcome.Broken("closed"))
            }
            when (frame) {
                is TvLogsFrame.Unknown -> log("ignored t=${frame.type.take(32)}")
                TvLogsFrame.Malformed -> return Inbound.Stop(end("malformed", LogsCloseCodes.VIOLATED))
                is TvLogsFrame.Challenge, is TvLogsFrame.Ready, TvLogsFrame.Denied ->
                    return Inbound.Stop(end("unexpected", LogsCloseCodes.VIOLATED))
                else -> return Inbound.Frame(frame)
            }
        }
    }

    private suspend fun end(reason: String, code: Short): LogsOutcome {
        log("closed reason=$reason")
        closeQuietly(code)
        return LogsOutcome.Broken(reason)
    }

    private suspend fun denied(): Auth {
        log("handshake failed reason=denied")
        closeQuietly(LogsCloseCodes.NORMAL)
        return Auth.Denied
    }

    private suspend fun refuse(reason: String, code: Short): Auth {
        log("handshake failed reason=$reason")
        closeQuietly(code)
        return Auth.Broken(reason)
    }

    private suspend fun closeQuietly(code: Short) {
        try {
            wire.close(code)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
        } catch (_: Exception) {
            // Already gone.
        }
    }

    private sealed interface Inbound {
        data class Frame(val frame: TvLogsFrame) : Inbound
        class Bytes(val bytes: ByteArray) : Inbound
        data class Stop(val outcome: LogsOutcome) : Inbound
    }

    companion object {
        /** §5.3: the phone gives up after this long with no frame. */
        const val IDLE_MS = 15_000L

        /** §5.3: and after this long in all, from `logRequest`. */
        const val TOTAL_MS = 30_000L
    }
}

/** §5.3's checks on the received gzip: size, SHA-256, exact inflated size under a hard cap, UTF-8. */
internal object LogsPayload {
    sealed interface Result {
        class Ok(val text: String) : Result
        data class Bad(val reason: String) : Result
    }

    fun verify(begin: LogBegin, gzip: ByteArray): Result {
        if (gzip.size != begin.size) return Result.Bad("size")
        if (sha256Hex(gzip) != begin.sha256) return Result.Bad("sha")
        val raw = inflate(gzip, begin.rawSize) ?: return Result.Bad("inflate")
        if (raw.size != begin.rawSize) return Result.Bad("raw_size")
        val text = utf8(raw) ?: return Result.Bad("utf8")
        return Result.Ok(text)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(64)
        for (b in digest) out.append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
        return out.toString()
    }

    /**
     * Inflates at most `min(expected, 4 MiB) + 1` bytes: one past what is allowed is enough to
     * know the stream is too long. Null for a stream that is not gzip or is cut short.
     */
    fun inflate(gzip: ByteArray, expected: Int): ByteArray? {
        val limit = minOf(expected, LogsProtocol.MAX_BYTES) + 1
        return try {
            GZIPInputStream(ByteArrayInputStream(gzip)).use { input ->
                val out = ByteArrayOutputStream(minOf(limit, 64 * 1024))
                val buffer = ByteArray(16 * 1024)
                while (out.size() < limit) {
                    val read = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (_: IOException) {
            null
        }
    }

    fun utf8(bytes: ByteArray): String? = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }

    private val HEX = "0123456789abcdef".toCharArray()
}

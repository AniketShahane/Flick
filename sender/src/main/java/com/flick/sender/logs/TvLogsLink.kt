package com.flick.sender.logs

import com.flick.sender.library.LibraryLink
import com.flick.sender.net.boundFrameQueues
import com.flick.sender.net.refusedAsNotFound
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSocketException
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** What [TvLogs] needs of the logs socket. */
internal interface TvLogsDialer {
    /** Dial, prove both ends, request and receive one report. */
    suspend fun fetch(target: LibraryLink.Target): LogsOutcome
}

/**
 * The logs socket (contract §5): the update channel's dial — same [LibraryLink.Target], same
 * client setup and `Host` — on `/logs`, with its own client.
 */
internal class TvLogsLink(private val log: (String) -> Unit) : TvLogsDialer {

    private val client: HttpClient by lazy { newClient() }

    override suspend fun fetch(target: LibraryLink.Target): LogsOutcome {
        var dialed: DefaultClientWebSocketSession? = null
        try {
            val authenticated = try {
                withTimeoutOrNull(HANDSHAKE_MS) {
                    val session = client.webSocketSession(host = target.host, port = target.port, path = LogsProtocol.PATH)
                    dialed = session
                    val exchange = LogsExchange(KtorWire(session), target, log)
                    exchange to exchange.authenticate()
                } ?: return LogsOutcome.Broken("timeout")
            } catch (e: CancellationException) {
                throw e
            } catch (e: WebSocketException) {
                return if (e.refusedAsNotFound()) LogsOutcome.Unsupported else LogsOutcome.Broken("upgrade")
            }
            val (exchange, auth) = authenticated
            return when (auth) {
                LogsExchange.Auth.Ok -> {
                    log("auth ok")
                    exchange.fetch()
                }
                LogsExchange.Auth.Denied -> LogsOutcome.Denied
                is LogsExchange.Auth.Broken -> LogsOutcome.Broken(auth.reason)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return LogsOutcome.Broken(e.javaClass.simpleName.ifEmpty { "error" })
        } finally {
            dialed?.let { session -> withContext(NonCancellable) { closeBounded(session, LogsCloseCodes.NORMAL) } }
        }
    }

    private class KtorWire(private val session: DefaultClientWebSocketSession) : LogsWire {
        override suspend fun sendText(text: String) {
            try {
                session.send(Frame.Text(text))
            } catch (e: Throwable) {
                // A socket that died can fail a send with a CancellationException of its own;
                // only this coroutine's cancellation may propagate as one.
                currentCoroutineContext().ensureActive()
                throw if (e is IOException) e else IOException("send failed", e)
            }
        }

        override suspend fun receive(): LogsWireFrame {
            val frame = try {
                session.incoming.receive()
            } catch (_: Throwable) {
                currentCoroutineContext().ensureActive()
                return ended()
            }
            return when {
                frame is Frame.Close -> LogsWireFrame.Closed
                frame is Frame.Text && frame.fin -> LogsWireFrame.Text(frame.readText())
                frame is Frame.Binary && frame.fin -> LogsWireFrame.Binary(frame.data)
                else -> LogsWireFrame.Other
            }
        }

        /** Ktor delivers no Close frame on `incoming`: a received one completes `closeReason` with the peer's code. */
        private suspend fun ended(): LogsWireFrame {
            val reason = withTimeoutOrNull(CLOSE_REASON_MS) {
                runCatching { session.closeReason.await() }.getOrNull()
            }
            return if (reason != null && reason.code != NO_CLOSE_FRAME) LogsWireFrame.Closed else LogsWireFrame.End
        }

        override suspend fun close(code: Short) = closeBounded(session, code)
    }

    companion object {
        const val HANDSHAKE_MS = 6_000L
        const val NO_CLOSE_FRAME: Short = 1006
        const val CLOSE_REASON_MS = 2_000L
        const val CLOSE_MS = 2_000L

        suspend fun closeBounded(session: DefaultClientWebSocketSession, code: Short) {
            var queued = false
            withTimeoutOrNull(CLOSE_MS) {
                runCatching { session.close(CloseReason(code, "")) }
                queued = currentCoroutineContext().isActive
            }
            if (!queued) session.cancel()
        }

        /** Its own client: no ping interval, and frames capped at 16 KiB. */
        fun newClient(): HttpClient = HttpClient(CIO) {
            install(WebSockets) {
                maxFrameSize = LogsProtocol.MAX_FRAME_BYTES.toLong()
                boundFrameQueues()
            }
        }
    }
}

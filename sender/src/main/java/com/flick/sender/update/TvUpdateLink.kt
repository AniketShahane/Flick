package com.flick.sender.update

import com.flick.sender.library.LibraryLink
import com.flick.sender.net.boundFrameQueues
import com.flick.sender.util.FlickLog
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** What [TvUpdateController] needs of the update socket. */
internal interface TvUpdateDialer {
    /** Dial, prove both ends, read `updStatus`, close 1000. */
    suspend fun status(target: LibraryLink.Target): UpdateOutcome

    /** Dial, prove both ends, then offer and send [build]. */
    suspend fun install(
        target: LibraryLink.Target,
        build: CarriedTvBuild,
        cancelRequested: () -> Boolean,
        onEvent: (InstallEvent) -> Unit,
    ): UpdateOutcome
}

/**
 * The update socket (contract §2–3): the library's dial — same [LibraryLink.Target], same
 * client setup and `Host` — on `/update`, with its own client.
 */
internal class TvUpdateLink(
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : TvUpdateDialer {

    private val client: HttpClient by lazy { newClient() }

    override suspend fun status(target: LibraryLink.Target): UpdateOutcome =
        session(target) { exchange, status ->
            exchange.closeAfterStatus()
            UpdateOutcome.Status(status)
        }

    override suspend fun install(
        target: LibraryLink.Target,
        build: CarriedTvBuild,
        cancelRequested: () -> Boolean,
        onEvent: (InstallEvent) -> Unit,
    ): UpdateOutcome = session(target) { exchange, status ->
        onEvent(InstallEvent.Status(status))
        exchange.install(build, io, cancelRequested, onEvent)
    }

    private suspend fun session(
        target: LibraryLink.Target,
        body: suspend (UpdateExchange, TvBuildStatus) -> UpdateOutcome,
    ): UpdateOutcome {
        var dialed: DefaultClientWebSocketSession? = null
        val startedAtNs = System.nanoTime()
        try {
            val authenticated = try {
                withTimeoutOrNull(HANDSHAKE_MS) {
                    val session = client.webSocketSession(host = target.host, port = target.port, path = UpdateProtocol.PATH)
                    dialed = session
                    val exchange = UpdateExchange(KtorWire(session), target, ::log)
                    exchange to exchange.authenticate()
                } ?: return UpdateOutcome.Broken("timeout").also { logOutcome(it, startedAtNs) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: WebSocketException) {
                // Ktor reports a refused upgrade only through this message, naming the status last.
                val outcome = if (e.message?.trimEnd()?.endsWith(" 404") == true) UpdateOutcome.Unsupported
                else UpdateOutcome.Broken("upgrade")
                return outcome.also { logOutcome(it, startedAtNs) }
            }
            val (exchange, auth) = authenticated
            val status = when (auth) {
                is UpdateExchange.Auth.Ok -> auth.status
                is UpdateExchange.Auth.Broken -> return UpdateOutcome.Broken(auth.reason).also { logOutcome(it, startedAtNs) }
            }
            log("ready versionCode=${status.versionCode} allowed=${status.installAllowed} busy=${status.busy}")
            return body(exchange, status).also { logOutcome(it, startedAtNs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return UpdateOutcome.Broken(e.javaClass.simpleName).also { logOutcome(it, startedAtNs) }
        } finally {
            dialed?.let { session -> withContext(NonCancellable) { closeBounded(session, CloseCodes.NORMAL) } }
        }
    }

    private fun logOutcome(outcome: UpdateOutcome, startedAtNs: Long) {
        val name = when (outcome) {
            is UpdateOutcome.Status -> "status"
            UpdateOutcome.Unsupported -> "unsupported"
            is UpdateOutcome.Refused -> "refused:${outcome.reason.wire}"
            is UpdateOutcome.Failed -> "failed:${outcome.reason.wire}"
            UpdateOutcome.Restarting -> "restarting"
            UpdateOutcome.Unfinished -> "unfinished"
            UpdateOutcome.Cancelled -> "cancelled"
            is UpdateOutcome.Broken -> outcome.reason
        }
        log("outcome=$name ms=${(System.nanoTime() - startedAtNs) / 1_000_000L}")
    }

    private fun log(message: String) = FlickLog.i("update", message)

    private class KtorWire(private val session: DefaultClientWebSocketSession) : UpdateWire {
        override suspend fun sendText(text: String) = send(Frame.Text(text))

        override suspend fun sendBinary(bytes: ByteArray) = send(Frame.Binary(true, bytes))

        private suspend fun send(frame: Frame) {
            try {
                session.send(frame)
            } catch (e: Throwable) {
                // A socket that died can fail a send with a CancellationException of its own;
                // only this coroutine's cancellation may propagate as one.
                currentCoroutineContext().ensureActive()
                throw if (e is IOException) e else IOException("send failed", e)
            }
        }

        override suspend fun receive(): WireFrame {
            val frame = try {
                session.incoming.receive()
            } catch (_: Throwable) {
                // A socket that died can fail its channel with a CancellationException of its
                // own; only this coroutine's cancellation may propagate.
                currentCoroutineContext().ensureActive()
                return ended()
            }
            return when {
                frame is Frame.Close -> WireFrame.Closed
                frame is Frame.Text && frame.fin -> WireFrame.Text(frame.readText())
                else -> WireFrame.Other
            }
        }

        /**
         * Ktor delivers no Close frame on `incoming`: a received one completes [closeReason]
         * with the peer's code, while a connection that simply ends completes it with 1006
         * ("closed without close frame"), or never.
         */
        private suspend fun ended(): WireFrame {
            val reason = withTimeoutOrNull(CLOSE_REASON_MS) {
                runCatching { session.closeReason.await() }.getOrNull()
            }
            return if (reason != null && reason.code != NO_CLOSE_FRAME) WireFrame.Closed
            else WireFrame.End
        }

        override suspend fun close(code: Short) = closeBounded(session, code)
    }

    companion object {
        const val HANDSHAKE_MS = 6_000L

        /** RFC 6455's 1006, which Ktor reports for an end without a Close frame; its own constant is internal. */
        const val NO_CLOSE_FRAME: Short = 1006

        /** How long an ended socket may take to report whether a Close frame arrived. */
        const val CLOSE_REASON_MS = 2_000L

        /** A Close frame queues behind a full outgoing queue; past this the socket is dropped. */
        const val CLOSE_MS = 2_000L

        suspend fun closeBounded(session: DefaultClientWebSocketSession, code: Short) {
            var queued = false
            withTimeoutOrNull(CLOSE_MS) {
                runCatching { session.close(CloseReason(code, "")) }
                queued = currentCoroutineContext().isActive
            }
            if (!queued) session.cancel()
        }

        /** Its own client: no ping interval, like the library's, and frames capped at 16 KiB. */
        fun newClient(): HttpClient = HttpClient(CIO) {
            install(WebSockets) {
                maxFrameSize = UpdateProtocol.MAX_FRAME_BYTES.toLong()
                // A bounded outgoing queue is what makes `send` suspend, and so what keeps
                // the APK from being read off storage faster than the TV takes it.
                boundFrameQueues()
            }
        }
    }
}

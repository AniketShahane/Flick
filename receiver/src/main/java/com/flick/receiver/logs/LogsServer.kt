package com.flick.receiver.logs

import com.flick.receiver.net.ConnectionPermit
import com.flick.receiver.net.ConnectionPermitGate
import com.flick.receiver.util.FlickLog
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** What the logs server needs from the rest of the TV app. */
interface LogsHost {
    val versionCode: Long
    val versionName: String

    /** The §3 device report. Called off the main thread; may block on files and `logcat`, and may throw. */
    fun report(): String
}

/** The socket one authenticated session owns, and the handler serving it. */
internal class LogsLink(val keyId: String, val session: DefaultWebSocketSession, private val handler: Job?) {
    private val forgotten = AtomicBoolean(false)

    fun closeForForget() {
        if (!forgotten.compareAndSet(false, true)) return
        session.launch {
            withTimeoutOrNull(FORGET_CLOSE_MS) { session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "forgotten")) }
            handler?.cancel(CancellationException("forgotten"))
        }
    }

    private companion object {
        const val FORGET_CLOSE_MS = 2_000L
    }
}

/** A handshake that has named [keyId]; a forget before it authenticates marks it. */
internal class LogsTicket(val keyId: String) {
    @Volatile var revoked = false
}

/**
 * The logs state of the whole process: the server is composition-scoped, and the session
 * ceiling and what a forget must reach must not be duplicated by a new composition.
 */
class LogsSlot internal constructor() {
    internal val tickets: MutableSet<LogsTicket> = ConcurrentHashMap.newKeySet()
    internal val links: MutableSet<LogsLink> = ConcurrentHashMap.newKeySet()
    internal val sessions = AtomicInteger(0)

    companion object {
        val process = LogsSlot()
    }
}

/**
 * The TV end of `/logs` (`docs/design/logs-channel.md` §5). The control server applies the
 * same pre-read gates as `/update` and hands the socket here; the permit pool, the handshake
 * and the one request are this class's.
 *
 * [findKey] reads the pairing store and is called with no lock of this class held.
 */
class LogsServer(
    private val tvId: () -> String,
    private val findKey: (tvId: String, keyId: String) -> String?,
    private val host: LogsHost,
    private val clock: () -> Long,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val slot: LogsSlot = LogsSlot.process,
    private val transferBudgetMs: Long = LogsLimits.REQUEST_TO_END_MS,
    private val closeHandoffMs: Long = CLOSE_HANDOFF_MS,
) {
    private sealed interface PreRequest {
        data object Requested : PreRequest
        data object Ended : PreRequest
        data class Violation(val what: String) : PreRequest
    }

    private sealed interface Sent {
        data class Done(val rawSize: Int, val size: Int) : Sent
        data class Failed(val reason: String) : Sent
    }

    private val permits = ConnectionPermitGate(LogsLimits.MAX_PREAUTH_CONNECTIONS, LogsLimits.MAX_PREAUTH_CONNECTIONS_PER_PEER)
    private val random = SecureRandom()

    /** Call after the pairing store has durably removed [keyId]. */
    fun forget(keyId: String) {
        slot.tickets.forEach { if (it.keyId == keyId) it.revoked = true }
        slot.links.forEach { if (it.keyId == keyId) it.closeForForget() }
    }

    /** Call after the pairing store has durably removed every key. */
    fun forgetAll() {
        slot.tickets.forEach { it.revoked = true }
        slot.links.forEach { it.closeForForget() }
    }

    /** One `/logs` socket that has passed the control server's binding, Host and peer gates. */
    suspend fun serve(session: DefaultWebSocketSession, peer: String, host: String, port: Int) {
        val handler = currentCoroutineContext()[Job]
        val ends = Ends(session, handler)
        val permit = when (val decision = permits.tryAcquire(peer)) {
            is ConnectionPermit.Granted -> decision.permit
            ConnectionPermit.PeerLimit -> return ends.closePolicy("preauth_limit scope=peer")
            ConnectionPermit.GlobalLimit -> return ends.closePolicy("preauth_limit scope=global")
        }
        val ticket = AtomicReference<LogsTicket?>()
        try {
            val step = try {
                withTimeoutOrNull(LogsLimits.AUTH_TIMEOUT_MS) { session.handshake(peer, host, port, ticket) }
            } finally {
                permit.release()
            }
            val proven = step as? LogsHandshake.Step.Authenticated
            if (proven == null) {
                if (step == LogsHandshake.Step.Deny) ends.sendText(LogsFrames.denied())
                return ends.closePolicy(if (step == null) "auth_timeout" else "auth_refused")
            }
            val link = LogsLink(proven.keyId, session, handler)
            // Registered before the ticket is read: a forget after this line finds the link,
            // and one before it has marked the ticket.
            slot.links.add(link)
            try {
                if (ticket.get()?.revoked == true) {
                    FlickLog.i("logs", "auth refused reason=forgotten keyIdFp=${FlickLog.fp(proven.keyId)}")
                    ends.sendText(LogsFrames.denied())
                    return ends.closePolicy("auth_forgotten")
                }
                ticket.getAndSet(null)?.let(slot.tickets::remove)
                val admitted = claimSession()
                try {
                    ends.serveSession(link, proven.readyFrame, admitted)
                } finally {
                    if (admitted) slot.sessions.decrementAndGet()
                }
            } finally {
                slot.links.remove(link)
            }
        } finally {
            ticket.getAndSet(null)?.let(slot.tickets::remove)
        }
    }

    private fun claimSession(): Boolean {
        while (true) {
            val now = slot.sessions.get()
            if (now >= LogsLimits.MAX_SESSIONS) return false
            if (slot.sessions.compareAndSet(now, now + 1)) return true
        }
    }

    private suspend fun DefaultWebSocketSession.handshake(
        peer: String,
        host: String,
        port: Int,
        ticket: AtomicReference<LogsTicket?>,
    ): LogsHandshake.Step? {
        val machine = LogsHandshake(
            tvId = tvId(),
            peerIp = peer,
            serverHost = host,
            serverPort = port,
            findKey = { claimedTvId, keyId ->
                val claim = LogsTicket(keyId)
                slot.tickets.add(claim)
                ticket.set(claim)
                findKey(claimedTvId, keyId)
            },
            newNonce = { LogsAuth.randomNonce(random) },
        )
        for (frame in incoming) {
            if (frame !is Frame.Text || !frame.fin) return LogsHandshake.Step.Violation
            when (val step = machine.onFrame(LogsPhoneFrame.parse(frame.readText()))) {
                is LogsHandshake.Step.Reply -> send(Frame.Text(step.frame))
                LogsHandshake.Step.Ignore -> Unit
                else -> {
                    FlickLog.i("logs", "handshake end step=${step::class.simpleName}")
                    return step
                }
            }
        }
        return null
    }

    private suspend fun Ends.serveSession(link: LogsLink, readyFrame: String, admitted: Boolean) {
        FlickLog.i("logs", "auth ok keyIdFp=${FlickLog.fp(link.keyId)}")
        if (!sendText(readyFrame)) return
        when (val pre = withTimeoutOrNull(REQUEST_WAIT_MS) { session.awaitRequest() }) {
            null -> return closeWith(CloseReason.Codes.NORMAL, "no_request")
            PreRequest.Ended -> return
            is PreRequest.Violation -> return closePolicy("violation frame=${pre.what}")
            PreRequest.Requested -> Unit
        }
        if (!admitted) {
            FlickLog.i("logs", "failed reason=busy")
            sendText(LogsFrames.failed())
            return closeWith(CloseReason.Codes.NORMAL, "busy")
        }
        transfer()
    }

    private suspend fun DefaultWebSocketSession.awaitRequest(): PreRequest {
        while (true) {
            val frame = receiveOrNull() ?: return PreRequest.Ended
            if (frame !is Frame.Text || !frame.fin) return PreRequest.Violation(frame.frameType.name)
            when (val parsed = LogsPhoneFrame.parse(frame.readText())) {
                LogsPhoneFrame.Request -> return PreRequest.Requested
                is LogsPhoneFrame.Unknown -> FlickLog.i("logs", "ignored t=${parsed.type.take(32)}")
                else -> return PreRequest.Violation(parsed::class.simpleName ?: "frame")
            }
        }
    }

    /** §5.3, from `logRequest` to the close, within [LogsLimits.REQUEST_TO_END_MS]. */
    private suspend fun Ends.transfer() {
        val startedAt = clock()
        val begun = AtomicBoolean(false)
        val violated = AtomicBoolean(false)
        coroutineScope {
            // Covers a send suspended on a peer that has stopped reading, not only the gaps between sends.
            val sender = async { withTimeoutOrNull(transferBudgetMs) { session.sendReport(begun) } }
            val watcher = launch {
                // §5.3: a second logRequest, a binary frame or any known frame closes 1008.
                val what = session.watchAfterRequest()
                if (what != null) violated.set(true)
                sender.cancel(CancellationException(what ?: "dropped"))
                if (what != null) closePolicy("violation frame=$what")
            }
            sender.join()
            watcher.cancel()
            val ms = clock() - startedAt
            when {
                violated.get() -> FlickLog.i("logs", "failed reason=violation ms=$ms")
                sender.isCancelled -> FlickLog.i("logs", "failed reason=dropped ms=$ms")
                else -> when (val outcome = sender.await()) {
                    null -> {
                        FlickLog.i("logs", "failed reason=timeout ms=$ms")
                        if (!begun.get()) sendText(LogsFrames.failed())
                        closeWith(CloseReason.Codes.NORMAL, "timeout")
                    }
                    is Sent.Failed -> {
                        FlickLog.i("logs", "failed reason=${outcome.reason} ms=$ms")
                        if (!begun.get()) sendText(LogsFrames.failed())
                        closeWith(CloseReason.Codes.NORMAL, "failed")
                    }
                    is Sent.Done -> {
                        FlickLog.i("logs", "sent raw=${outcome.rawSize} gz=${outcome.size} ms=$ms")
                        // The close flushes the frames still queued behind logEnd, so it may use what is left of the budget.
                        closeWith(CloseReason.Codes.NORMAL, "sent", maxOf(closeHandoffMs, transferBudgetMs - ms))
                    }
                }
            }
        }
    }

    private suspend fun DefaultWebSocketSession.sendReport(begun: AtomicBoolean): Sent {
        val payload = try {
            runInterruptible(io) { ReportPayload.of(host.report()) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            FlickLog.w("logs", "report not built", failure)
            return Sent.Failed("build")
        }
        if (!payload.sendable) return Sent.Failed("size raw=${payload.rawSize} gz=${payload.gzip.size}")
        val gzip = payload.gzip
        begun.set(true)
        try {
            send(Frame.Text(LogsFrames.begin(host.versionCode, host.versionName, wallClock(), gzip.size.toLong(), payload.rawSize.toLong(), payload.sha256)))
            var offset = 0
            while (offset < gzip.size) {
                val end = minOf(gzip.size, offset + LogsWire.MAX_FRAME_BYTES)
                send(Frame.Binary(true, gzip.copyOfRange(offset, end)))
                offset = end
            }
            send(Frame.Text(LogsFrames.end()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return Sent.Failed("send")
        }
        return Sent.Done(payload.rawSize, gzip.size)
    }

    /** Null once the socket has ended; otherwise what the phone sent that it must not have. */
    private suspend fun DefaultWebSocketSession.watchAfterRequest(): String? {
        while (true) {
            val frame = receiveOrNull() ?: return null
            if (frame !is Frame.Text || !frame.fin) return frame.frameType.name
            when (val parsed = LogsPhoneFrame.parse(frame.readText())) {
                is LogsPhoneFrame.Unknown -> FlickLog.i("logs", "ignored t=${parsed.type.take(32)}")
                else -> return parsed::class.simpleName ?: "frame"
            }
        }
    }

    private suspend fun DefaultWebSocketSession.receiveOrNull(): Frame? {
        val received = incoming.receiveCatching()
        val frame = received.getOrNull()
        if (frame == null) {
            val cause = received.exceptionOrNull()
            if (cause is CancellationException) throw cause
        }
        return frame
    }

    /**
     * The socket's last writes. Ktor's `close()` is a send plus a flush with no bound, and a peer
     * gone without a reset (a router-side peer block) leaves it suspended until TCP gives up:
     * each write here is bounded, and one that misses its bound cancels [handler] so neither this
     * server nor Ktor's own close after the handler returns waits on that socket.
     */
    private inner class Ends(val session: DefaultWebSocketSession, private val handler: Job?) {
        suspend fun sendText(text: String): Boolean = bounded { session.send(Frame.Text(text)) }

        suspend fun closePolicy(reason: String) {
            FlickLog.i("logs", "close policy reason=$reason")
            bounded { session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "policy")) }
        }

        suspend fun closeWith(code: CloseReason.Codes, reason: String, boundMs: Long = closeHandoffMs) {
            FlickLog.i("logs", "close code=${code.code} reason=$reason")
            bounded(boundMs) { session.close(CloseReason(code, reason)) }
        }

        private suspend fun bounded(boundMs: Long = closeHandoffMs, write: suspend () -> Unit): Boolean {
            val outcome = withTimeoutOrNull(boundMs) { runCatching { write() }.isSuccess }
            if (outcome == null) {
                FlickLog.i("logs", "write stuck ms=$boundMs")
                handler?.cancel(CancellationException("write_stuck"))
            }
            return outcome == true
        }
    }

    private companion object {
        /** How long an authenticated phone may take to send its one `logRequest`. */
        const val REQUEST_WAIT_MS = 30_000L

        /** How long one last frame or close may wait on a socket the phone is not draining. */
        const val CLOSE_HANDOFF_MS = 2_000L
    }
}

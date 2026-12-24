package com.flick.sender.library

import com.flick.sender.util.FlickLog
import com.flick.sender.util.IncidentJournal
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

/**
 * The doorbell listener (contract §13). One thread blocks in `accept` and handles each
 * connection inline, so there is one handshake at a time and nothing runs between knocks:
 * no timer, no wake lock, no discovery.
 *
 * [keyFor], [replyFor] and [onKnock] are called on the listener thread. [replyFor] decides
 * which `knockOk` a verified knock gets, so it may read only state that is safe off main.
 * [onKnock] runs after `knockOk` has been written, with the reply that was sent; its
 * `peerHost` is the address the knock came from, a hint only (§13.3).
 *
 * [nowMs] must keep counting through deep sleep (`SystemClock.elapsedRealtime` on Android):
 * the admission limits are in real time, and a clock that stops while the phone sleeps would
 * keep a window full for hours.
 *
 * [onAcceptFailed] is called on the listener thread: with false at the first `accept` that
 * fails after one that worked, and with true once enough fail in a row that the socket has
 * stopped listening (the platform can end one without closing it). The listener has then
 * closed itself and nothing listens until the next [bind].
 *
 * [onAdmitted] runs on the listener thread for every admitted connection, before the hello is
 * written: the TV's SYN woke the phone only long enough to be received, and the handshake must
 * not wait for the next wake. What it returns is run once that connection's handling is over,
 * whatever the outcome; a valid knock's [onKnock] has taken its own hold by then.
 *
 * [journal] keeps what the listener refused or dropped, and its own lifecycle, in the incident
 * journal: a TV that says it could not wake this phone is diagnosed from these lines. Never an
 * address; one line per kind per minute.
 */
internal class TvDoorbell(
    private val keyFor: (tvId: String, keyId: String) -> String?,
    private val onKnock: (tvId: String, keyId: String, peerHost: String, reply: KnockReply) -> Unit,
    private val nowMs: () -> Long,
    private val peerAllowed: (String?) -> Boolean = KnockPolicy::peerAllowed,
    private val nonce: () -> String = { LibraryProtocol.randomNonce() },
    private val log: (String) -> Unit = { FlickLog.i("doorbell", it) },
    private val newServer: () -> ServerSocket = ::ServerSocket,
    private val replyFor: (tvId: String, keyId: String) -> KnockReply = { _, _ -> KnockReply.CONNECT },
    private val onAcceptFailed: (broken: Boolean) -> Unit = {},
    private val pause: (ms: Long) -> Unit = { Thread.sleep(it) },
    private val onAdmitted: () -> (() -> Unit) = { {} },
    private val journal: (event: String, fields: List<Pair<String, Any?>>) -> Unit =
        { event, fields -> IncidentJournal.record(event, *fields.toTypedArray()) },
) {
    private val gate = KnockGate()
    private val rateRefusals = ThrottledLog()
    private val proofRefusals = ThrottledLog()
    private val drops = ThrottledLog()
    private val peerDrops = ThrottledLog()
    private val hangUps = ThrottledLog()
    private val lateDrops = ThrottledLog()
    private val bindFailures = ThrottledLog()
    private val lock = Any()
    private var server: ServerSocket? = null
    private var thread: Thread? = null
    private var shutDown = false

    /** The bound port, or null while nothing listens. */
    val port: Int? get() = synchronized(lock) { server?.localPort }

    /**
     * Listen on [address] at the first free §13 port, falling back to an ephemeral one.
     * Replaces whatever was listening before. Returns the bound port, or null.
     */
    fun bind(address: InetAddress): Int? {
        close()
        if (synchronized(lock) { shutDown }) return null
        val socket = (KnockProtocol.PORTS + KnockProtocol.EPHEMERAL).firstNotNullOfOrNull { candidate ->
            val server = newServer()
            try {
                // The socket of a knock just answered sits in TIME_WAIT on this side; Linux still
                // refuses a second listener on the port with this set.
                server.reuseAddress = true
                server.bind(InetSocketAddress(address, candidate), BACKLOG)
                server
            } catch (e: IOException) {
                runCatching { server.close() }
                null
            }
        } ?: run {
            // Retried on a backoff for as long as the network stays, so one line a minute.
            bindFailures.line(nowMs(), "bind failed")?.let { record(it, "doorbell_listener", "state" to "bind_failed") }
            return null
        }
        val worker = Thread({ acceptLoop(socket) }, "flick-doorbell").apply { isDaemon = true }
        val kept = synchronized(lock) {
            if (!shutDown) {
                server = socket
                thread = worker
            }
            !shutDown
        }
        if (!kept) {
            runCatching { socket.close() }
            return null
        }
        worker.start()
        log("listening port=${socket.localPort}")
        journal("doorbell_listener", listOf("state" to "bound", "port" to socket.localPort))
        return socket.localPort
    }

    /** Close for good: a bind still in flight on another thread then leaves nothing listening. */
    fun shutdown() {
        synchronized(lock) { shutDown = true }
        close()
    }

    fun close() {
        val socket = synchronized(lock) {
            val current = server
            server = null
            thread = null
            current
        } ?: return
        runCatching { socket.close() }
        log("closed")
        journal("doorbell_listener", listOf("state" to "closed"))
    }

    private fun acceptLoop(socket: ServerSocket) {
        var backoffMs = 0L
        var failures = 0
        while (!socket.isClosed) {
            val peer = try {
                socket.accept()
            } catch (e: IOException) {
                if (socket.isClosed) break
                failures += 1
                if (failures == 1) {
                    log("accept failed err=${e.javaClass.simpleName}")
                    notifyAcceptFailed(broken = false)
                }
                // One failure is EMFILE or ECONNABORTED on a listener still bound, which must keep
                // answering. A run of them is a socket that no longer listens and never will.
                if (KnockPolicy.listenerBroken(failures)) {
                    if (retire(socket)) {
                        log("listener broken err=${e.javaClass.simpleName}")
                        journal("doorbell_listener", listOf("state" to "broken", "error" to e.javaClass.simpleName))
                        notifyAcceptFailed(broken = true)
                    }
                    break
                }
                backoffMs = KnockPolicy.acceptBackoffMs(backoffMs)
                try {
                    pause(backoffMs)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                continue
            }
            backoffMs = 0L
            failures = 0
            // One bad connection, or a failed close of it, must not stop the listener for every later knock.
            try {
                handle(peer)
            } catch (e: RuntimeException) {
                log("knock failed err=${e.javaClass.simpleName}")
            } finally {
                try {
                    peer.close()
                } catch (e: IOException) {
                    log("knock close failed err=${e.javaClass.simpleName}")
                }
            }
        }
    }

    /** Close [socket] if it is still the listener; false when a bind or close got there first. */
    private fun retire(socket: ServerSocket): Boolean {
        val current = synchronized(lock) {
            if (server !== socket) return@synchronized false
            server = null
            thread = null
            true
        }
        runCatching { socket.close() }
        return current
    }

    private fun notifyAcceptFailed(broken: Boolean) {
        try {
            onAcceptFailed(broken)
        } catch (e: RuntimeException) {
            log("accept report failed err=${e.javaClass.simpleName}")
        }
    }

    private fun handle(peer: Socket) {
        val startedMs = nowMs()
        val remoteIp = peer.inetAddress?.hostAddress
        val localIp = peer.localAddress?.hostAddress
        if (!peerAllowed(remoteIp) || !peerAllowed(localIp)) {
            drop(peerDrops, startedMs, "peer")
            return
        }
        if (!gate.tryAdmit(remoteIp!!, startedMs)) {
            rateRefusals.line(startedMs, "knock refused reason=rate")?.let { record(it, "doorbell_refused", "reason" to "rate") }
            return
        }
        val done = try {
            onAdmitted()
        } catch (e: RuntimeException) {
            log("admit report failed err=${e.javaClass.simpleName}")
            null
        }
        try {
            answer(peer, startedMs, remoteIp, localIp!!)
        } finally {
            try {
                done?.invoke()
            } catch (e: RuntimeException) {
                log("admit release failed err=${e.javaClass.simpleName}")
            }
        }
    }

    private fun answer(peer: Socket, startedMs: Long, remoteIp: String, localIp: String) {
        val deadline = startedMs + KnockProtocol.DEADLINE_MS
        val verdict = try {
            peer.tcpNoDelay = true
            val phoneNonce = nonce()
            val out = peer.getOutputStream()
            out.write((KnockProtocol.hello(phoneNonce) + "\n").toByteArray(StandardCharsets.UTF_8))
            out.flush()
            val line = KnockProtocol.readLine(peer.getInputStream()) {
                val left = deadline - nowMs()
                if (left <= 0) throw SocketTimeoutException()
                peer.soTimeout = left.toInt()
            }
            if (line == null) {
                drop(hangUps, startedMs, "hangup")
                return
            }
            KnockProtocol.verify(line, phoneNonce, localIp, peer.localPort, keyFor)
        } catch (e: IOException) {
            drop(drops, startedMs, "io", "error" to e.javaClass.simpleName)
            return
        }
        if (verdict !is KnockProtocol.Verdict.Valid) {
            proofRefusals.line(startedMs, "knock refused reason=proof")?.let { record(it, "doorbell_refused", "reason" to "proof") }
            return
        }
        // A reply that cannot be decided must not cost a genuine knock its answer.
        val reply = try {
            replyFor(verdict.tvId, verdict.keyId)
        } catch (e: RuntimeException) {
            KnockReply.CONNECT
        }
        try {
            if (nowMs() >= deadline) {
                drop(lateDrops, startedMs, "late")
                return
            }
            val out = peer.getOutputStream()
            out.write((KnockProtocol.ok(reply) + "\n").toByteArray(StandardCharsets.UTF_8))
            out.flush()
        } catch (e: IOException) {
            // The TV may not hear knockOk; the knock is still genuine, so the phone still answers it.
            log("knockOk unsent err=${e.javaClass.simpleName}")
        }
        log("knock ok ms=${nowMs() - startedMs}")
        onKnock(verdict.tvId, verdict.keyId, remoteIp, reply)
    }

    /** A connection closed with nothing more sent, [reason] one word; throttled per kind. */
    private fun drop(throttle: ThrottledLog, startedMs: Long, reason: String, vararg extra: Pair<String, Any?>) {
        val ms = nowMs() - startedMs
        throttle.line(startedMs, "knock dropped reason=$reason ms=$ms")?.let {
            record(it, "doorbell_drop", "reason" to reason, "ms" to ms, *extra)
        }
    }

    /** [line] is the throttled log text; its `unlogged=` count rides into the journal too. */
    private fun record(line: String, event: String, vararg fields: Pair<String, Any?>) {
        log(line)
        val unlogged = line.substringAfter(" unlogged=", "").toIntOrNull()
        val all = if (unlogged != null) fields.toList() + ("unlogged" to unlogged) else fields.toList()
        try {
            journal(event, all)
        } catch (e: RuntimeException) {
            log("journal failed err=${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val BACKLOG = 2
    }
}

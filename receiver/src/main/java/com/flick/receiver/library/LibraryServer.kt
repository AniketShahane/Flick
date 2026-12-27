package com.flick.receiver.library

import com.flick.receiver.net.ConnectionPermit
import com.flick.receiver.net.ConnectionPermitGate
import com.flick.receiver.util.FlickLog
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The TV end of `/library` (`docs/design/library-channel.md`). The control server applies
 * `/control`'s pre-read gates and hands the socket here; everything after that — the
 * library's own permit pool, the §4 handshake, the session — is this class's.
 *
 * [findKey] reads the pairing store and is only ever called with no lock of this class or
 * of [hub] held. [knockBook] learns where each proven phone's doorbell can be reached.
 */
class LibraryServer(
    private val tvId: () -> String,
    private val findKey: (tvId: String, keyId: String) -> String?,
    private val hub: TvLibrary,
    private val knockBook: KnockAddressBook? = null,
    private val knockTimes: KnockTimes? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val journal: (event: String, fields: List<Pair<String, Any?>>) -> Unit = { _, _ -> },
) {
    /** Told of every phone proven on control v2, with no lock of this class or the control server held. */
    @Volatile var onControlLinked: ((keyId: String) -> Unit)? = null

    /** One installed `/library` socket and when the TV last read a frame from it. */
    private class Live(val session: DefaultWebSocketSession, val keyId: String, heardAtMs: Long) {
        @Volatile var heardAtMs: Long = heardAtMs
        val probing = AtomicBoolean(false)

        /** The check [verifyQuiet] runs: cancelled when the socket ends, so it never holds the handler. */
        @Volatile var probe: Job? = null

        /** A check is out and has not seen the phone answer: a socket lost now was not heard to its end. */
        @Volatile var unverified = false
    }

    private val live: MutableSet<Live> = ConcurrentHashMap.newKeySet()

    /**
     * A handshake that has read a key and not yet been installed. A forget marks it, so a
     * proof finished against a key the TV has since removed installs nothing — the same
     * window `ControlServer`'s resume tickets close. `@Volatile` and lock-free, so marking
     * one from the forget path can never wait on anything.
     */
    private class Ticket(val keyId: String) {
        @Volatile var revoked = false
    }

    private val permits = ConnectionPermitGate(MAX_PREAUTH_CONNECTIONS, MAX_PREAUTH_CONNECTIONS_PER_PEER)
    private val tickets: MutableSet<Ticket> = ConcurrentHashMap.newKeySet()
    private val random = SecureRandom()

    /** Call after the pairing store has durably removed [keyId]. Takes no pairing lock. */
    fun forget(keyId: String) {
        tickets.forEach { if (it.keyId == keyId) it.revoked = true }
        hub.forget(keyId)
        knockBook?.forget(keyId)
    }

    /** Call after the pairing store has durably removed every key. */
    fun forgetAll() {
        tickets.forEach { it.revoked = true }
        hub.forgetAll()
        knockBook?.forgetAll()
    }

    /**
     * A phone proven on control v2 from [peer]. The phone listens for knocks on that same
     * host, and a DHCP move is otherwise learned only when `/library` opens, which needs a
     * knock that reaches it first. Call with no lock of the control server held.
     */
    fun onControlProven(keyId: String, peer: String) {
        knockBook?.recordPeer(keyId, peer) { findKey(tvId(), keyId) != null }
        onControlLinked?.invoke(keyId)
    }

    /** A frame read from [keyId]'s control socket at [atMs] (the [clock]'s time base). */
    fun onControlHeard(keyId: String, atMs: Long) {
        knockTimes?.onHeard(keyId, atMs)
    }

    /** [keyId]'s control socket ended at [atMs]; whether the phone closed it is not told apart there. */
    fun onControlEnded(keyId: String, atMs: Long) {
        knockTimes?.onLinkEnded(keyId, atMs, peerClosed = false)
    }

    /**
     * Checks every `/library` socket the TV has read nothing from for [quietMs]: one left by a
     * phone gone while the TV slept would otherwise hold every knock off until its 60-s ping
     * and 20-s timeout run out. Its ping is tightened for one round trip (the phone's Ktor
     * client answers pings itself), then restored; a dead one closes as a ping timeout, which
     * counts as lost and so owes the knock. Returns how many were checked.
     */
    fun verifyQuiet(quietMs: Long = VERIFY_QUIET_MS): Int {
        val now = clock()
        var checked = 0
        live.forEach { link ->
            val quietFor = now - link.heardAtMs
            if (quietFor < quietMs || !link.probing.compareAndSet(false, true)) return@forEach
            checked++
            link.unverified = true
            link.probe = link.session.launch {
                var alive = false
                try {
                    alive = link.session.verifyByPing(VERIFY_PING_INTERVAL_MS, VERIFY_PING_TIMEOUT_MS, PING_INTERVAL_MS, PING_TIMEOUT_MS) &&
                        link in live
                    if (alive) link.unverified = false
                } finally {
                    link.probing.set(false)
                    journal("library_verify", listOf("quiet_s" to quietFor / 1_000, "alive" to alive))
                }
            }
        }
        return checked
    }

    /** One `/library` socket that has passed the control server's binding, Host and peer gates. */
    suspend fun serve(session: DefaultWebSocketSession, peer: String, host: String, port: Int) {
        val permit = when (val decision = permits.tryAcquire(peer)) {
            is ConnectionPermit.Granted -> decision.permit
            ConnectionPermit.PeerLimit -> return session.closePolicy("preauth_limit scope=peer")
            ConnectionPermit.GlobalLimit -> return session.closePolicy("preauth_limit scope=global")
        }
        val ticket = AtomicReference<Ticket?>()
        try {
            val step = try {
                withTimeoutOrNull(AUTH_TIMEOUT_MS) { session.handshake(peer, host, port, ticket) }
            } finally {
                permit.release()
            }
            val proven = step as? LibraryHandshake.Step.Authenticated
            if (proven == null) {
                if (step == LibraryHandshake.Step.Deny) runCatching { session.send(Frame.Text(LibraryFrames.denied())) }
                return session.closePolicy(if (step == null) "auth_timeout" else "auth_refused")
            }
            session.serveSession(proven, ticket, peer)
        } finally {
            ticket.getAndSet(null)?.let(tickets::remove)
        }
    }

    private suspend fun DefaultWebSocketSession.handshake(
        peer: String,
        host: String,
        port: Int,
        ticket: AtomicReference<Ticket?>,
    ): LibraryHandshake.Step? {
        val machine = LibraryHandshake(
            tvId = tvId(),
            peerIp = peer,
            serverHost = host,
            serverPort = port,
            findKey = { claimedTvId, keyId ->
                // Registered BEFORE the store is read: a forget sweeping after this line
                // marks it, and one that wrote before the read leaves nothing to find.
                val claim = Ticket(keyId)
                tickets.add(claim)
                ticket.set(claim)
                findKey(claimedTvId, keyId)
            },
            newNonce = { LibraryAuth.randomNonce(random) },
        )
        for (frame in incoming) {
            if (frame !is Frame.Text || !frame.fin) return LibraryHandshake.Step.Violation
            when (val step = machine.onFrame(PhoneFrame.parse(frame.readText()))) {
                is LibraryHandshake.Step.Reply -> send(Frame.Text(step.frame))
                LibraryHandshake.Step.Ignore -> Unit
                else -> {
                    FlickLog.i("library", "handshake end step=${step::class.simpleName} peer=$peer")
                    return step
                }
            }
        }
        return null
    }

    /** The hub's handle on one installed socket: a bounded outbox and a single writer. */
    private class Link(private val session: DefaultWebSocketSession) : LibraryLinkHandle {
        val outbox = Channel<String>(OUTBOX_CAPACITY)
        private val closing = AtomicBoolean(false)

        /** Why the TV closed this socket itself; null while only the phone or the network can end it. */
        @Volatile var closedByTv: String? = null
            private set

        override fun send(frame: String) {
            if (closing.get()) return
            if (outbox.trySend(frame).isFailure) close(LibraryClose.OUTBOX_FULL.wire)
        }

        override fun close(reason: String) {
            if (!markClosing()) return
            closedByTv = reason
            session.launch { session.closePolicy("library_$reason") }
        }

        /** False when the socket was already closing. */
        fun markClosing(): Boolean {
            if (!closing.compareAndSet(false, true)) return false
            outbox.close()
            return true
        }
    }

    private suspend fun DefaultWebSocketSession.serveSession(
        proven: LibraryHandshake.Step.Authenticated,
        ticket: AtomicReference<Ticket?>,
        peer: String,
    ) {
        val link = Link(this)
        link.outbox.trySend(proven.readyFrame)
        val installed = hub.onAuthenticated(proven.keyId, link) { ticket.get()?.revoked != true }
        ticket.getAndSet(null)?.let(tickets::remove)
        if (!installed) {
            link.markClosing()
            FlickLog.i("library", "auth refused reason=forgotten keyIdFp=${FlickLog.fp(proven.keyId)}")
            runCatching { send(Frame.Text(LibraryFrames.denied())) }
            return closePolicy("auth_forgotten")
        }
        FlickLog.i("library", "auth ok keyIdFp=${FlickLog.fp(proven.keyId)}")
        val self = Live(this, proven.keyId, clock())
        live.add(self)
        knockTimes?.onHeard(proven.keyId, self.heardAtMs)
        // Its host is proven now: one a search found is not to be knocked ahead of it.
        knockTimes?.forgetFound(proven.keyId)
        // A phone gone without a close (Wi-Fi drop, process kill) otherwise stays linked, and
        // a linked phone holds every knock off. The phone's Ktor client answers pings itself.
        timeoutMillis = PING_TIMEOUT_MS
        pingIntervalMillis = PING_INTERVAL_MS
        val stillPaired = { findKey(tvId(), proven.keyId) != null }
        knockBook?.recordPeer(proven.keyId, peer, stillPaired)
        // runCatching: a send that fails because the socket went is the reader's to report.
        val writer = launch {
            runCatching { for (frame in link.outbox) send(Frame.Text(frame)) }
        }
        var violation: String? = null
        var end = LibraryClose.CANCELLED
        var threw = false
        try {
            while (true) {
                // Only the receive's own failure (a ping timeout, a broken socket) is the
                // socket's end; anything the loop body throws is a bug and reaches Ktor's log.
                // That failure must not escape: Ktor cancels the socket of a handler that
                // throws, which can beat its writer to the ping timeout's queued 1011.
                val received = incoming.receiveCatching()
                val frame = received.getOrNull()
                if (frame == null) {
                    val cause = received.exceptionOrNull()
                    if (cause is CancellationException) throw cause
                    threw = cause != null
                    break
                }
                self.heardAtMs = clock()
                knockTimes?.onHeard(proven.keyId, self.heardAtMs)
                val verdict = when (frame) {
                    is Frame.Text -> if (!frame.fin) {
                        TvLibrary.Verdict.CLOSE
                    } else {
                        val parsed = PhoneFrame.parse(frame.readText())
                        if (parsed is PhoneFrame.KnockAt) knockBook?.recordPort(proven.keyId, parsed.port, stillPaired)
                        hub.onFrame(link, parsed)
                    }
                    is Frame.Binary -> {
                        val thumb = if (frame.fin) PhoneFrame.thumbnail(frame.data) else null
                        if (thumb == null) {
                            TvLibrary.Verdict.CLOSE
                        } else {
                            hub.onThumbnail(link, thumb.first, thumb.second)
                            TvLibrary.Verdict.CONTINUE
                        }
                    }
                    else -> TvLibrary.Verdict.CLOSE
                }
                if (verdict == TvLibrary.Verdict.CLOSE) {
                    violation = frame.frameType.name
                    link.markClosing()
                    closePolicy("library_violation")
                    break
                }
            }
            end = if (violation != null) {
                LibraryClose.VIOLATION
            } else {
                val tvClosed = link.closedByTv
                // Ktor settles the close code on its writer, which can lag `incoming` closing.
                val reason = if (tvClosed != null) null else withTimeoutOrNull(CLOSE_SETTLE_MS) { closeReason.await() }
                LibraryClose.of(tvClosed, threw, reason?.code?.toInt(), reason?.message)
            }
        } catch (failure: Throwable) {
            // A bug in the loop body: the socket may be healthy, so no close code is coming.
            if (failure !is CancellationException) {
                threw = true
                end = LibraryClose.of(link.closedByTv, threw = true, closeCode = null, closeText = null)
            }
            throw failure
        } finally {
            live.remove(self)
            self.probe?.cancel()
            // An end that is not lost was a close over a working socket, so the phone was heard; CONTROL_LOST is the phone's own close.
            knockTimes?.onLinkEnded(
                proven.keyId, clock(), peerClosed = !end.lost || end == LibraryClose.CONTROL_LOST, unanswered = self.unverified,
            )
            hub.onClosed(link, end.lost)
            link.markClosing()
            writer.cancel()
            // Returning normally makes Ktor wait for its reader, which a dead socket holds for
            // minutes. A phone's own close still has its close handshake to finish.
            if (threw || (end.lost && end != LibraryClose.CONTROL_LOST)) cancel()
            val frame = violation?.let { " frame=$it" } ?: ""
            FlickLog.i("library", "close reason=${end.wire}$frame keyIdFp=${FlickLog.fp(proven.keyId)}")
        }
    }

    private companion object {
        const val MAX_PREAUTH_CONNECTIONS = 2
        const val MAX_PREAUTH_CONNECTIONS_PER_PEER = 1
        const val AUTH_TIMEOUT_MS = 6_000L
        const val PING_INTERVAL_MS = 60_000L
        const val PING_TIMEOUT_MS = 20_000L

        /** A socket quiet this long when the app comes back is checked before it may hold knocks off. */
        const val VERIFY_QUIET_MS = 30_000L
        const val VERIFY_PING_INTERVAL_MS = 1_000L
        const val VERIFY_PING_TIMEOUT_MS = 4_000L
        const val CLOSE_SETTLE_MS = 2_000L

        /** Far above any burst the hub sends; reaching it means the phone stopped reading. */
        const val OUTBOX_CAPACITY = 512

        suspend fun DefaultWebSocketSession.closePolicy(reason: String) {
            FlickLog.i("library", "close policy reason=$reason")
            runCatching { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "policy")) }
        }
    }
}

/**
 * Pings this session within [probeIntervalMs] and closes it as a ping timeout unless the peer
 * answers within [probeTimeoutMs]; then puts its own pinger back to [restoreIntervalMs] /
 * [restoreTimeoutMs]. Ktor 3.4.4 restarts its pinger whenever either value is set (measured in
 * `ControlEngineTest`), so the probe needs no frame of its own. True only if the session is
 * still open after the probe: one that closed inside it, even before its scope was cancelled,
 * proves nothing, and its pinger is left alone.
 */
internal suspend fun DefaultWebSocketSession.verifyByPing(
    probeIntervalMs: Long, probeTimeoutMs: Long, restoreIntervalMs: Long, restoreTimeoutMs: Long,
): Boolean {
    timeoutMillis = probeTimeoutMs
    pingIntervalMillis = probeIntervalMs
    delay(probeIntervalMs + probeTimeoutMs + VERIFY_SETTLE_MS)
    if (!isActive || closeReason.isCompleted) return false
    timeoutMillis = restoreTimeoutMs
    pingIntervalMillis = restoreIntervalMs
    return true
}

/** Past the probe's timeout, for the pinger's close to land before the values are restored. */
private const val VERIFY_SETTLE_MS = 500L

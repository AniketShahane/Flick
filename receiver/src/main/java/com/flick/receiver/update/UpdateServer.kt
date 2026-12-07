package com.flick.receiver.update

import com.flick.receiver.net.ConnectionPermit
import com.flick.receiver.net.ConnectionPermitGate
import com.flick.receiver.util.FlickLog
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** What the update server needs from the rest of the TV app. */
interface UpdateHost {
    val versionCode: Long
    val versionName: String

    /** §4: a cast preparing or active, or a film on screen. */
    suspend fun castBusy(): Boolean

    /** True when MainActivity is STARTED, after asking to come forward through the cast path if it was not. */
    suspend fun bringToFront(timeoutMs: Long): Boolean

    fun installAllowed(): Boolean
    fun freeCacheBytes(): Long
    fun transferFile(): File
}

/** The §8 marker's writer. */
interface InstallMarkerWriter {
    fun write(marker: InstallMarker): Boolean
    fun clear()
}

/** What the TV shows about an update. */
sealed interface UpdateUi {
    data object Idle : UpdateUi
    data class Receiving(val received: Long, val size: Long) : UpdateUi
    data object Installing : UpdateUi

    /** [reason] null: the phone or the network ended the transfer. */
    data class Failed(val reason: UpdateFailure?) : UpdateUi
    data object InstallBlocked : UpdateUi
}

/**
 * The TV end of `/update` (`docs/design/update-channel.md`). The control server applies
 * `/control`'s pre-read gates and hands the socket here; the permit pool, the §3 handshake
 * and the session are this class's.
 *
 * [findKey] reads the pairing store and is called with no lock of this class held.
 */
class UpdateServer(
    private val tvId: () -> String,
    private val findKey: (tvId: String, keyId: String) -> String?,
    private val host: UpdateHost,
    private val inspector: ApkInspector,
    private val running: () -> RunningFacts,
    private val installer: SelfInstaller,
    private val marker: InstallMarkerWriter,
    scope: CoroutineScope,
    installEvents: Flow<InstallEvent> = UpdateInstallEvents.events,
    private val clock: () -> Long,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val journal: (versionCode: Long, outcome: String) -> Unit = UpdateJournal::offer,
) {
    private class Ticket(val keyId: String) {
        @Volatile var revoked = false
    }

    private class Link(val keyId: String, val session: DefaultWebSocketSession) {
        val closing = AtomicBoolean(false)

        fun closeForForget() {
            if (!closing.compareAndSet(false, true)) return
            session.launch { session.closeWith(CloseReason.Codes.VIOLATED_POLICY, "forgotten") }
        }
    }

    /** A commit Android has not answered yet. [link] is the socket to tell, while it lasts. */
    private class PendingInstall(val sessionId: Int, val untilMs: Long, @Volatile var link: Link?)

    private sealed interface PreOffer {
        data class Offered(val offer: UpdateOffer) : PreOffer
        data object Ended : PreOffer
        data class Violation(val what: String) : PreOffer
    }

    private sealed interface TransferEnd {
        data class Complete(val sha256: String) : TransferEnd
        data class Failed(val reason: UpdateFailure) : TransferEnd
        data class Violation(val what: String) : TransferEnd
        data object Ended : TransferEnd
    }

    private val permits = ConnectionPermitGate(MAX_PREAUTH_CONNECTIONS, MAX_PREAUTH_CONNECTIONS_PER_PEER)
    private val tickets: MutableSet<Ticket> = ConcurrentHashMap.newKeySet()
    private val links: MutableSet<Link> = ConcurrentHashMap.newKeySet()
    private val offerHolder = AtomicReference<Link?>(null)
    private val pending = AtomicReference<PendingInstall?>(null)
    private val random = SecureRandom()

    private val _ui = MutableStateFlow<UpdateUi>(UpdateUi.Idle)
    val ui: StateFlow<UpdateUi> = _ui

    init {
        scope.launch { installEvents.collect(::onInstallEvent) }
    }

    /** Call after the pairing store has durably removed [keyId]. A committed install is not recalled. */
    fun forget(keyId: String) {
        tickets.forEach { if (it.keyId == keyId) it.revoked = true }
        links.forEach { if (it.keyId == keyId) it.closeForForget() }
    }

    /** Call after the pairing store has durably removed every key. */
    fun forgetAll() {
        tickets.forEach { it.revoked = true }
        links.forEach { it.closeForForget() }
    }

    /** Clears a failure message or the install-blocked card; anything in progress stays. */
    fun dismissNotice() {
        val current = _ui.value
        if (current is UpdateUi.Failed || current == UpdateUi.InstallBlocked) _ui.compareAndSet(current, UpdateUi.Idle)
    }

    /** One `/update` socket that has passed the control server's binding, Host and peer gates. */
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
            val proven = step as? UpdateHandshake.Step.Authenticated
            if (proven == null) {
                if (step == UpdateHandshake.Step.Deny) runCatching { session.send(Frame.Text(UpdateFrames.denied())) }
                return session.closePolicy(if (step == null) "auth_timeout" else "auth_refused")
            }
            val link = Link(proven.keyId, session)
            // Registered before the ticket is read: a forget after this line finds the link,
            // and one before it has marked the ticket.
            links.add(link)
            try {
                if (ticket.get()?.revoked == true) {
                    FlickLog.i("update", "auth refused reason=forgotten keyIdFp=${FlickLog.fp(proven.keyId)}")
                    runCatching { session.send(Frame.Text(UpdateFrames.denied())) }
                    return session.closePolicy("auth_forgotten")
                }
                ticket.getAndSet(null)?.let(tickets::remove)
                session.serveSession(link, proven.readyFrame)
            } finally {
                links.remove(link)
                offerHolder.compareAndSet(link, null)
                pending.get()?.let { if (it.link === link) it.link = null }
            }
        } finally {
            ticket.getAndSet(null)?.let(tickets::remove)
        }
    }

    private suspend fun DefaultWebSocketSession.handshake(
        peer: String,
        host: String,
        port: Int,
        ticket: AtomicReference<Ticket?>,
    ): UpdateHandshake.Step? {
        val machine = UpdateHandshake(
            tvId = tvId(),
            peerIp = peer,
            serverHost = host,
            serverPort = port,
            findKey = { claimedTvId, keyId ->
                val claim = Ticket(keyId)
                tickets.add(claim)
                ticket.set(claim)
                findKey(claimedTvId, keyId)
            },
            newNonce = { UpdateAuth.randomNonce(random) },
        )
        for (frame in incoming) {
            if (frame !is Frame.Text || !frame.fin) return UpdateHandshake.Step.Violation
            when (val step = machine.onFrame(UpdatePhoneFrame.parse(frame.readText()))) {
                is UpdateHandshake.Step.Reply -> send(Frame.Text(step.frame))
                UpdateHandshake.Step.Ignore -> Unit
                else -> {
                    FlickLog.i("update", "handshake end step=${step::class.simpleName}")
                    return step
                }
            }
        }
        return null
    }

    private fun installPending(): Boolean {
        val current = pending.get() ?: return false
        if (clock() < current.untilMs) return true
        pending.compareAndSet(current, null)
        return false
    }

    private suspend fun DefaultWebSocketSession.serveSession(link: Link, readyFrame: String) {
        FlickLog.i("update", "auth ok keyIdFp=${FlickLog.fp(link.keyId)}")
        // A send fails only when the socket has gone, which ends the session either way.
        if (runCatching { send(Frame.Text(readyFrame)) }.isFailure) return
        // §2: a session that authenticates while another holds an offer is refused any offer.
        val refuseAll = offerHolder.get() != null || installPending()
        val busy = refuseAll || host.castBusy()
        val installAllowed = host.installAllowed()
        if (runCatching { send(Frame.Text(UpdateFrames.status(host.versionCode, host.versionName, installAllowed, busy))) }.isFailure) return
        FlickLog.i("update", "status versionCode=${host.versionCode} installAllowed=$installAllowed busy=$busy")

        val offer = when (val pre = withTimeoutOrNull(NO_OFFER_MS) { awaitOffer() }) {
            null -> return closeWith(CloseReason.Codes.NORMAL, "no_offer")
            PreOffer.Ended -> return
            is PreOffer.Violation -> return closePolicy("violation frame=${pre.what}")
            is PreOffer.Offered -> pre.offer
        }
        FlickLog.i("update", "offer versionCode=${offer.versionCode} size=${offer.size}")
        val claimed = !refuseAll && !link.closing.get() && offerHolder.compareAndSet(null, link)
        val refusal = UpdateOfferPolicy.decide(offer, offerFacts(claimed))
        if (refusal != null) {
            if (claimed) offerHolder.compareAndSet(link, null)
            if (refusal == UpdateRefusal.INSTALL_BLOCKED) _ui.value = UpdateUi.InstallBlocked
            FlickLog.i("update", "refused reason=${refusal.wire}")
            journal(offer.versionCode, UpdateOutcome.refused(refusal))
            runCatching { send(Frame.Text(UpdateFrames.refused(refusal))) }
            return closeWith(CloseReason.Codes.NORMAL, "refused")
        }
        receiveAndInstall(link, offer)
    }

    private fun offerFacts(claimed: Boolean) = object : UpdateOfferFacts {
        override suspend fun busy(): Boolean = !claimed || installPending() || host.castBusy()
        override fun runningVersionCode(): Long = host.versionCode
        override fun freeCacheBytes(): Long = host.freeCacheBytes()
        override suspend fun bringToFront(timeoutMs: Long): Boolean = host.bringToFront(timeoutMs)
        override fun installAllowed(): Boolean = host.installAllowed()
    }

    private suspend fun DefaultWebSocketSession.awaitOffer(): PreOffer {
        while (true) {
            val frame = receiveOrNull() ?: return PreOffer.Ended
            if (frame !is Frame.Text || !frame.fin) return PreOffer.Violation(frame.frameType.name)
            when (val parsed = UpdatePhoneFrame.parse(frame.readText())) {
                is UpdatePhoneFrame.Offer -> return PreOffer.Offered(parsed.offer)
                is UpdatePhoneFrame.Unknown -> FlickLog.i("update", "ignored t=${parsed.type.take(32)}")
                else -> return PreOffer.Violation(parsed::class.simpleName ?: "frame")
            }
        }
    }

    private suspend fun DefaultWebSocketSession.receiveAndInstall(link: Link, offer: UpdateOffer) {
        val file = host.transferFile()
        var handedOver = false
        try {
            _ui.value = UpdateUi.Receiving(0L, offer.size)
            if (runCatching { send(Frame.Text(UpdateFrames.accept())) }.isFailure) {
                _ui.value = UpdateUi.Failed(null)
                return
            }
            val end = receiveFile(file, offer)
            FlickLog.i("update", "transfer end=${end::class.simpleName}")
            val sha256 = when (end) {
                is TransferEnd.Complete -> end.sha256
                is TransferEnd.Failed -> return fail(offer, end.reason, file)
                is TransferEnd.Violation -> {
                    _ui.value = UpdateUi.Failed(null)
                    return closePolicy("violation frame=${end.what}")
                }
                TransferEnd.Ended -> {
                    _ui.value = UpdateUi.Failed(null)
                    return
                }
            }
            _ui.value = UpdateUi.Installing
            val runningNow = running()
            val failure = withContext(Dispatchers.IO) {
                UpdateVerification.verify(offer, sha256, runningNow) { inspector.inspect(file.path) }
            }
            if (failure != null) {
                FlickLog.i("update", "verify failed reason=${failure.wire}")
                return fail(offer, failure, file)
            }
            if (!marker.write(InstallMarker(offer.versionCode, wallClock()))) return fail(offer, UpdateFailure.STORAGE, file)
            val sessionId = try {
                withContext(Dispatchers.IO) { installer.install(file, offer.size, offer.versionCode) }
            } catch (failure: Exception) {
                FlickLog.w("update", "install commit failed", failure)
                marker.clear()
                return fail(offer, UpdateFailure.INSTALL, file)
            }
            handedOver = true
            pending.set(PendingInstall(sessionId, clock() + INSTALL_WAIT_MS, link))
            FlickLog.i("update", "installing versionCode=${offer.versionCode} session=$sessionId")
            journal(offer.versionCode, UpdateOutcome.INSTALLING)
            runCatching { send(Frame.Text(UpdateFrames.installing())) }
            awaitInstall(sessionId)
        } finally {
            if (!handedOver) withContext(NonCancellable + Dispatchers.IO) { file.delete() }
        }
    }

    private suspend fun DefaultWebSocketSession.receiveFile(file: File, offer: UpdateOffer): TransferEnd {
        val transfer = UpdateTransfer(offer.size, clock())
        val digest = MessageDigest.getInstance("SHA-256")
        val out = try {
            withContext(Dispatchers.IO) {
                file.parentFile?.mkdirs()
                file.delete()
                FileOutputStream(file)
            }
        } catch (failure: IOException) {
            FlickLog.w("update", "transfer file did not open", failure)
            return TransferEnd.Failed(UpdateFailure.STORAGE)
        }
        var shownPercent = 0L
        try {
            while (true) {
                val budget = transfer.waitBudgetMs(clock())
                if (budget < 0) return TransferEnd.Failed(UpdateFailure.TIMEOUT)
                val received = withTimeoutOrNull(budget.coerceAtLeast(1L)) { incoming.receiveCatching() }
                    ?: return TransferEnd.Failed(UpdateFailure.TIMEOUT)
                val frame = received.getOrNull()
                if (frame == null) {
                    val cause = received.exceptionOrNull()
                    if (cause is CancellationException) throw cause
                    return TransferEnd.Ended
                }
                when (frame) {
                    is Frame.Binary -> {
                        if (!frame.fin) return TransferEnd.Violation("binary_fragment")
                        val data = frame.data
                        val verdict = transfer.onFrame(data.size, clock())
                        when (verdict) {
                            UpdateTransfer.Verdict.VIOLATION -> return TransferEnd.Violation("binary bytes=${data.size} received=${transfer.received}")
                            UpdateTransfer.Verdict.TIMEOUT -> return TransferEnd.Failed(UpdateFailure.TIMEOUT)
                            UpdateTransfer.Verdict.MORE, UpdateTransfer.Verdict.COMPLETE -> Unit
                        }
                        try {
                            withContext(Dispatchers.IO) {
                                out.write(data)
                                if (verdict == UpdateTransfer.Verdict.COMPLETE) {
                                    out.flush()
                                    out.fd.sync()
                                }
                            }
                        } catch (failure: IOException) {
                            FlickLog.w("update", "transfer write failed received=${transfer.received}", failure)
                            return TransferEnd.Failed(UpdateFailure.STORAGE)
                        }
                        digest.update(data)
                        val percent = transfer.received * 100 / offer.size
                        if (percent != shownPercent || verdict == UpdateTransfer.Verdict.COMPLETE) {
                            shownPercent = percent
                            _ui.value = UpdateUi.Receiving(transfer.received, offer.size)
                        }
                        if (verdict == UpdateTransfer.Verdict.COMPLETE) return TransferEnd.Complete(hex(digest.digest()))
                    }
                    is Frame.Text -> {
                        if (!frame.fin) return TransferEnd.Violation("text_fragment")
                        // §6: during the transfer anything but updCancel is a violation, an unknown type included.
                        val parsed = UpdatePhoneFrame.parse(frame.readText())
                        if (parsed == UpdatePhoneFrame.Cancel) return TransferEnd.Failed(UpdateFailure.CANCELLED)
                        return TransferEnd.Violation(parsed::class.simpleName ?: "text")
                    }
                    else -> return TransferEnd.Violation(frame.frameType.name)
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { out.close() } }
        }
    }

    private suspend fun DefaultWebSocketSession.awaitInstall(sessionId: Int) {
        val ended = withTimeoutOrNull(INSTALL_WAIT_MS) {
            while (true) {
                val frame = receiveOrNull() ?: break
                if (frame !is Frame.Text || !frame.fin) {
                    closePolicy("violation after commit frame=${frame.frameType.name}")
                    break
                }
                when (val parsed = UpdatePhoneFrame.parse(frame.readText())) {
                    // Too late to stop: Android already has the commit (§3, not recalled).
                    UpdatePhoneFrame.Cancel -> FlickLog.i("update", "cancel after commit ignored")
                    is UpdatePhoneFrame.Unknown -> FlickLog.i("update", "ignored t=${parsed.type.take(32)}")
                    else -> {
                        closePolicy("violation after commit frame=${parsed::class.simpleName}")
                        break
                    }
                }
            }
        }
        if (ended == null) {
            FlickLog.i("update", "install unanswered session=$sessionId")
            closeWith(CloseReason.Codes.NORMAL, "install_wait")
            _ui.compareAndSet(UpdateUi.Installing, UpdateUi.Idle)
        }
    }

    private fun onInstallEvent(event: InstallEvent) {
        val current = pending.get()?.takeIf { it.sessionId == event.sessionId } ?: return
        val link = current.link
        when (event) {
            is InstallEvent.Confirming -> {
                FlickLog.i("update", "confirm session=${event.sessionId}")
                val session = link?.session ?: return
                session.launch { runCatching { session.send(Frame.Text(UpdateFrames.confirm())) } }
            }
            is InstallEvent.Failed -> {
                pending.compareAndSet(current, null)
                _ui.value = UpdateUi.Failed(UpdateFailure.INSTALL)
                val session = link?.session ?: return
                session.launch {
                    runCatching { session.send(Frame.Text(UpdateFrames.failed(UpdateFailure.INSTALL))) }
                    session.closeWith(CloseReason.Codes.NORMAL, "install_failed")
                }
            }
        }
    }

    /** §7: the file is gone before the phone hears why. */
    private suspend fun DefaultWebSocketSession.fail(offer: UpdateOffer, reason: UpdateFailure, file: File) {
        withContext(Dispatchers.IO) { file.delete() }
        _ui.value = UpdateUi.Failed(reason)
        FlickLog.i("update", "failed reason=${reason.wire} versionCode=${offer.versionCode}")
        journal(offer.versionCode, UpdateOutcome.failed(reason))
        runCatching { send(Frame.Text(UpdateFrames.failed(reason))) }
        closeWith(CloseReason.Codes.NORMAL, "failed")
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

    private companion object {
        const val MAX_PREAUTH_CONNECTIONS = 1
        const val MAX_PREAUTH_CONNECTIONS_PER_PEER = 1
        const val AUTH_TIMEOUT_MS = 6_000L
        const val NO_OFFER_MS = 30_000L

        /** How long a commit Android has not answered keeps the TV busy; the marker's freshness window. */
        const val INSTALL_WAIT_MS = InstallMarkerPolicy.FRESH_MS

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

        suspend fun DefaultWebSocketSession.closePolicy(reason: String) {
            FlickLog.i("update", "close policy reason=$reason")
            runCatching { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "policy")) }
        }

        suspend fun DefaultWebSocketSession.closeWith(code: CloseReason.Codes, reason: String) {
            FlickLog.i("update", "close code=${code.code} reason=$reason")
            runCatching { close(CloseReason(code, reason)) }
        }
    }
}

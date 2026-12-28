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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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

    /** A fresh file for one offer, under the app's private cache. */
    fun newTransferFile(): File

    /** The offer that took [file] has ended; the start-up sweep may delete it again. */
    fun releaseTransferFile(file: File)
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

/** The socket one authenticated session owns, and the handler serving it. */
internal class UpdateLink(val keyId: String, val session: DefaultWebSocketSession, private val handler: Job?) {
    /** Set once by a forget; the session checks it at each frame and before the marker and the commit. */
    val forgotten = AtomicBoolean(false)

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
internal class UpdateTicket(val keyId: String) {
    @Volatile var revoked = false
}

/** A commit Android has not answered yet. [link] is the socket to tell, while it lasts. */
internal class PendingInstall(val sessionId: Int, val untilMs: Long, @Volatile var link: UpdateLink?) {
    val confirmed = AtomicBoolean(false)
}

/**
 * The update state of the whole process. [UpdateServer] is composition-scoped, and a new
 * composition builds a new one while the old one's socket may still be finishing; the
 * one offer (§2), the unanswered commit, the card and what a forget must reach must not be
 * duplicated with it.
 */
class UpdateSlot internal constructor() {
    internal val tickets: MutableSet<UpdateTicket> = ConcurrentHashMap.newKeySet()
    internal val links: MutableSet<UpdateLink> = ConcurrentHashMap.newKeySet()
    internal val offerHolder = AtomicReference<UpdateLink?>(null)
    internal val pending = AtomicReference<PendingInstall?>(null)
    internal val ui = MutableStateFlow<UpdateUi>(UpdateUi.Idle)

    companion object {
        val process = UpdateSlot()
    }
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
    private val scope: CoroutineScope,
    installEvents: Flow<InstallEvent> = UpdateInstallEvents.events,
    private val clock: () -> Long,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val journal: (versionCode: Long, outcome: String) -> Unit = UpdateJournal::offer,
    private val result: (List<Pair<String, Any?>>) -> Unit = UpdateJournal::result,
    private val slot: UpdateSlot = UpdateSlot.process,
) {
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
        data object Forgotten : TransferEnd
    }

    /** The one §12 line that ends an offer on the TV's side; later calls are no-ops. */
    private inner class OfferEnd(private val versionCode: Long) {
        var written = false
            private set

        fun line(outcome: String) {
            if (written) return
            written = true
            journal(versionCode, outcome)
        }
    }

    private val permits = ConnectionPermitGate(UpdateLimits.MAX_PREAUTH_CONNECTIONS, UpdateLimits.MAX_PREAUTH_CONNECTIONS_PER_PEER)
    private val tickets = slot.tickets
    private val links = slot.links
    private val random = SecureRandom()

    private val _ui = slot.ui
    val ui: StateFlow<UpdateUi> = _ui

    init {
        scope.launch { installEvents.collect(::onInstallEvent) }
        slot.pending.get()?.let(::expireLater)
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
        val ticket = AtomicReference<UpdateTicket?>()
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
            val link = UpdateLink(proven.keyId, session, currentCoroutineContext()[Job])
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
                slot.offerHolder.compareAndSet(link, null)
                slot.pending.get()?.let { if (it.link === link) it.link = null }
            }
        } finally {
            ticket.getAndSet(null)?.let(tickets::remove)
        }
    }

    private suspend fun DefaultWebSocketSession.handshake(
        peer: String,
        host: String,
        port: Int,
        ticket: AtomicReference<UpdateTicket?>,
    ): UpdateHandshake.Step? {
        val machine = UpdateHandshake(
            tvId = tvId(),
            peerIp = peer,
            serverHost = host,
            serverPort = port,
            findKey = { claimedTvId, keyId ->
                val claim = UpdateTicket(keyId)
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
        val current = slot.pending.get() ?: return false
        if (clock() < current.untilMs) return true
        slot.pending.compareAndSet(current, null)
        return false
    }

    /** Clears a commit Android never answered, and its card, even when no socket is left to wait on it. */
    private fun expireLater(current: PendingInstall) {
        scope.launch {
            delay((current.untilMs - clock()).coerceAtLeast(0L))
            if (slot.pending.compareAndSet(current, null)) _ui.compareAndSet(UpdateUi.Installing, UpdateUi.Idle)
        }
    }

    private suspend fun DefaultWebSocketSession.serveSession(link: UpdateLink, readyFrame: String) {
        FlickLog.i("update", "auth ok keyIdFp=${FlickLog.fp(link.keyId)}")
        // A send fails only when the socket has gone, which ends the session either way.
        if (runCatching { send(Frame.Text(readyFrame)) }.isFailure) return
        // §2: a session that authenticates while another holds an offer is refused any offer.
        val refuseAll = slot.offerHolder.get() != null || installPending()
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
        val claimed = !refuseAll && !link.forgotten.get() && slot.offerHolder.compareAndSet(null, link)
        val refusal = UpdateOfferPolicy.decide(offer, offerFacts(claimed))
        if (refusal != null) {
            if (claimed) slot.offerHolder.compareAndSet(link, null)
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

    private suspend fun DefaultWebSocketSession.receiveAndInstall(link: UpdateLink, offer: UpdateOffer) {
        val file = host.newTransferFile()
        val end = OfferEnd(offer.versionCode)
        var handedOver = false
        try {
            _ui.value = UpdateUi.Receiving(0L, offer.size)
            if (runCatching { send(Frame.Text(UpdateFrames.accept())) }.isFailure) return
            val transfer = receiveFile(link, file, offer)
            FlickLog.i("update", "transfer end=${transfer::class.simpleName}")
            val sha256 = when (transfer) {
                is TransferEnd.Complete -> transfer.sha256
                is TransferEnd.Failed -> return fail(offer, transfer.reason, file, end)
                is TransferEnd.Violation -> {
                    end.line(UpdateOutcome.VIOLATION)
                    return closePolicy("violation frame=${transfer.what}")
                }
                // The forget closes the socket itself.
                TransferEnd.Ended, TransferEnd.Forgotten -> return
            }
            _ui.value = UpdateUi.Installing
            val runningNow = running()
            val failure = withContext(Dispatchers.IO) {
                UpdateVerification.verify(offer, sha256, runningNow) { inspector.inspect(file.path) }
            }
            if (failure != null) {
                FlickLog.i("update", "verify failed reason=${failure.wire}")
                return fail(offer, failure, file, end)
            }
            if (link.forgotten.get()) {
                FlickLog.i("update", "abandoned reason=forgotten stage=verified")
                return
            }
            if (!marker.write(InstallMarker(offer.versionCode, wallClock()))) return fail(offer, UpdateFailure.STORAGE, file, end)
            val sessionId = commit(link, offer, file, end) ?: return
            handedOver = true
            result(UpdateJournal.resultFields("commit", "ok", runningNow.versionCode, offer.versionCode))
            FlickLog.i("update", "installing versionCode=${offer.versionCode} session=$sessionId")
            end.line(UpdateOutcome.INSTALLING)
            runCatching { send(Frame.Text(UpdateFrames.installing())) }
            awaitInstall(sessionId)
        } finally {
            if (!handedOver) {
                withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                // Whatever ended this before Android had the file (a drop, a forget, the engine
                // stopping), the card must not stay up.
                val shown = _ui.value
                if (shown is UpdateUi.Receiving || shown == UpdateUi.Installing) _ui.compareAndSet(shown, UpdateUi.Failed(null))
            }
            host.releaseTransferFile(file)
            end.line(UpdateOutcome.DROPPED)
        }
    }

    /**
     * Stages the verified file with Android, looks again (§7), then commits. Returns the
     * session id once Android has the commit, or null after the offer ended here. The marker
     * is written; it is cleared on every path that commits nothing.
     */
    private suspend fun DefaultWebSocketSession.commit(link: UpdateLink, offer: UpdateOffer, file: File, end: OfferEnd): Int? {
        var sessionId = -1
        var mine: PendingInstall? = null
        var committed = false
        val undo = {
            if (sessionId >= 0) installer.abandon(sessionId)
            mine?.let { slot.pending.compareAndSet(it, null) }
            marker.clear()
        }
        try {
            // A forget cancels this handler; the copy finishes and is then abandoned below.
            sessionId = withContext(NonCancellable + Dispatchers.IO) { installer.stage(file, offer.size) }
            currentCoroutineContext().ensureActive()
            val castBusy = host.castBusy()
            val forgotten = link.forgotten.get()
            if (!UpdateCommitPolicy.mayCommit(castBusy, forgotten)) {
                FlickLog.i("update", "commit abandoned castBusy=$castBusy forgotten=$forgotten")
                withContext(NonCancellable + Dispatchers.IO) { undo() }
                fail(offer, UpdateFailure.INSTALL, file, end)
                return null
            }
            // Before the commit: Android's answer can arrive before commit() returns.
            mine = PendingInstall(sessionId, clock() + INSTALL_WAIT_MS, link)
            slot.pending.set(mine)
            withContext(NonCancellable + Dispatchers.IO) { installer.commit(sessionId, offer.versionCode) }
            committed = true
        } catch (cancelled: CancellationException) {
            if (!committed) withContext(NonCancellable + Dispatchers.IO) { undo() }
            throw cancelled
        } catch (failure: Exception) {
            FlickLog.w("update", "install commit failed", failure)
            withContext(NonCancellable + Dispatchers.IO) { undo() }
            fail(offer, UpdateFailure.INSTALL, file, end)
            return null
        }
        expireLater(mine)
        return sessionId
    }

    private suspend fun DefaultWebSocketSession.receiveFile(link: UpdateLink, file: File, offer: UpdateOffer): TransferEnd {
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
                if (link.forgotten.get()) return TransferEnd.Forgotten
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

    /** §7: a Close frame after `updInstalling` tells the phone the install did not happen. */
    private suspend fun DefaultWebSocketSession.awaitInstall(sessionId: Int) {
        val untilMs = slot.pending.get()?.takeIf { it.sessionId == sessionId }?.untilMs ?: (clock() + INSTALL_WAIT_MS)
        val ended = withTimeoutOrNull((untilMs - clock()).coerceAtLeast(1L)) {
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
        val current = slot.pending.get()?.takeIf { it.sessionId == event.sessionId } ?: return
        val link = current.link
        when (event) {
            is InstallEvent.Confirming -> {
                // Every live server collects the same events; one of them tells the phone.
                if (!current.confirmed.compareAndSet(false, true)) return
                FlickLog.i("update", "confirm session=${event.sessionId}")
                val session = link?.session ?: return
                session.launch { runCatching { session.send(Frame.Text(UpdateFrames.confirm())) } }
            }
            is InstallEvent.Failed -> {
                if (!slot.pending.compareAndSet(current, null)) return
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
    private suspend fun DefaultWebSocketSession.fail(offer: UpdateOffer, reason: UpdateFailure, file: File, end: OfferEnd) {
        _ui.value = UpdateUi.Failed(reason)
        FlickLog.i("update", "failed reason=${reason.wire} versionCode=${offer.versionCode}")
        result(UpdateJournal.resultFields(UpdateJournal.stepOf(reason), "fail", runCatching { running().versionCode }.getOrDefault(-1L), offer.versionCode, reason.name))
        end.line(UpdateOutcome.failed(reason))
        withContext(NonCancellable + Dispatchers.IO) { file.delete() }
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

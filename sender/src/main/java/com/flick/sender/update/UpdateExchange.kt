package com.flick.sender.update

import com.flick.sender.library.LibraryLink
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream

/** One frame off the update socket, as the exchange sees it. */
internal sealed interface WireFrame {
    data class Text(val text: String) : WireFrame

    /** A binary or fragmented frame: never valid from the TV (§2). */
    data object Other : WireFrame

    /** The socket ended without a Close frame. */
    data object End : WireFrame

    /** The TV sent a Close frame (§7: after `updInstalling` this means nothing was installed). */
    data object Closed : WireFrame
}

/** The socket under an [UpdateExchange]. Ktor's in the app, a scripted one in tests. */
internal interface UpdateWire {
    /** Suspends while the outgoing queue is full: the transfer's only back-pressure. */
    suspend fun sendText(text: String)
    suspend fun sendBinary(bytes: ByteArray)
    suspend fun receive(): WireFrame
    suspend fun close(code: Short)
}

internal object CloseCodes {
    const val NORMAL: Short = 1000
    const val VIOLATED: Short = 1008
}

/** How one update session ended. */
sealed interface UpdateOutcome {
    data class Status(val tv: TvBuildStatus) : UpdateOutcome

    /** HTTP 404 on the upgrade: a TV from before the update channel. */
    data object Unsupported : UpdateOutcome
    data class Refused(val reason: UpdateRefusal) : UpdateOutcome
    data class Failed(val reason: UpdateFailure) : UpdateOutcome

    /** The socket ended without a Close frame after `updInstalling`: Android is replacing the TV app (§7). */
    data object Restarting : UpdateOutcome

    /** The TV sent a Close frame after `updInstalling`: the install did not happen (§7). */
    data object Unfinished : UpdateOutcome

    /** The person cancelled: before the answer the socket was closed; after it the TV dropped the partial file. */
    data object Cancelled : UpdateOutcome

    /** Anything else: a denied or failed handshake, a protocol violation, a lost socket. Log text only. */
    data class Broken(val reason: String) : UpdateOutcome
}

sealed interface InstallEvent {
    data class Status(val tv: TvBuildStatus) : InstallEvent
    data class Accepted(val total: Long) : InstallEvent
    data class Sent(val bytes: Long, val total: Long) : InstallEvent
    data object Installing : InstallEvent
    data object Confirm : InstallEvent
}

/**
 * The frames of one update session (contract §3–7) over an [UpdateWire]. Knows nothing of
 * Ktor, so every rule here runs under test.
 */
internal class UpdateExchange(
    private val wire: UpdateWire,
    private val target: LibraryLink.Target,
    private val log: (String) -> Unit = {},
) {
    sealed interface Auth {
        data class Ok(val status: TvBuildStatus) : Auth
        data class Broken(val reason: String) : Auth
    }

    /**
     * §3 then §4. On every failure the socket has been closed and nothing past the failing
     * step was sent.
     */
    suspend fun authenticate(clientNonce: String = UpdateProtocol.randomNonce()): Auth {
        sendText(UpdateFrames.hello(target.tvId, target.keyId, clientNonce))
        val challenge = when (val frame = receivePreAuth()) {
            is TvUpdateFrame.Challenge -> frame
            TvUpdateFrame.Denied -> return refuse("denied", CloseCodes.NORMAL)
            null -> return Auth.Broken("closed")
            else -> return refuse("challenge", CloseCodes.VIOLATED)
        }
        // The proof covers only facts this phone already holds from its authenticated control
        // session, so any disagreement ends the session before a proof is computed.
        if (challenge.tvId != target.tvId || challenge.keyId != target.keyId ||
            challenge.clientNonce != clientNonce || challenge.serverNonce == clientNonce ||
            challenge.peerIp != target.peerIp || challenge.serverHost != target.host ||
            challenge.serverPort != target.port
        ) {
            return refuse("mismatch", CloseCodes.NORMAL)
        }
        val clientProof = UpdateAuth.proof(
            target.key, UpdateAuth.CLIENT, target.tvId, target.keyId, clientNonce, challenge.serverNonce,
            target.peerIp, target.host, target.port,
        )
        sendText(UpdateFrames.proof(clientNonce, challenge.serverNonce, clientProof))
        val ready = when (val frame = receivePreAuth()) {
            is TvUpdateFrame.Ready -> frame
            TvUpdateFrame.Denied -> return refuse("denied", CloseCodes.NORMAL)
            null -> return Auth.Broken("closed")
            else -> return refuse("ready", CloseCodes.VIOLATED)
        }
        val expected = UpdateAuth.proof(
            target.key, UpdateAuth.SERVER, target.tvId, target.keyId, clientNonce, challenge.serverNonce,
            target.peerIp, target.host, target.port,
        )
        if (ready.serverNonce != challenge.serverNonce || !UpdateAuth.constantTimeEquals(expected, ready.proof)) {
            return refuse("server_proof", CloseCodes.NORMAL)
        }
        while (true) {
            when (val frame = receiveAuthenticated()) {
                is Inbound.Frame -> when (val f = frame.frame) {
                    is TvUpdateFrame.Status -> return Auth.Ok(f.status)
                    else -> return refuse("status", CloseCodes.VIOLATED)
                }
                is Inbound.End -> return Auth.Broken("closed")
                is Inbound.Violation -> return refuse(frame.reason, CloseCodes.VIOLATED)
                Inbound.Cancelled -> return refuse("unexpected", CloseCodes.VIOLATED)
            }
        }
    }

    /** §4: a phone that only wanted the status closes with 1000. */
    suspend fun closeAfterStatus() = wire.close(CloseCodes.NORMAL)

    /**
     * §5–7, after [authenticate]. [cancelRequested] is polled while the answer is awaited and
     * between frames until the last byte has gone; after it the phone may send nothing (§6).
     */
    suspend fun install(
        build: CarriedTvBuild,
        io: CoroutineDispatcher,
        cancelRequested: () -> Boolean,
        onEvent: (InstallEvent) -> Unit,
    ): UpdateOutcome = coroutineScope {
        val inbound = Channel<Inbound>(Channel.UNLIMITED)
        val reader = launch {
            while (true) {
                val next = receiveAuthenticated()
                inbound.send(next)
                if (next !is Inbound.Frame) break
            }
        }
        try {
            offerAndSend(build, io, inbound, cancelRequested, onEvent)
        } finally {
            reader.cancel()
        }
    }

    private suspend fun offerAndSend(
        build: CarriedTvBuild,
        io: CoroutineDispatcher,
        inbound: Channel<Inbound>,
        cancelRequested: () -> Boolean,
        onEvent: (InstallEvent) -> Unit,
    ): UpdateOutcome {
        val manifest = build.manifest
        sendText(UpdateFrames.offer(manifest))
        log("offer versionCode=${manifest.versionCode} size=${manifest.size}")
        when (val answer = awaitAnswer(inbound, cancelRequested)) {
            null -> return end("answer_timeout", CloseCodes.NORMAL)
            Inbound.Cancelled -> {
                // updCancel exists only during the transfer (§6), so before the answer the
                // phone can only hang up.
                log("cancelled reason=person")
                wire.close(CloseCodes.NORMAL)
                return UpdateOutcome.Cancelled
            }
            is Inbound.End -> return UpdateOutcome.Broken("closed")
            is Inbound.Violation -> return end(answer.reason, CloseCodes.VIOLATED)
            is Inbound.Frame -> when (val f = answer.frame) {
                TvUpdateFrame.Accept -> Unit
                is TvUpdateFrame.Refused -> {
                    log("refused reason=${f.reason.wire}")
                    wire.close(CloseCodes.NORMAL)
                    return UpdateOutcome.Refused(f.reason)
                }
                else -> return end("unexpected", CloseCodes.VIOLATED)
            }
        }
        onEvent(InstallEvent.Accepted(manifest.size))

        val sent = transfer(build, io, inbound, cancelRequested, onEvent)
        if (sent != null) return sent

        when (val next = withTimeoutOrNull(VERIFY_MS) { inbound.receive() }) {
            null -> return end("verify_timeout", CloseCodes.NORMAL)
            is Inbound.End -> return UpdateOutcome.Broken("closed")
            is Inbound.Violation -> return end(next.reason, CloseCodes.VIOLATED)
            Inbound.Cancelled -> return end("unexpected", CloseCodes.VIOLATED)
            is Inbound.Frame -> when (val f = next.frame) {
                TvUpdateFrame.Installing -> Unit
                is TvUpdateFrame.Failed -> return failed(f.reason)
                else -> return end("unexpected", CloseCodes.VIOLATED)
            }
        }
        log("installing")
        onEvent(InstallEvent.Installing)
        // One deadline for the whole stage, so frames the TV repeats cannot extend it.
        return withTimeoutOrNull(INSTALL_MS) { awaitInstalled(inbound, onEvent) }
            ?: end("install_timeout", CloseCodes.NORMAL)
    }

    private suspend fun awaitInstalled(inbound: Channel<Inbound>, onEvent: (InstallEvent) -> Unit): UpdateOutcome {
        while (true) {
            when (val next = inbound.receive()) {
                // Android stops the TV process on success, so the socket ends without a Close
                // frame; a Close frame means the TV gave up on the install (§7).
                is Inbound.End -> return if (next.closeFrame) {
                    log("closed after installing")
                    UpdateOutcome.Unfinished
                } else {
                    UpdateOutcome.Restarting
                }
                is Inbound.Violation -> return end(next.reason, CloseCodes.VIOLATED)
                Inbound.Cancelled -> return end("unexpected", CloseCodes.VIOLATED)
                is Inbound.Frame -> when (val f = next.frame) {
                    TvUpdateFrame.Confirm -> onEvent(InstallEvent.Confirm)
                    is TvUpdateFrame.Failed -> return failed(f.reason)
                    else -> return end("unexpected", CloseCodes.VIOLATED)
                }
            }
        }
    }

    /** The TV's answer to the offer, [Inbound.Cancelled] once the person cancels, null after [ANSWER_MS]. */
    private suspend fun awaitAnswer(inbound: Channel<Inbound>, cancelRequested: () -> Boolean): Inbound? {
        var waited = 0L
        while (waited < ANSWER_MS) {
            if (cancelRequested()) return Inbound.Cancelled
            val slice = minOf(CANCEL_POLL_MS, ANSWER_MS - waited)
            withTimeoutOrNull(slice) { inbound.receive() }?.let { return it }
            waited += slice
        }
        return null
    }

    /**
     * §9: a send that makes no progress for [SEND_STALL_MS] ends the attempt. A socket that
     * died may fail a send with a CancellationException of its own; only this coroutine's
     * cancellation propagates as one.
     */
    private suspend fun send(block: suspend () -> Unit) {
        val done = try {
            withTimeoutOrNull(SEND_STALL_MS) { block(); true }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("send failed", e)
        }
        if (done == null) throw SendStalled()
    }

    private suspend fun sendText(text: String) = send { wire.sendText(text) }

    /** Null once exactly `size` bytes have gone; otherwise how the session ended instead. */
    private suspend fun transfer(
        build: CarriedTvBuild,
        io: CoroutineDispatcher,
        inbound: Channel<Inbound>,
        cancelRequested: () -> Boolean,
        onEvent: (InstallEvent) -> Unit,
    ): UpdateOutcome? {
        val total = build.manifest.size
        val input = try {
            withContext(io) { build.open() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return cancelTransfer(inbound, "asset")
        }
        var sent = 0L
        try {
            while (sent < total) {
                inbound.tryReceive().getOrNull()?.let { return duringTransfer(it) }
                if (cancelRequested()) return cancelTransfer(inbound, null)
                val want = minOf(UpdateProtocol.MAX_FRAME_BYTES.toLong(), total - sent).toInt()
                val chunk = try {
                    withContext(io) { readChunk(input, want) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: return cancelTransfer(inbound, "asset")
                try {
                    send { wire.sendBinary(chunk) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The TV may have said why before it hung up.
                    val said = withTimeoutOrNull(LAST_WORD_MS) { inbound.receive() }
                    if (said is Inbound.Frame) return duringTransfer(said)
                    if (e is SendStalled) return end("stalled", CloseCodes.NORMAL)
                    return UpdateOutcome.Broken("write")
                }
                sent += chunk.size
                onEvent(InstallEvent.Sent(sent, total))
            }
        } finally {
            withContext(NonCancellable + io) { runCatching { input.close() } }
        }
        log("sent bytes=$sent")
        return null
    }

    private suspend fun duringTransfer(inbound: Inbound): UpdateOutcome = when (inbound) {
        is Inbound.End -> UpdateOutcome.Broken("closed")
        is Inbound.Violation -> end(inbound.reason, CloseCodes.VIOLATED)
        Inbound.Cancelled -> end("unexpected", CloseCodes.VIOLATED)
        is Inbound.Frame -> when (val f = inbound.frame) {
            is TvUpdateFrame.Failed -> failed(f.reason)
            else -> end("unexpected", CloseCodes.VIOLATED)
        }
    }

    /**
     * §6: `updCancel` is the one text frame allowed mid-transfer. [assetFault] names a
     * phone-side read failure; null is the person's own cancel.
     */
    private suspend fun cancelTransfer(inbound: Channel<Inbound>, assetFault: String?): UpdateOutcome {
        try {
            sendText(UpdateFrames.cancel())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A dead or stalled socket: the wait below ends it either way.
        }
        withTimeoutOrNull(CANCEL_MS) {
            while (true) {
                val next = inbound.receive()
                if (next !is Inbound.Frame || next.frame is TvUpdateFrame.Failed) break
            }
        }
        wire.close(CloseCodes.NORMAL)
        log("cancelled reason=${assetFault ?: "person"}")
        return if (assetFault != null) UpdateOutcome.Broken(assetFault) else UpdateOutcome.Cancelled
    }

    private suspend fun failed(reason: UpdateFailure): UpdateOutcome {
        log("failed reason=${reason.wire}")
        wire.close(CloseCodes.NORMAL)
        return UpdateOutcome.Failed(reason)
    }

    private suspend fun end(reason: String, code: Short): UpdateOutcome {
        log("closed reason=$reason")
        wire.close(code)
        return UpdateOutcome.Broken(reason)
    }

    private suspend fun refuse(reason: String, code: Short): Auth {
        log("handshake failed reason=$reason")
        wire.close(code)
        return Auth.Broken(reason)
    }

    /** Before the proof has passed: any frame not a handshake frame is a failure. Null is an ended socket. */
    private suspend fun receivePreAuth(): TvUpdateFrame? = when (val frame = wire.receive()) {
        is WireFrame.Text -> TvUpdateFrame.parse(frame.text)
        WireFrame.Other -> TvUpdateFrame.Malformed
        WireFrame.End, WireFrame.Closed -> null
    }

    /** After the proof: unknown types are skipped (§10), and handshake frames are violations. */
    private suspend fun receiveAuthenticated(): Inbound {
        while (true) {
            val frame = when (val raw = wire.receive()) {
                is WireFrame.Text -> TvUpdateFrame.parse(raw.text)
                WireFrame.Other -> return Inbound.Violation("binary")
                WireFrame.End -> return Inbound.End(closeFrame = false)
                WireFrame.Closed -> return Inbound.End(closeFrame = true)
            }
            when (frame) {
                is TvUpdateFrame.Unknown -> log("ignored t=${frame.type.take(32)}")
                TvUpdateFrame.Malformed -> return Inbound.Violation("malformed")
                is TvUpdateFrame.Challenge, is TvUpdateFrame.Ready, TvUpdateFrame.Denied ->
                    return Inbound.Violation("unexpected")
                else -> return Inbound.Frame(frame)
            }
        }
    }

    private sealed interface Inbound {
        data class Frame(val frame: TvUpdateFrame) : Inbound
        data class End(val closeFrame: Boolean) : Inbound
        data class Violation(val reason: String) : Inbound

        /** Never read off the socket: the person's cancel, while the answer is awaited. */
        data object Cancelled : Inbound
    }

    private class SendStalled : IOException("send stalled")

    companion object {
        /** §5: the TV may wait up to 5 s for itself to come to the front before it answers. */
        const val ANSWER_MS = 20_000L

        /** Hashing and parsing a large APK on a slow TV CPU. */
        const val VERIFY_MS = 120_000L

        /**
         * Android's confirmation screen waits on a person at the TV. The TV gives up after 10
         * minutes (`UpdateServer.INSTALL_WAIT_MS` in :receiver, contract §7) and says so with a
         * Close frame; waiting 30 s longer lets that specific answer arrive first.
         */
        const val INSTALL_MS = 630_000L
        const val CANCEL_MS = 5_000L
        const val LAST_WORD_MS = 1_000L

        /** §9: no progress on one send for this long ends the attempt. */
        const val SEND_STALL_MS = 15_000L
        const val CANCEL_POLL_MS = 250L

        /** Up to [want] bytes, fewer only at the end of the stream; null when nothing was left. */
        fun readChunk(input: InputStream, want: Int): ByteArray? {
            val buffer = ByteArray(want)
            var filled = 0
            while (filled < want) {
                val read = input.read(buffer, filled, want - filled)
                if (read < 0) break
                filled += read
            }
            return when (filled) {
                0 -> null
                want -> buffer
                else -> buffer.copyOf(filled)
            }
        }
    }
}

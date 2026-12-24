package com.flick.sender.net

import android.os.SystemClock
import com.flick.sender.NetworkUtils
import com.flick.sender.model.ConnectionStatus
import com.flick.sender.util.FlickLog
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Strict v2 sender endpoint. Keys are accepted only in the single paired response. */
class ControlClient(private val scope: CoroutineScope) {

    /** What this phone's own sends prove about the TV's `state` rhythm; see [TvFrameRhythm]. */
    internal val frameRhythm = TvFrameRhythm()

    /**
     * When this phone last tried to send the TV anything but a ping, on the monotonic clock;
     * 0 for never. Stamped whether or not the frame left, since a command that could not go
     * is as much a reason to look at the link as one that did.
     */
    private val _commandAttemptAtMs = MutableStateFlow(0L)
    internal val commandAttemptAtMs: StateFlow<Long> = _commandAttemptAtMs.asStateFlow()
    data class AuthenticatedEndpoint(val tvId: String, val keyId: String, val tv: String, val peerIp: String, val host: String, val port: Int)
    sealed interface Result {
        data class Paired(val key: String, val endpoint: AuthenticatedEndpoint) : Result
        /** Pairing succeeded and the receiver immediately reported another active controller. */
        data class PairedBusy(val key: String, val endpoint: AuthenticatedEndpoint) : Result
        data class Resumed(val endpoint: AuthenticatedEndpoint) : Result
        /** [reason] is the receiver's denied-frame enum when it sent one, else null. */
        data class Denied(val reason: String? = null) : Result
        data object UpdateRequired : Result
        /**
         * Nothing answered at all: the throwable arrived before or at the WS upgrade.
         *
         * [fault] is what that throwable proved. It defaults to [DialFault.NO_ANSWER]
         * because the arms that never dialed — a bad host, a socket closed mid-handshake
         * — witnessed no kernel answer to classify, and silence is the honest floor.
         */
        data class Unreachable(
            val pairCodeSent: Boolean = false,
            val fault: DialFault = DialFault.NO_ANSWER,
        ) : Result
        /**
         * The dial neither completed nor failed inside the attempt window. [upgraded]: the TV
         * did answer the upgrade, and the window ran out in the handshake after it.
         */
        data class TimedOut(
            val pairCodeSent: Boolean = false,
            val fault: DialFault = DialFault.NO_ANSWER,
            val upgraded: Boolean = false,
        ) : Result
        /**
         * The upgrade succeeded and the receiver then closed the socket. This is an
         * ACTIVE rejection (peer-identity / policy gate), not "nothing is listening".
         */
        data class RejectedByTv(val pairCodeSent: Boolean = false) : Result
        data class ProtocolError(val pairCodeSent: Boolean = false) : Result
        data object Busy : Result
    }

    private val client = BuiltOnFirstUse(
        build = {
            HttpClient(CIO) {
                install(WebSockets) {
                    pingIntervalMillis = PING_INTERVAL_MS
                    // Enforce the frozen decoded-frame limit before readText allocates it.
                    maxFrameSize = ControlProtocolV2.MAX_FRAME_BYTES.toLong()
                    boundFrameQueues()
                }
            }
        },
        dispose = { it.close() },
    )

    /**
     * The client, built off the main thread on the first dial: this class is constructed
     * in `Application.onCreate` for every process start, and most of those never dial.
     */
    private suspend fun httpClient(): HttpClient =
        if (client.built) client.get() else withContext(Dispatchers.Default) { client.get() }
    private val _connection = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    val connection: StateFlow<ConnectionStatus> = _connection.asStateFlow()
    val frames = MutableSharedFlow<JSONObject>(extraBufferCapacity = 64)
    private var session: DefaultClientWebSocketSession? = null
    private var reader: Job? = null
    private var endpoint: AuthenticatedEndpoint? = null
    private var line: Line? = null

    /**
     * One authenticated socket, as the identity every liveness judgement is bound to.
     *
     * A verdict reached about one socket must never be applied to its successor — a check
     * that straddles a reconnect would otherwise hang up the line that replaced the dead
     * one — so callers hold this and hand it back to [retire], which acts only while it is
     * still the current line.
     *
     * Its fields are written by the reader and read by the coordinator, and both run on the
     * application scope's main dispatcher, as the rest of this class's state does.
     */
    internal class Line(internal val socket: DefaultClientWebSocketSession, installedAtMs: Long) {
        /**
         * The newest inbound frame, seeded at install: the handshake that authenticated
         * this socket is itself the peer answering, moments ago.
         */
        internal var lastInboundAtMs: Long = installedAtMs
            private set

        /** Inbound frames so far. A change across an interval is the peer having spoken in it. */
        var heard: Long = 0L
            private set

        internal val budget = PingBudget()
        internal var outstanding: OutstandingPing? = null
        internal var ended = false
            private set

        /** The last ping on this line went unanswered while the line stayed open. */
        internal var pongTimedOut = false

        internal fun onInbound(atMs: Long) {
            lastInboundAtMs = atMs
            heard += 1
        }

        internal fun onPong(id: String) {
            val ping = outstanding?.takeIf { it.id == id } ?: return
            outstanding = null
            ping.answered.complete(true)
        }

        internal fun end() {
            ended = true
            outstanding?.answered?.complete(false)
        }
    }

    /** A ping on the wire; [answered] is true for its pong and false for its socket ending. */
    internal class OutstandingPing(val id: String, val sentAtMs: Long) {
        val answered = CompletableDeferred<Boolean>()
    }

    /**
     * What phase 1 of a first-time pairing produced — the negotiated nonce pair, or
     * its own terminal answer.
     *
     * It exists because pairing now has two budgets rather than one. Everything up to
     * and including putting the `pair` frame on the wire keeps the original six-second
     * window, so a TV that is off or on another subnet is still called unreachable in
     * six seconds. Only the answer to that frame may take longer, and only because the
     * receiver is asking a person.
     */
    private sealed interface PairHandshake {
        data class Negotiated(val clientNonce: String, val serverNonce: String) : PairHandshake
        data class Aborted(val result: Result) : PairHandshake
    }

    /** Optional external-subtitle fields, published as one value for [send]'s thread. */
    private data class LoadSubtitle(val castId: String, val url: String, val label: String?, val language: String?)

    @Volatile
    private var loadSubtitle: LoadSubtitle? = null

    suspend fun pair(host: String, port: Int, device: String, code: String): Result {
        if (!PairLaunch.isCanonicalIpv4(host) || port !in 1..65535 || !ControlProtocolV2.code(code)) return Result.ProtocolError()
        _connection.value = ConnectionStatus.CONNECTING
        var codeSent = false
        val result = open(
            host,
            port,
            decisionBudgetMs = controlDecisionBudgetMs(firstTimePairing = true),
        ) { socket, handshakeBudgetMs ->
            _connection.value = ConnectionStatus.PAIRING
            val clientNonce = ControlProtocolV2.randomId()
            // Phase 1 — whatever is left of the original six seconds after the dial.
            // Nothing in here waits on a human, so nothing in here is allowed to spend
            // the decision budget: a receiver that upgrades and then never negotiates
            // is a broken or hostile peer, not a viewer walking to the TV.
            val handshake = withTimeoutOrNull(handshakeBudgetMs) {
                socket.send(Frame.Text(frame("negotiate", "v" to 2, "minV" to 2, "maxV" to 2, "clientNonce" to clientNonce)))
                val negotiated = receive(socket).objectOrNull()
                    ?: run { FlickLog.w("ws", "pair abort stage=negotiate reason=schema"); return@withTimeoutOrNull PairHandshake.Aborted(Result.UpdateRequired) }
                if (!ControlFrameSchema.preAuth(asMap(negotiated)) ||
                    negotiated.optString("t") != "negotiated" || negotiated.optInt("v", -1) != 2 ||
                    negotiated.optString("clientNonce") != clientNonce || negotiated.optString("serverNonce") == clientNonce || !ControlProtocolV2.id(negotiated.optString("serverNonce")) ||
                    !ControlProtocolV2.id(negotiated.optString("tvId")) || !caps(negotiated.optJSONArray("cap"))) {
                    FlickLog.w("ws", "pair abort stage=negotiate reason=schema")
                    return@withTimeoutOrNull PairHandshake.Aborted(Result.UpdateRequired)
                }
                val serverNonce = negotiated.getString("serverNonce")
                // A write failure can occur after bytes leave the phone; do not offer a possibly consumed code again.
                codeSent = true
                socket.send(Frame.Text(frame("pair", "v" to 2, "clientNonce" to clientNonce, "serverNonce" to serverNonce, "code" to code, "device" to (ControlProtocolV2.normalizedLabel(device, 80) ?: "Phone"))))
                PairHandshake.Negotiated(clientNonce, serverNonce)
            } ?: run {
                FlickLog.w("ws", "pair abort stage=negotiate reason=handshake_timeout")
                return@open Result.TimedOut(pairCodeSent = codeSent)
            }
            val serverNonce = when (handshake) {
                is PairHandshake.Aborted -> return@open handshake.result
                is PairHandshake.Negotiated -> handshake.serverNonce
            }
            // Phase 2 — the receiver has the code and is asking the room. A wrong code
            // is denied here in milliseconds; a right one waits on a person, so the
            // phone says which of those it is doing rather than spinning silently.
            _connection.value = ConnectionStatus.CONFIRM_ON_TV
            val paired = receive(socket).objectOrNull() ?: return@open Result.Unreachable(pairCodeSent = true)
            if (ControlFrameSchema.preAuth(asMap(paired)) && paired.optString("t") == "denied") {
                val reason = deniedReason(paired)
                FlickLog.w("ws", "pair abort stage=paired reason=denied denied=$reason")
                return@open Result.Denied(reason)
            }
            if (!ControlFrameSchema.preAuth(asMap(paired))) {
                FlickLog.w("ws", "pair abort stage=paired reason=schema")
                return@open Result.ProtocolError(pairCodeSent = true)
            }
            val parsed = pairedEndpoint(paired, host, port, clientNonce, serverNonce, false)
                ?: run { FlickLog.w("ws", "pair abort stage=paired reason=schema"); return@open Result.ProtocolError(pairCodeSent = true) }
            val key = paired.optString("key")
            if (!ControlProtocolV2.key(key)) {
                FlickLog.w("ws", "pair abort stage=paired reason=bad_key")
                return@open Result.ProtocolError(pairCodeSent = true)
            }
            when (busyDisposition(socket)) {
                Result.Busy -> return@open Result.PairedBusy(key, parsed)
                is Result.ProtocolError -> return@open Result.ProtocolError(pairCodeSent = true)
                null -> Unit
                else -> return@open Result.ProtocolError(pairCodeSent = true)
            }
            installAuthenticated(socket, parsed)
            // Never the key itself: the identifiers are enough to correlate a pairing.
            FlickLog.i("auth", "paired tvId=${parsed.tvId} keyId=${parsed.keyId} $host:$port")
            Result.Paired(key, parsed)
        }
        return when (result) {
            is Result.Unreachable -> result.copy(pairCodeSent = result.pairCodeSent || codeSent)
            is Result.TimedOut -> result.copy(pairCodeSent = result.pairCodeSent || codeSent)
            is Result.RejectedByTv -> result.copy(pairCodeSent = result.pairCodeSent || codeSent)
            is Result.ProtocolError -> result.copy(pairCodeSent = result.pairCodeSent || codeSent)
            else -> result
        }
    }

    /**
     * [connectTimeoutMs] bounds only the TCP connect and WebSocket upgrade; once the TV has
     * answered, upgrade plus handshake keep [OPEN_TIMEOUT_MS] together as for every dial.
     */
    suspend fun resume(
        pairing: PairingStore.Pairing,
        host: String = pairing.host,
        port: Int = pairing.port,
        connectTimeoutMs: Long = OPEN_TIMEOUT_MS,
    ): Result {
        if (pairing.needsRepair || !PairLaunch.isCanonicalIpv4(host) || port !in 1..65535) return Result.Unreachable()
        _connection.value = ConnectionStatus.CONNECTING
        // No decision budget: resume must stay silent and instant. It never reaches a
        // prompt — the receiver's confirmation lives only on the `pair` path — so the
        // whole handshake keeps the one [OPEN_TIMEOUT_MS] window it always had.
        return open(
            host,
            port,
            decisionBudgetMs = controlDecisionBudgetMs(firstTimePairing = false),
            connectTimeoutMs = connectTimeoutMs,
        ) { socket, _ ->
            val clientNonce = ControlProtocolV2.randomId()
            socket.send(Frame.Text(frame("resumeInit", "v" to 2, "tvId" to pairing.tvId, "keyId" to pairing.keyId, "clientNonce" to clientNonce)))
            val challenge = receive(socket).objectOrNull()
                ?: run { FlickLog.w("ws", "resume abort stage=resumeInit reason=schema"); return@open Result.Unreachable() }
            if (ControlFrameSchema.preAuth(asMap(challenge)) && challenge.optString("t") == "denied") {
                val reason = deniedReason(challenge)
                FlickLog.w("ws", "resume abort stage=resumeChallenge reason=denied denied=$reason")
                return@open Result.Denied(reason)
            }
            if (!ControlFrameSchema.preAuth(asMap(challenge))) {
                FlickLog.w("ws", "resume abort stage=resumeChallenge reason=schema")
                return@open Result.ProtocolError()
            }
            val parsed = pairedEndpoint(challenge, host, port, clientNonce, null, true)
                ?: run { FlickLog.w("ws", "resume abort stage=resumeChallenge reason=schema"); return@open Result.ProtocolError() }
            if (parsed.tvId != pairing.tvId || parsed.keyId != pairing.keyId) {
                FlickLog.w("ws", "resume abort stage=resumeChallenge reason=bad_key")
                return@open Result.ProtocolError()
            }
            val serverNonce = challenge.getString("serverNonce")
            if (serverNonce == clientNonce) {
                FlickLog.w("ws", "resume abort stage=resumeChallenge reason=schema")
                return@open Result.ProtocolError()
            }
            val proof = ControlProtocolV2.proof(pairing.key, "client", pairing.tvId, pairing.keyId, clientNonce, serverNonce, parsed.peerIp, host, port, parsed.tv)
            socket.send(Frame.Text(frame("resumeProof", "v" to 2, "tvId" to pairing.tvId, "keyId" to pairing.keyId, "clientNonce" to clientNonce, "serverNonce" to serverNonce, "proof" to proof)))
            val resumed = receive(socket).objectOrNull()
                ?: run { FlickLog.w("ws", "resume abort stage=resumeProof reason=schema"); return@open Result.Unreachable() }
            if (ControlFrameSchema.preAuth(asMap(resumed)) && resumed.optString("t") == "denied") {
                val reason = deniedReason(resumed)
                FlickLog.w("ws", "resume abort stage=resumeProof reason=denied denied=$reason")
                return@open Result.Denied(reason)
            }
            if (!ControlFrameSchema.preAuth(asMap(resumed))) {
                FlickLog.w("ws", "resume abort stage=resumeProof reason=schema")
                return@open Result.ProtocolError()
            }
            val final = pairedEndpoint(resumed, host, port, clientNonce, serverNonce, true)
                ?: run { FlickLog.w("ws", "resume abort stage=resumeProof reason=schema"); return@open Result.ProtocolError() }
            if (final != parsed || !ControlProtocolV2.constantTimeEquals(
                    ControlProtocolV2.proof(pairing.key, "server", pairing.tvId, pairing.keyId, clientNonce, serverNonce, final.peerIp, host, port, final.tv),
                    resumed.optString("proof"))) {
                FlickLog.w("ws", "resume abort stage=resumeProof reason=bad_key")
                return@open Result.ProtocolError()
            }
            busyDisposition(socket)?.let { return@open it }
            installAuthenticated(socket, final)
            FlickLog.i("auth", "resumed tvId=${final.tvId} keyId=${final.keyId} $host:$port")
            Result.Resumed(final)
        }
    }

    /**
     * Hand [command] to the control socket, answering whether it reached one.
     *
     * False means the frame provably never left this phone — there was no session to
     * write to, or it does not fit the wire's cap. True is NOT delivery: the write
     * itself completes on [scope], and a socket that dies under it is reported by the
     * `write` drop below rather than by this return, because nothing here can wait for
     * an answer a caller under a finger is not allowed to block on.
     *
     * Every drop is logged and no success is, deliberately. A scrub and a walked
     * audio-delay each put frames on this channel around 20-25 times a second, so a line
     * per send would bury the log it is meant to make readable — while a verb that dies
     * here otherwise leaves no trace anywhere, since the receiver acknowledges none of
     * them and `state` carries none of them back.
     *
     * The two timing lines are written to that same budget — [logsSendHandoff] keeps the
     * handoff line off exactly the verbs a gesture produces at that rate, and the elapsed
     * line is emitted only past [CONTROL_SLOW_SEND_MS]. Between them they answer the one
     * question a hung cast cannot answer from either end alone. `active.send` is an OFFER
     * to Ktor's outgoing queue, which sits in front of the socket: a fast return proves
     * only that the queue had room, while a slow one proves it did not, and a full queue
     * is the writer blocked on a peer that stopped reading. So a handoff line followed by
     * a receiver that logs the frame seconds later indicts the network or the TV's read
     * loop, and an elapsed line indicts backpressure — never both.
     */
    fun send(command: JSONObject): Boolean {
        val verb = command.optString("t")
        if (verb != "ping") {
            val attemptAtMs = SystemClock.elapsedRealtime()
            _commandAttemptAtMs.value = attemptAtMs
            // Attempted, not delivered: the viewer acted, so a resting cast wakes either way.
            CastRestBridge.command(attemptAtMs)
        }
        val active = session ?: run {
            FlickLog.w("ws", "send drop t=$verb reason=no_session")
            return false
        }
        val augmented = withLoadSubtitle(command)
        var encoded = augmented.toString()
        if (!withinFrameCap(encoded)) {
            // An external subtitle must never cost the video its load: drop the
            // optional fields rather than the frame.
            if (augmented === command) {
                FlickLog.w("ws", "send drop t=$verb reason=oversize")
                return false
            }
            encoded = command.toString()
            if (!withinFrameCap(encoded)) {
                FlickLog.w("ws", "send drop t=$verb reason=oversize")
                return false
            }
        }
        scope.launch {
            // elapsedRealtime and never a wall clock: this is an interval, and a clock
            // step mid-cast would invent or erase one. It is also the stamp the receiver's
            // own frame trace carries, so the two logs are read in one idiom.
            val handedAtMs = SystemClock.elapsedRealtime()
            if (logsSendHandoff(verb)) FlickLog.i("ws", "send handoff t=$verb atMs=$handedAtMs")
            runCatching { active.send(Frame.Text(encoded)) }.onFailure { error ->
                FlickLog.w("ws", "send drop t=$verb reason=write ${error.javaClass.simpleName}")
                // Cancellation is still cancellation: absorbing it here would leave this
                // coroutine claiming to have finished a write its scope had already ended.
                if (error is CancellationException) throw error
            }
            val queuedMs = SystemClock.elapsedRealtime() - handedAtMs
            // The handoff stamp repeats rather than a fresh one being taken, so the pair
            // reads as one frame the way `frame in` / `frame done` do on the receiver.
            if (queuedMs >= CONTROL_SLOW_SEND_MS) {
                FlickLog.w("ws", "send slow t=$verb queuedMs=$queuedMs atMs=$handedAtMs")
            }
        }
        // A ping is the one frame the receiver does not answer by sending `state` faster.
        if (verb != "ping") frameRhythm.onCommandSent(SystemClock.elapsedRealtime())
        return true
    }

    /**
     * Arm the optional external-subtitle fields the next `loadMedia` for [castId]
     * carries; a null [url] disarms. Nothing armed means the outgoing frame is
     * returned untouched, so the bytes an un-updated receiver sees for ordinary
     * playback are unchanged and v=2 stays an honest version.
     */
    fun armLoadSubtitle(castId: String, url: String?, label: String?, language: String?) {
        loadSubtitle = url?.let { LoadSubtitle(castId, it, label, language) }
    }

    fun disarmLoadSubtitle() {
        loadSubtitle = null
    }

    private fun withLoadSubtitle(command: JSONObject): JSONObject {
        val armed = loadSubtitle ?: return command
        // Keyed to the cast it was armed for: a stale arm can never ride a later load.
        if (command.optString("t") != "loadMedia" || command.optString("castId") != armed.castId) return command
        val fields = ControlProtocolV2.subtitleFields(armed.url, armed.label, armed.language)
        if (fields.isEmpty()) return command
        val out = JSONObject()
        command.keys().forEach { out.put(it, command.get(it)) }
        fields.forEach { out.put(it.first, it.second) }
        return out
    }

    private fun withinFrameCap(encoded: String): Boolean =
        encoded.toByteArray(Charsets.UTF_8).size <= ControlProtocolV2.MAX_FRAME_BYTES

    fun close() {
        CastRestBridge.activity(WakeReason.CONTROL_LOST, SystemClock.elapsedRealtime())
        _connection.value = ConnectionStatus.DISCONNECTED
        closeInternal()
    }
    /** Cancels only an untrusted negotiation; never tears down an authenticated remote. */
    fun cancelUnauthenticated() {
        if (endpoint == null) {
            _connection.value = ConnectionStatus.DISCONNECTED
            closeInternal()
        }
    }
    fun shutdown() { close(); client.close() }
    fun authenticatedEndpoint(): AuthenticatedEndpoint? = endpoint
    internal fun line(): Line? = line

    /** Whether [line] has spoken recently enough to be trusted without asking. */
    internal fun heardRecently(line: Line): Boolean =
        !line.ended && ControlLiveness.heardRecently(line.lastInboundAtMs, SystemClock.elapsedRealtime())

    /**
     * Whether anything still answers on [line], asked with the wire's own authenticated
     * `ping` — which the receiver answers from its socket worker rather than its main
     * thread, so a TV busy decoding still answers and one whose app is frozen does not.
     *
     * The pong is matched by the reader itself rather than through [frames]: that flow
     * has no replay, and a pong that beat a subscriber to it would be a live TV judged
     * dead. The ping is registered on the line before it is handed over for the same
     * reason. Pings stay sequential and budgeted — see [ControlLiveness.step] — because
     * the receiver closes the socket on its sixth inside ten seconds.
     */
    internal suspend fun confirmAlive(line: Line, roundTrip: Boolean = false): Liveness {
        if (line.ended || this.line !== line) return Liveness.DEAD
        val nowMs = SystemClock.elapsedRealtime()
        val step = ControlLiveness.step(
            // [roundTrip]: frames from the TV prove only the TV-to-phone direction, and a
            // half-set-up direct link leaves exactly that one working.
            lastInboundAtMs = if (roundTrip) 0L else line.lastInboundAtMs,
            outstandingSentAtMs = line.outstanding?.sentAtMs,
            budgetAvailable = line.budget.available(nowMs),
            nowMs = nowMs,
        )
        val ping = when (step) {
            ControlLiveness.Step.TRUST -> return Liveness.ALIVE
            ControlLiveness.Step.OVERDUE -> {
                FlickLog.w("ws", "ping overdue sinceMs=${nowMs - (line.outstanding?.sentAtMs ?: nowMs)}")
                line.pongTimedOut = true
                return Liveness.DEAD
            }
            ControlLiveness.Step.UNBUDGETED -> {
                FlickLog.w("ws", "ping skipped reason=budget")
                return Liveness.UNKNOWN
            }
            ControlLiveness.Step.AWAIT -> line.outstanding ?: return Liveness.UNKNOWN
            ControlLiveness.Step.PING -> {
                val id = ControlProtocolV2.randomId()
                val sent = OutstandingPing(id, nowMs)
                line.outstanding = sent
                line.pongTimedOut = false
                line.budget.tryAcquire(nowMs)
                if (!send(ControlProtocolV2.command("ping", null).put("id", id))) {
                    line.outstanding = null
                    return Liveness.UNKNOWN
                }
                sent
            }
        }
        val remainingMs = ping.sentAtMs + ControlLiveness.PONG_TIMEOUT_MS - SystemClock.elapsedRealtime()
        val answered = withTimeoutOrNull(remainingMs.coerceAtLeast(1L)) { ping.answered.await() }
        val waitedMs = SystemClock.elapsedRealtime() - ping.sentAtMs
        return when (answered) {
            true -> {
                // A playing cast's watch pings every ten seconds; only its slow answers are news.
                if (!roundTrip || waitedMs >= SLOW_PONG_MS) FlickLog.i("ws", "pong rttMs=$waitedMs")
                Liveness.ALIVE
            }
            false -> Liveness.DEAD
            null -> {
                FlickLog.w("ws", "ping unanswered waitedMs=$waitedMs")
                line.pongTimedOut = !line.ended && this.line === line
                Liveness.DEAD
            }
        }
    }

    /**
     * Hang up [line] because it has proven it carries nothing, answering whether it was
     * still the current line. The same teardown a transport failure performs, and bound
     * the same way: a successor installed since is not this caller's to judge.
     */
    internal fun retire(line: Line): Boolean {
        if (this.line !== line) return false
        dropAuthenticated(line.socket)
        return true
    }

    /**
     * Dials [host]:[port] and runs [action] on the session.
     *
     * The window is split rather than widened. [OPEN_TIMEOUT_MS] bounds upgrade plus the
     * action's pre-decision phase together: the action is handed what is LEFT of it.
     * [connectTimeoutMs] (at most [OPEN_TIMEOUT_MS]) bounds the upgrade alone, so a caller
     * racing a deadline can give up on silence sooner without starving a TV that answered.
     * [decisionBudgetMs] is extra time on top, and it is nonzero only where the
     * action is waiting on a person rather than on software — that is what keeps a TV
     * that is off, asleep or on another subnet reported as unreachable within
     * [connectTimeoutMs].
     */
    private suspend fun open(
        host: String,
        port: Int,
        decisionBudgetMs: Long,
        connectTimeoutMs: Long = OPEN_TIMEOUT_MS,
        action: suspend (DefaultClientWebSocketSession, Long) -> Result,
    ): Result {
        FlickLog.d("ws", "dial $host:$port")
        // Distinguishes "the upgrade never completed" from "the receiver upgraded and
        // then closed on us" — the latter is an ACTIVE pre-auth rejection and must
        // never be reported as an unreachable TV.
        var upgraded = false
        return try {
            closeInternal()
            // Built before the dial's window opens, so a first dial keeps its whole window.
            val http = httpClient()
            // withTimeoutOrNull, not withTimeout: null means OUR window elapsed, while a
            // cancellation from an enclosing timeout still propagates as a
            // CancellationException and must not be reported as a TV that timed out.
            withTimeoutOrNull(OPEN_TIMEOUT_MS + decisionBudgetMs) {
                val dialStartedAtMs = System.nanoTime() / 1_000_000L
                // The upgrade has [connectTimeoutMs] of its own, whatever the action is
                // allowed to wait for afterwards. A null here is a dial that never
                // completed, and it falls through to exactly the TimedOut this method has
                // always answered with rather than being absorbed by the wider window.
                val socket = withTimeoutOrNull(connectTimeoutMs.coerceAtMost(OPEN_TIMEOUT_MS)) {
                    http.webSocketSession(host = host, port = port, path = "/control")
                }
                if (socket == null) {
                    null
                } else {
                    upgraded = true
                    session = socket
                    // What is left of [OPEN_TIMEOUT_MS]. The action's own pre-decision
                    // phase has to fit inside it, so upgrade plus handshake together
                    // are still bounded by exactly the budget they always had.
                    val handshakeBudgetMs =
                        (OPEN_TIMEOUT_MS - (System.nanoTime() / 1_000_000L - dialStartedAtMs)).coerceAtLeast(0L)
                    val result = action(socket, handshakeBudgetMs)
                    if (result !is Result.Paired && result !is Result.Resumed) {
                        _connection.value = ConnectionStatus.DISCONNECTED
                        closeInternal()
                    }
                    result
                }
            } ?: run {
                FlickLog.w("ws", "connect timed out $host:$port upgraded=$upgraded")
                _connection.value = ConnectionStatus.DISCONNECTED
                closeInternal(); Result.TimedOut(upgraded = upgraded)
            }
        } catch (e: CancellationException) {
            _connection.value = ConnectionStatus.DISCONNECTED
            closeInternal(); throw e
        } catch (e: Exception) {
            // The single highest-value line on the phone: it names the exact throwable
            // behind what the UI used to flatten into "couldn't reach that TV".
            FlickLog.w("ws", "connect failed $host:$port ${e.javaClass.simpleName} upgraded=$upgraded", e)
            _connection.value = ConnectionStatus.DISCONNECTED
            closeInternal()
            // Past the upgrade, "nothing is listening" is provably wrong: a
            // ClosedReceiveChannelException here is the receiver's pre-auth policy close.
            if (upgraded) {
                Result.RejectedByTv()
            } else {
                Result.Unreachable(fault = dialDiagnosis(e, upgraded = false))
            }
        }
    }

    private fun installAuthenticated(socket: DefaultClientWebSocketSession, value: AuthenticatedEndpoint) {
        endpoint = value
        val installed = Line(socket, SystemClock.elapsedRealtime())
        line = installed
        _connection.value = ConnectionStatus.CONNECTED
        reader = scope.launch(transportFailures(socket)) {
            // A peer that stops answering does not end this loop: Ktor closes
            // `incoming` WITH the failure as the channel's cause, so it arrives as a
            // throw. Cancellation and our own defects are re-raised unchanged; only a
            // transport failure becomes the disconnect `dropAuthenticated` performs.
            absorbingTransportFailure(
                onTransportLoss = { FlickLog.w("ws", "control lost ${it.javaClass.simpleName}", it) },
                always = { dropAuthenticated(socket) },
            ) {
                for (incoming in socket.incoming) {
                    // Before anything else is decided about the frame: whatever it turns
                    // out to be, the peer's app produced it just now.
                    installed.onInbound(SystemClock.elapsedRealtime())
                    if (incoming !is Frame.Text || !incoming.fin) {
                        closeBad(socket, CloseReason.Codes.CANNOT_ACCEPT)
                        break
                    }
                    val frame = when (val parsed = StrictControlJson.parse(incoming.readText())) {
                        is StrictControlJson.Result.Object -> parsed.value
                        StrictControlJson.Result.Oversize -> { closeBad(socket, CloseReason.Codes.TOO_BIG); break }
                        StrictControlJson.Result.Malformed -> { closeBad(socket, CloseReason.Codes.VIOLATED_POLICY); break }
                    }
                    if (!validEvent(frame)) {
                        closeBad(socket, CloseReason.Codes.VIOLATED_POLICY)
                        break
                    }
                    when (frame.optString("t")) {
                        "pong" -> installed.onPong(frame.optString("id"))
                        "state" -> onStateFrame(frame.optString("phase"))
                    }
                    frames.emit(frame)
                }
            }
        }
    }

    /**
     * The backstop for whatever escapes [absorbingTransportFailure] itself — a defect
     * it re-raises on purpose, or a throw out of the teardown. Nothing higher up can
     * stand in for it: Ktor's ping/pong watchdog is a SIBLING coroutine of this
     * reader, so [open]'s try/catch had returned the moment pairing succeeded and
     * never saw the timeout that killed the process mid-cast.
     *
     * It is attached to the reader's own `launch` because a CoroutineExceptionHandler
     * is consulted only on the context of the coroutine whose failure reaches a root.
     * The application scope's SupervisorJob refuses the failure, which makes the
     * reader itself that root; a handler on any scope that did not launch the reader
     * would never be looked at.
     */
    private fun transportFailures(socket: DefaultClientWebSocketSession) = CoroutineExceptionHandler { _, error ->
        when (ControlTransportFailure.classify(error)) {
            ControlFailure.CANCELLED -> Unit
            ControlFailure.TRANSPORT -> {
                FlickLog.w("ws", "control lost ${error.javaClass.simpleName}", error)
                dropAuthenticated(socket)
            }
            // Re-raising the SAME instance is what keeps a real defect fatal:
            // kotlinx hands that instance straight to the default uncaught handler
            // instead of reporting a failure inside the handler.
            ControlFailure.BUG -> throw error
        }
    }

    /**
     * What the feed's rhythm and the cast's rest each need from one `state` frame: whether the
     * TV is settled, and whether it is paused. Read off the validated frame, before any cast
     * filtering — both describe the TV's feed, not one cast's playback.
     */
    private fun onStateFrame(phase: String) {
        val nowMs = SystemClock.elapsedRealtime()
        frameRhythm.onStateFrame(settled = phase == "paused" || phase == "ended", nowMs = nowMs)
        CastRestBridge.tvPhase(phase, nowMs)
    }

    /** Reconnects happen: a late failure from a prior socket must never tear down its successor. */
    private fun dropAuthenticated(socket: DefaultClientWebSocketSession) {
        if (session !== socket) return
        // The reattach that follows runs on timers a sleeping CPU would stretch past the
        // receiver's orphan grace, so a cast resting through a pause takes its locks back.
        CastRestBridge.activity(WakeReason.CONTROL_LOST, SystemClock.elapsedRealtime())
        endpoint = null
        _connection.value = ConnectionStatus.DISCONNECTED
        closeInternal()
    }

    private sealed interface Received {
        data class Object(val value: JSONObject) : Received
        data object Closed : Received
    }

    private fun Received.objectOrNull() = (this as? Received.Object)?.value

    private suspend fun receive(socket: DefaultClientWebSocketSession): Received {
        val incoming = socket.incoming.receive()
        if (incoming !is Frame.Text || !incoming.fin) {
            closeBad(socket, CloseReason.Codes.CANNOT_ACCEPT)
            return Received.Closed
        }
        return when (val parsed = StrictControlJson.parse(incoming.readText())) {
            is StrictControlJson.Result.Object -> Received.Object(parsed.value)
            StrictControlJson.Result.Oversize -> { closeBad(socket, CloseReason.Codes.TOO_BIG); Received.Closed }
            StrictControlJson.Result.Malformed -> { closeBad(socket, CloseReason.Codes.VIOLATED_POLICY); Received.Closed }
        }
    }

    /** A receiver reports active ownership immediately after proof, before the sender may serve bytes. */
    private suspend fun busyDisposition(socket: DefaultClientWebSocketSession): Result? {
        return when (val received = withTimeoutOrNull(BUSY_DISPOSITION_MS) { receive(socket) }) {
            null -> null
            Received.Closed -> Result.ProtocolError()
            is Received.Object -> if (ControlFrameSchema.event(asMap(received.value)) && received.value.optString("t") == "busy") Result.Busy else Result.ProtocolError()
        }
    }

    private fun pairedEndpoint(json: JSONObject, host: String, port: Int, clientNonce: String, serverNonce: String?, proofExpected: Boolean): AuthenticatedEndpoint? {
        val fields = mutableSetOf("t", "v", "tv", "tvId", "keyId", "peerIp", "serverHost", "serverPort", "cap")
        if (!proofExpected) fields += "key" else {
            fields += "clientNonce"; fields += "serverNonce"
            if (serverNonce != null) fields += "proof"
        }
        val expectedType = if (proofExpected && serverNonce == null) "resumeChallenge" else if (proofExpected) "resumed" else "paired"
        if (!schema(json, fields) || json.optString("t") != expectedType || json.optInt("v", -1) != 2 ||
            (proofExpected && clientNonce.isNotEmpty() && json.optString("clientNonce") != clientNonce) ||
            (proofExpected && serverNonce != null && json.optString("serverNonce") != serverNonce) || !ControlProtocolV2.id(json.optString("tvId")) ||
            !ControlProtocolV2.id(json.optString("keyId")) || (proofExpected && !ControlProtocolV2.id(json.optString("serverNonce"))) ||
            !PairLaunch.isCanonicalIpv4(json.optString("peerIp")) || !NetworkUtils.isOwnedLanIpv4(json.optString("peerIp")) ||
            json.optString("serverHost") != host || json.optInt("serverPort", -1) != port || !caps(json.optJSONArray("cap"))) return null
        val rawTv = json.optString("tv")
        val tv = ControlProtocolV2.normalizedLabel(rawTv, 80)?.takeIf { it == rawTv } ?: return null
        return AuthenticatedEndpoint(json.getString("tvId"), json.getString("keyId"), tv, json.getString("peerIp"), host, port)
    }

    private fun validEvent(json: JSONObject): Boolean = ControlFrameSchema.event(asMap(json))

    private fun caps(array: JSONArray?): Boolean = array?.let { List(it.length()) { i -> it.optString(i, "") } }?.let(ControlProtocolV2::canonicalCaps) == true
    private fun schema(json: JSONObject, fields: Set<String>): Boolean = json.keys().asSequence().toSet() == fields
    private fun frame(type: String, vararg fields: Pair<String, Any>): String = JSONObject().put("t", type).apply { fields.forEach { put(it.first, it.second) } }.toString()

    private fun asMap(json: JSONObject): Map<String, Any?> = json.keys().asSequence().associateWith { key ->
        when (val value = json.get(key)) {
            is JSONArray -> List(value.length()) { index -> value.get(index) }
            else -> value
        }
    }

    private fun closeInternal() {
        // Detached before it is ended: end() can resume a waiting liveness check inline, and
        // that check must already see this line gone rather than tear it down a second time.
        val ended = line; line = null
        reader?.cancel(); reader = null; val old = session; session = null; endpoint = null
        ended?.end()
        if (old != null) scope.launch { runCatching { old.close() } }
    }

    private suspend fun closeBad(socket: DefaultClientWebSocketSession, code: CloseReason.Codes) {
        runCatching { socket.close(CloseReason(code, "invalid")) }
    }

    /** Reason enum from the receiver's denied frame; absent on an older receiver. */
    private fun deniedReason(frame: JSONObject): String? =
        frame.optString("reason").takeIf { it.isNotEmpty() }

    internal companion object {
        const val OPEN_TIMEOUT_MS = 6_000L

        /**
         * Extra time a FIRST-TIME pairing may spend waiting for the answer to its
         * `pair` frame, on top of [OPEN_TIMEOUT_MS].
         *
         * The receiver's on-TV confirmation window is 30 s
         * (`PairingManager.CONFIRM_WINDOW_MS`). This is deliberately longer, and the
         * five seconds are not slack — they decide which of the two ends gets to
         * explain what happened. The receiver's own expiry answers `denied(expired)`,
         * which the phone turns into "that code expired, a new one is on the TV"; a
         * sender that gave up first would replace that with a bare "the TV didn't
         * answer in time", which is both less true and less useful. So this must
         * outlast the receiver's deadline by more than a LAN round trip.
         *
         * It buys nothing on any other path: resume passes no decision budget at all.
         */
        internal const val PAIR_DECISION_TIMEOUT_MS = 35_000L

        // P2 residual: without a wire-level ready acknowledgement, silence in this fixed window cannot prove availability.
        const val BUSY_DISPOSITION_MS = 250L

        /**
         * Ktor derives the pong deadline as exactly twice this value and offers no
         * separate setting, and its pinger spends a whole interval draining stale
         * pongs BEFORE it puts the next ping on the wire. So the two numbers that
         * matter are not the same number: a stalled link is tolerated for 2x
         * (30 seconds) of missing pong once a ping is out, while a TV that dies is
         * noticed between 2x and 3x (30 to 45 seconds) later, never sooner — the
         * phone reads CONNECTED over a dead cast for that whole window.
         *
         * The tolerance floor is what this value is chosen for. The former 5_000
         * tolerated 10 seconds, which an ordinary home-Wi-Fi stall under a 4K VBR
         * peak exceeds, and crossing it releases the receiver's lease and costs the
         * user the film; the 45-second detection ceiling is the price paid for that.
         * No idle timeout constrains it: CIO's connection-idle timeout applies only
         * between HTTP requests on a connection, never to an established WebSocket.
         * The receiver is unaffected in both directions: it installs no pinger of its
         * own (the server plugin's pingPeriod defaults to zero) and the pong is answered
         * by Ktor's own ponger rather than by ControlServer, so single-controller
         * ownership never sees it.
         */
        const val PING_INTERVAL_MS = 15_000L
    }
}

/**
 * The extra window a control handshake may spend waiting on a PERSON, by mode.
 *
 * Resume gets zero, and that is the whole rule worth testing: a phone reconnecting to
 * a TV it has already paired with must never stop on a prompt, so it keeps exactly the
 * single [ControlClient.OPEN_TIMEOUT_MS] budget it has always had and a TV that has gone
 * is still reported as unreachable within its connect window (shorter for a knock's own
 * resume, [SilentResumeRetry]). Only a first-time pairing can reach the receiver's
 * "Allow this phone?" card, and only because it presented a correct code to get there.
 */
internal fun controlDecisionBudgetMs(firstTimePairing: Boolean): Long =
    if (firstTimePairing) ControlClient.PAIR_DECISION_TIMEOUT_MS else 0L

/**
 * Verbs a single gesture puts on the wire at up to ~25 frames a second, and therefore
 * the ones whose handoff must stay unlogged.
 *
 * A scrub throttles to one `seek` every 50 ms (`PlaybackSession.SEEK_THROTTLE_MS`) and a
 * walked nudge emits one `setAudioDelay` every 40 ms
 * ([AudioDelayPolicy.WALK_INTERVAL_MS]); a volume drag is not throttled at all. The
 * diagnostics ring holds 200 lines, so one of those runs would evict the whole of the
 * cast it was made during — including the handoff this instrumentation exists to
 * correlate against the receiver's log.
 */
private const val SLOW_PONG_MS = 300L

private val RateDrivenVerbs = setOf("seek", "setVolume", "setAudioDelay", "ping")

/** Whether a frame of [verb] is rare enough that its handoff is worth a line. */
internal fun logsSendHandoff(verb: String): Boolean = verb !in RateDrivenVerbs

/**
 * How long an offer to Ktor's outgoing queue may take before it is worth saying so.
 *
 * The floor has to clear ordinary jitter: the two rate-driven verbs above produce a
 * frame every 40-50 ms, so a write inside that interval is keeping up by definition and
 * a threshold near it would fire on a single GC pause or dispatch hiccup. Five of those
 * intervals is a queue that has provably GROWN rather than one that wobbled — and it is
 * still two orders of magnitude below the tens of seconds a stalled peer costs, so
 * nothing this exists to catch can hide under it.
 */
internal const val CONTROL_SLOW_SEND_MS = 250L

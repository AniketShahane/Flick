package com.flick.receiver.net

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.flick.receiver.library.LibraryServer
import com.flick.receiver.logs.LogsServer
import com.flick.receiver.player.AudioDelayPolicy
import com.flick.receiver.player.AudioTrackInfo
import com.flick.receiver.player.PlaybackFrame
import com.flick.receiver.update.UpdateServer
import com.flick.receiver.util.FlickLog
import com.flick.receiver.util.IncidentJournal
import io.ktor.http.HttpHeaders
import io.ktor.http.RequestConnectionPoint
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** V2-only receiver endpoint. Authentication and controller ownership are independent leases. */
class ControlServer(
    private val pairing: PairingManager,
    private val commands: ControlCommands,
    private val stateProvider: () -> PlaybackFrame,
    /** Serves `/library` on this engine; null leaves the route absent (HTTP 404). */
    private val library: LibraryServer? = null,
    /** Serves `/update` on this engine; null leaves the route absent (HTTP 404, update-channel §13). */
    private val update: UpdateServer? = null,
    /** Serves `/logs` on this engine; null leaves the route absent (HTTP 404, logs-channel §5.1). */
    private val logs: LogsServer? = null,
    private val onPeerQuiet: (peerIp: String, trigger: String, stillQuiet: () -> Boolean) -> Unit = { _, _, _ -> },
) {
    private data class Auth(
        val record: PairingRecord,
        val peerIp: String,
        val clientNonce: String,
        val serverNonce: String,
        val tv: String,
        val resumed: Boolean,
    )
    private data class Connection(
        val session: DefaultWebSocketServerSession,
        val token: Any,
        val generation: Long,
        /** Which paired phone holds this lease, so a per-phone forget can find it. */
        val keyId: String,
        val peer: String,
        val emit: suspend (String) -> Unit,
        /** The lock [emit] sends under, which the lease's close also takes. */
        val emitLock: Mutex,
        /**
         * The cast this socket took over from the same phone's previous socket, until
         * its first `loadMedia`. Only that frame can be the phone reattaching; any
         * later repeat keeps the ordinary duplicate meaning.
         */
        val inheritedCast: AtomicReference<String?> = AtomicReference(null),
        /**
         * Set while a `loadMedia` that may be a reattach is being adopted, and cleared
         * only once its answer is on the way (or the frame turned out not to be one). The
         * readopt makes this socket the cast's owner on the main thread before the worker
         * sends `loadAccepted`/`loadReady`; a listing must never reach it in that gap.
         * Written under [audioTracksFeed]'s monitor wherever a listing could race it.
         */
        val listingsHeld: AtomicBoolean = AtomicBoolean(false),
        /**
         * When the phone last sent a command other than `ping`, on the monotonic clock.
         * Written by the read loop, read by the state feed's coroutine.
         */
        val lastCommandAtMs: AtomicLong = AtomicLong(StateFeedCadence.NEVER),
        /** Completed once this socket's session ends, which after a close is the phone's answer to it. */
        val ended: Job = Job(),
    ) {
        /** A frame a later [closeGoingAway] must not overtake: a cast outcome the phone waits on. */
        fun emitBeforeClose(payload: String): Job = session.launchInCallOrder { runCatching { emit(payload) } }

        /** Callers bound their wait for the returned close; a peer that stopped reading never takes it. */
        fun closeGoingAway(reason: ControlLossReason): Job = session.launchBehindEmits(emitLock) {
            runCatching { session.close(CloseReason(CloseReason.Codes.GOING_AWAY, reason.wire)) }
        }

        /**
         * [closeGoingAway], complete only once the phone has answered it. A returned
         * `close()` leaves the frame in the engine's own pipeline, which a zero-grace stop
         * discards; the phone's answering close ends this session, and proves it arrived.
         * Waited on outside [emitLock], which the read loop may need to finish.
         */
        fun closeGoingAwayAnswered(reason: ControlLossReason): Job {
            val close = closeGoingAway(reason)
            return closeAnswered(close, ended)
        }
    }

    /** One immutable tuple so a reader can never see a host from one bind and a port from another. */
    private data class Binding(val engine: EmbeddedServer<*, *>, val host: String, val port: Int)

    /**
     * One resume handshake, from the moment a phone CLAIMS a key id until the
     * lease decision is taken for it.
     *
     * [authenticate] reads the stored credential once, at `resumeInit`, and
     * validates `resumeProof` against that cached copy — the store is never read
     * again, and nothing re-checks the key id of a live connection either. A
     * forget landing inside that round trip would therefore be invisible to the
     * handshake, and the phone would authenticate against a credential this TV
     * has already removed. This is the object a forget marks instead.
     *
     * [revoked] is `@Volatile` and is read under [serverLock] at the install, so
     * marking it takes no lock at all — see [invalidateResumes] for why that
     * matters.
     */
    private class ResumeTicket(val keyId: String) {
        @Volatile var revoked = false
    }

    /**
     * What one pass of [authenticate] produced, and therefore whether the six-second
     * absolute deadline above it is the end of the story.
     *
     * The deadline wraps [authenticate] and nothing else, which is the whole shape of
     * the confirmation feature: every frame a peer can send WITHOUT a correct pairing
     * code is read inside that deadline and killed by it exactly as before, so the
     * slowloris property is untouched. [AwaitingConfirmation] is the only value that
     * leaves the window, and the only way to produce it is a `pair` frame whose code
     * survived [PairingManager.attemptPair]'s constant-time comparison.
     */
    private sealed interface Handshake {
        /** A resume, complete and proven. Nothing further is owed before the lease. */
        data class Authenticated(val auth: Auth) : Handshake
        /** A correct code. The TV is now asking the room; no key exists yet. */
        data class AwaitingConfirmation(
            val ticket: PairConfirmation,
            val clientNonce: String,
            val serverNonce: String,
        ) : Handshake
    }

    private val main = Handler(Looper.getMainLooper())
    private val serverLock = Any()
    private val counter = AtomicLong()
    private val sequence = AtomicLong()
    private val ownership = ControlOwnership()
    /** The audio-track listing's dedupe and reattach budget, for the one cast it last heard of. */
    private val audioTracksFeed = AudioTracksFeed()
    private val preAuthConnections = ConnectionPermitGate(MAX_PREAUTH_CONNECTIONS, MAX_PREAUTH_CONNECTIONS_PER_PEER)
    // Only handshakes that have read a credential and not yet been granted or
    // refused a lease, so it is bounded by MAX_PREAUTH_CONNECTIONS: the session
    // that adds a ticket removes it as soon as its lease decision is taken, and
    // again in a finally so a cancelled or failed handshake leaves nothing behind.
    private val outstandingResumes: MutableSet<ResumeTicket> = ConcurrentHashMap.newKeySet<ResumeTicket>()
    @Volatile private var generation = 0L
    @Volatile private var active: Connection? = null
    @Volatile private var binding: Binding? = null
    private val lifecycleLock = Mutex()
    // onDispose runs after the composition scope is cancelled, so engine teardown
    // needs a scope that outlives it.
    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val boundHost: String? get() = binding?.host
    val boundPort: Int get() = binding?.port ?: -1

    private val leaseholder = MutableStateFlow<ControlPeer?>(null)

    /**
     * The paired phone that most recently held the control lease.
     *
     * Every screen that names a phone is naming the one driving THIS session, and the
     * only other answer available was "the phone paired most recently" — which, with two
     * phones paired, put the wrong name inside sentences that accuse ("%s answered this
     * TV and turned the request down"). The record that authenticated the socket is the
     * one fact that cannot be wrong about it.
     *
     * Deliberately NOT cleared when the socket closes: the sentences that need it most
     * are drawn after the link is gone. The key id therefore outlives the lease too, and
     * must — a rename landing after the phone hung up still renames the phone those
     * sentences are about, and [onPhoneRenamed] has nothing else to recognise it by.
     */
    val controlPeer: StateFlow<ControlPeer?> = leaseholder.asStateFlow()

    /**
     * Re-publishes [keyId]'s name, so every surface drawn from [controlPeer] stops
     * naming the phone by the name the viewer has just replaced. This is the only
     * other writer: the lease install reads the label once, and while a phone holds
     * that lease [controlPeer] outranks the snapshot a rename does refresh.
     *
     * **Acquires no lock**, which is the only reason it may be called at all. Every
     * forget takes the manager monitor and then [serverLock]; a rename is committed
     * under that same manager monitor, so anything it calls that reached for
     * [serverLock] would complete the AB-BA inversion [invalidateResumes] describes.
     * The caller must also be past its own manager write — see `ReceiverApp`.
     *
     * `update` is a compare-and-set over one immutable value, so a lease installed
     * by a different phone mid-call wins outright rather than leaving that phone's
     * key id beside this one's name.
     *
     * Nothing goes on the wire. The label is this TV's own name for a phone; the
     * phone was never told it, and the v2 frame set has no field that could.
     */
    fun onPhoneRenamed(keyId: String, label: String) {
        leaseholder.update { leaseholderAfterRename(it, keyId, label) }
    }

    /**
     * Walks [ports] in order and returns the port that actually bound, or -1.
     * The caller persists and advertises the RETURNED port, never the requested one.
     */
    suspend fun start(host: String, ports: List<Int>): Int = lifecycleLock.withLock { startLocked(host, ports) }

    /**
     * Whether this server's own listening socket still accepts a connection.
     *
     * A connect rather than a look at the engine: when the address under it is removed
     * the platform destroys the sockets bound to it from outside, and nothing in Ktor
     * is told. The probe sends no request, so it never reaches the routing.
     */
    suspend fun acceptsConnections(): Boolean {
        val bound = binding ?: return false
        return withContext(Dispatchers.IO) {
            runCatching {
                Socket().use { it.connect(InetSocketAddress(bound.host, bound.port), LISTEN_PROBE_TIMEOUT_MS) }
            }.isSuccess
        }
    }

    /**
     * Binds again on the same [host] and [port] after the address under the server
     * blipped. Any lease still held is on a socket that went with the address, so it
     * is lost as DROPPED — the one reason a playing cast is held for its phone across —
     * and never as this server's own CLOSED.
     */
    suspend fun relisten(host: String, port: Int): Int = lifecycleLock.withLock {
        // The socket went with the address, so no answer to the close can come back.
        val closing = revokeActive(ControlLossReason.DROPPED, awaitAnswer = false)
        startLocked(host, listOf(port), closing)
    }

    private suspend fun startLocked(host: String, ports: List<Int>, closing: Job? = null): Int {
        stopLocked(closing)
        for (candidate in ports) {
            // Published only after startSuspend returns, but created first so the
            // routing lambda can hand a connection accepted in that window a
            // consistent host+port instead of rejecting it.
            val bound = CompletableDeferred<Pair<String, Int>>()
            val server = controlEngine(host, candidate) {
                routing {
                    tvSocket("/control") { session(bound) }
                    if (library != null) tvSocket("/library") { librarySession(library, bound) }
                    if (update != null) tvSocket("/update") { updateSession(update, bound) }
                    if (logs != null) tvSocket("/logs") { logsSession(logs, bound) }
                }
            }
            // NonCancellable: once an engine has begun listening it must reach
            // `binding` or be stopped, or a cancelled reconcile (ON_STOP mid-bind)
            // would strand a listening socket that nothing owns or can close.
            val resolved = runCatching {
                withContext(NonCancellable + Dispatchers.IO) {
                    server.startSuspend(false)
                    server.engine.resolvedConnectors().first().port
                }
            }.getOrElse { error ->
                FlickLog.w("bind", "start failed host=$host port=$candidate", error)
                runCatching { withContext(NonCancellable + Dispatchers.IO) { server.stopControlEngine() } }
                null
            } ?: continue
            binding = Binding(server, host, resolved)
            bound.complete(host to resolved)
            return resolved
        }
        FlickLog.e("bind", "no candidate port bound host=$host tried=${ports.size}")
        return -1
    }

    suspend fun stop() = lifecycleLock.withLock { stopLocked() }

    /** Non-suspending teardown for onDispose; revokes the lease now, stops the engine off-thread. */
    fun stopDetached() {
        val closing = revokeActive(ControlLossReason.CLOSED)
        lifecycleScope.launch { lifecycleLock.withLock { stopLocked(closing) } }
    }

    /** [closing] is the close of a lease revoked just before, which the engine stop would otherwise cut off. */
    private suspend fun stopLocked(closing: Job? = null) {
        val close = revokeActive(ControlLossReason.CLOSED) ?: closing
        val prior = binding ?: return
        binding = null
        withContext(NonCancellable + Dispatchers.IO) {
            if (close != null) withTimeoutOrNull(CLOSE_HANDOFF_MS) { close.join() }
            runCatching { prior.engine.stopControlEngine() }
        }
        FlickLog.i("bind", "stopped host=${prior.host} port=${prior.port}")
    }

    /** Returns the close sent to the revoked lease's socket, or null when no socket held it. */
    private fun revokeActive(reason: ControlLossReason, awaitAnswer: Boolean = true): Job? {
        val lost = synchronized(serverLock) {
            val prior = active
            active = null
            generation = counter.incrementAndGet()
            ownership.invalidate()?.also { notifyControlLost(it, reason, prior?.keyId) }
            prior
        }
        return if (awaitAnswer) lost?.closeGoingAwayAnswered(reason) else lost?.closeGoingAway(reason)
    }

    /**
     * [revokeActive] for exactly ONE lease — the socket belonging to the phone
     * being forgotten, never whichever socket happens to hold the lease by the
     * time the revoke runs.
     *
     * The identity test and the clear are one hold of [serverLock], and the test
     * is by object identity against [target] rather than by key id. `active` is
     * `@Volatile` and an idle replacement can install a different phone's socket
     * between any test and any separate mutation; a single early read followed by
     * an unconditional clear would still drop that replacement. Comparing the same
     * object under the lock revokes what was inspected, or nothing.
     */
    private fun revokeActiveConnection(target: Connection, reason: ControlLossReason) {
        val lost = synchronized(serverLock) {
            if (active !== target) return
            active = null
            generation = counter.incrementAndGet()
            ownership.invalidate()?.also { notifyControlLost(it, reason, target.keyId) }
            target
        }
        lost.closeGoingAway(reason)
    }

    fun sendTerminal(castId: String, code: CastFailureCode, retryable: Boolean, status: Int? = null, beforeReady: Boolean = false) {
        sendResult(ControlCastResult.Failed(castId, code, retryable, status, beforeReady))
    }

    fun sendReady(castId: String, probeLatencyMs: Long, startupMs: Long) {
        sendResult(ControlCastResult.Ready(castId, probeLatencyMs, startupMs))
    }

    /**
     * The film is playing silent, told once to the phone that asked for it.
     *
     * Not a [ControlCastResult]: every member of that type is a cast OUTCOME the
     * phone waits on, and three of them release ownership. This releases nothing
     * and resolves nothing — the cast carries on exactly as it was — so it takes
     * the guarded [emit] the `state` feed uses rather than the result path.
     *
     * With no live lease it is dropped and nothing is retained. The reading belongs
     * to a cast, and a cast with no owner has nobody to correlate it against.
     */
    fun sendAudioSilent(castId: String, mime: String) {
        val connection = active ?: return
        if (!ownership.isCurrent(connection.token, connection.generation, castId)) return
        if (!speaksUnprompted(connection.inheritedCast.get())) return
        emit(connection, json(audioSilentFrameFields(castId, mime)))
    }

    /**
     * The film's audio tracks, for the phone's picker. The session calls this only once
     * the cast's `loadReady` has gone out, and goes through the same lease, ownership and
     * takeover gates as [sendAudioSilent].
     *
     * Every listing is remembered for the cast even when it cannot be delivered, so a
     * reattach can resend what changed while the phone was away. [forced] answers a
     * `setAudioTrack` whether or not anything changed: the phone holds a pending pick
     * that only a listing resolves.
     *
     * Sent in call order behind `loadReady` (see [emitInOrder]): a listing that
     * overtook it would reach a phone that has not yet adopted the cast it names.
     */
    fun sendAudioTracks(castId: String, tracks: List<AudioTrackInfo>, forced: Boolean) {
        val entries = audioTrackWireEntries(tracks)
        if (entries.isEmpty()) return
        // One monitor over the hold check, the feed's decision and the queueing, shared
        // with the reattach answer: a listing either goes out behind that answer or is
        // remembered for it to carry — never lost between the two, never queued ahead of
        // an older one.
        synchronized(audioTracksFeed) {
            val connection = active
            val held = connection?.listingsHeld?.get() == true
            val deliverable = connection != null &&
                !held &&
                holdsLease(connection) &&
                ownership.isCurrent(connection.token, connection.generation, castId) &&
                speaksUnprompted(connection.inheritedCast.get())
            val lease = connection?.generation ?: -1L
            if (!audioTracksFeed.offer(castId, entries, forced, deliverable, lease, SystemClock.elapsedRealtime())) {
                if (forced) FlickLog.i("ws", "audioTracks drop reason=${if (held) "reattaching" else "no_lease"} forced=true castIdFp=${FlickLog.fp(castId)}")
                return
            }
            FlickLog.i("ws", "audioTracks emit ${audioTracksSummary(entries)} forced=$forced castIdFp=${FlickLog.fp(castId)}")
            emitInOrder(connection!!, json(audioTracksFrameFields(castId, entries)))
        }
    }

    /** Whether a cast is loading or playing, so the direct link to its phone is in use. Safe from any thread. */
    fun castActive(): Boolean = ownership.isBusy()

    /** The phone whose control socket is installed now, or null. Never times out: a phone that left without a close still counts. */
    fun controllerKeyId(): String? = active?.keyId

    /** Main-thread local TV exit uses the same cast-correlated terminal path as WS stop. */
    fun stopLocalCast(): Boolean {
        val connection = active ?: return false
        val castId = ownership.currentCast(connection.token, connection.generation) ?: return false
        return stopCast(connection, castId)
    }

    /** Forget revokes the live controller before a durable key clear can reopen pairing. */
    fun forgetAllPairings(): Boolean {
        val connection = active
        val castId = connection?.let { ownership.currentCast(it.token, it.generation) }
        if (connection != null && castId != null) stopCast(connection, castId)
        revokeActive(ControlLossReason.REVOKED)
        val cleared = pairing.forgetAllPairings()
        if (cleared) {
            main.post { commands.onPhoneForgotten(null) }
            // The revoke above ends the cast through the player while there is
            // still an owner to do it; this pair runs the same after-the-write
            // discipline [forget] does, and for the same reason. A durable commit
            // is not instantaneous, so a handshake that cached a credential
            // before it can otherwise finish its proof and take the lease during
            // the write — after which nothing would look at it again.
            invalidateResumes(null)
            revokeActive(ControlLossReason.REVOKED)
        }
        return cleared
    }

    /**
     * Marks every outstanding resume handshake a forget invalidates —
     * [forgottenKeyId] null for a forget-all — and must be called AFTER the
     * durable write and BEFORE the lease is read.
     *
     * That order is the whole guarantee, and it holds because a ticket is
     * registered before [PairingManager.findKey] is called. A handshake already
     * registered when the sweep runs is marked here; one registered after the
     * sweep reads a store the write has already changed, so it caches nothing;
     * one that installs a lease in between is found by the `active` read that
     * follows. There is no fourth case, and therefore no window.
     *
     * The sweep takes no lock. Re-reading [PairingManager] from inside the
     * install block would acquire [serverLock] → manager monitor while every
     * forget acquires manager monitor → [serverLock], which is an AB-BA inversion
     * that can deadlock the control server; a `@Volatile` flag owned by this
     * class is readable under [serverLock] alone.
     */
    private fun invalidateResumes(forgottenKeyId: String?) {
        outstandingResumes.forEach {
            if (forgetInvalidatesResumeChallenge(it.keyId, forgottenKeyId)) it.revoked = true
        }
    }

    /**
     * Forgets ONE phone and, only if that phone is the one holding the live
     * control lease, ends its session. Forgetting phone B must never drop phone A
     * off a running film.
     *
     * **The durable write goes first**, which deliberately inverts
     * [forgetAllPairings]'s order. There the revoke precedes the clear because the
     * action is all-or-nothing and closes the screen; here the return value drives
     * a row that stays on screen. Revoking first would mean that a rejected
     * `SharedPreferences` write returns false — the row remains, the UI reports
     * that nothing happened — while the phone that was casting has in fact just
     * been cut off. Ordering it this way makes false mean nothing happened, which
     * is the only version of it the user is not misled by. The cost is the
     * microseconds between the write and the revoke, in which an already
     * authenticated socket stays authenticated: it gains no capability it did not
     * hold a moment earlier, and a cast started inside that window is still
     * caught, because the lease is read after the write.
     *
     * [invalidateResumes] runs between the two and is not optional. Re-authenticating
     * is NOT blocked by the store alone: [authenticate] reads the credential once
     * at `resumeInit` and validates `resumeProof` against that cached copy, so a
     * phone that opened its handshake before the write completes its proof
     * afterwards against a record this TV no longer has. The whole
     * `resumeInit` → `resumeProof` round trip is up to [AUTH_TIMEOUT_MS], and a
     * paired phone can hold spare half-finished handshakes open indefinitely, so
     * that is a durable bypass of Forget rather than a race worth rounding down.
     */
    fun forget(keyId: String): Boolean {
        if (!pairing.forget(keyId)) return false
        invalidateResumes(keyId)
        // A cast held for this phone after its socket died has no lease to revoke
        // below, and the phone can no longer come back for it.
        main.post { commands.onPhoneForgotten(keyId) }
        val connection = synchronized(serverLock) { active } ?: return true
        if (!forgetRevokesActiveConnection(keyId, connection.keyId)) return true
        val castId = ownership.currentCast(connection.token, connection.generation)
        // A cast is torn down through the player BEFORE the socket goes: the
        // revoke invalidates the lease, and a film left decoding past that point
        // has no owner left to stop it and no socket to report `stopped` on. A
        // phone that is merely connected has no cast and needs none of this — the
        // revoke alone is the whole job.
        if (castId != null) stopCast(connection, castId)
        revokeActiveConnection(connection, ControlLossReason.FORGOTTEN)
        FlickLog.i("pair", "forget revoked session keyIdFp=${FlickLog.fp(keyId)} hadCast=${castId != null}")
        return true
    }

    private fun sendResult(result: ControlCastResult) {
        val castId = when (result) {
            is ControlCastResult.Accepted -> result.castId
            is ControlCastResult.Ready -> result.castId
            is ControlCastResult.Failed -> result.castId
            is ControlCastResult.Stopped -> result.castId
        }
        val connection = active ?: return
        if (!ownership.isCurrent(connection.token, connection.generation, castId)) return
        val terminal = result is ControlCastResult.Failed || result is ControlCastResult.Stopped
        if (!terminal && !speaksUnprompted(connection.inheritedCast.get())) return
        val frame = resultFrame(result)
        // A terminal result authorizes an idle replacement immediately. Capture
        // this lease's sender before releasing ownership so that replacement does
        // not suppress the final result for the socket that owned the cast.
        // `loadReady` in call order, so the audio-track listing sent right after it can
        // never reach the phone first.
        if (terminal) connection.emitBeforeClose(frame) else emitInOrder(connection, frame)
        if (terminal) {
            synchronized(serverLock) { ownership.clearCast(connection.token, connection.generation, castId) }
            releaseDirectLink(connection.peer, "cast_failed")
        }
    }

    private suspend fun DefaultWebSocketServerSession.session(bound: CompletableDeferred<Pair<String, Int>>) {
        // Snapshot once: host and port then belong to the same bind for the whole
        // session, and a connection accepted in the publication window waits for
        // the binding instead of being rejected.
        val (host, port) = withTimeoutOrNull(BIND_PUBLISH_TIMEOUT_MS) { bound.await() } ?: return closePolicy("not_bound")
        val hosts = call.request.headers.getAll(HttpHeaders.Host)
        val peer = peerIdentity(call.request.local)
        FlickLog.d("ws", "connect peer=$peer hostHdrCount=${hosts?.size ?: 0}")
        if (port !in 1..65535) return closePolicy("port_unbound port=$port")
        if (hosts != listOf("$host:$port")) return closePolicy("host_pin got=${hosts?.joinToString(",") ?: "none"} want=$host:$port")
        if (!MediaUrlValidator.isPrivateIpv4(peer)) return closePolicy("peer_not_private peer=$peer")
        // Keyed on the same non-resolving peer identity the gate above accepted, so
        // one host cannot hold every pre-auth permit and lock the owner's own phone
        // out of both pairing and resume. The wire answer is the generic policy
        // close either way; only this device-local reason says which cap was hit.
        val permit = when (val decision = preAuthConnections.tryAcquire(peer)) {
            is ConnectionPermit.Granted -> decision.permit
            ConnectionPermit.PeerLimit -> return closePolicy("preauth_limit scope=peer peer=$peer")
            ConnectionPermit.GlobalLimit -> return closePolicy("preauth_limit scope=global peer=$peer")
        }

        val emitLock = Mutex()
        val ended = Job()
        // When the writer last ACCEPTED a frame, which is not when TCP flushed one:
        // Ktor's send suspends once the outgoing channel backs up behind a socket
        // that is not draining. A value that stops advancing is therefore a stalled
        // write side — what a phone whose ping never came back is looking at from
        // the far end, and indistinguishable at the sender from a TV that stopped
        // reading.
        val lastTxMs = AtomicLong(SystemClock.elapsedRealtime())
        val emit: suspend (String) -> Unit = { payload -> emitLock.withLock { send(Frame.Text(payload)); lastTxMs.set(SystemClock.elapsedRealtime()) } }
        // Deliberately outlives [authenticate]: the lease decision below is the
        // point a concurrent forget has to be able to reach, so the ticket is
        // dropped there rather than when the handshake returns. The finally is the
        // net for every other exit, including the auth timeout's cancellation.
        val resume = AtomicReference<ResumeTicket?>()
        try {
            val handshake = try { withTimeoutOrNull(AUTH_TIMEOUT_MS) { authenticate(emit, peer, host, port, resume) } } finally { permit.release() }
                ?: return closePolicy("auth_timeout_or_denied")
            // Phase 2, and deliberately OUTSIDE the deadline above: the only way to
            // arrive here is with a code this TV minted, and what is being waited on
            // is a person walking to the television. A peer that cannot produce such
            // a code never reaches this line at all. The pre-auth permit has already
            // been released in the finally above, so a decision in progress does not
            // hold a slot against anyone else's phone.
            val auth = when (handshake) {
                is Handshake.Authenticated -> handshake.auth
                is Handshake.AwaitingConfirmation ->
                    confirmPairing(emit, handshake, peer, host, port) ?: return closePolicy("pair_not_confirmed")
            }
            FlickLog.i("auth", "ok mode=${if (auth.resumed) "resume" else "pair"} keyIdFp=${FlickLog.fp(auth.record.keyId)} peer=$peer")

            // The session itself is the lease token, so an atomic idle replacement can
            // close exactly the displaced socket after installing the new lease.
            val token: Any = this
            lateinit var connection: Connection
            var displaced: Any? = null
            var inherited: String? = null
            val admission = synchronized(serverLock) {
                // A `@Volatile` read of this server's own state, never a re-read of
                // PairingManager: the forget path acquires the manager monitor and
                // then [serverLock], so reaching back for the store from inside this
                // block would invert that order. The `pair` path installs a record
                // [PairingManager.commitConfirmedPair] has just committed and carries
                // no ticket at all, so it can never be refused here.
                val previous = active
                val decision = leaseAdmission(
                    resumeRevoked = resume.get()?.revoked == true,
                    busy = ownership.isBusy(),
                    sameController = previous?.keyId == auth.record.keyId,
                )
                if (decision == LeaseAdmission.INSTALL || decision == LeaseAdmission.TAKEOVER) {
                    val next = counter.incrementAndGet()
                    connection = Connection(this, token, next, auth.record.keyId, peer, emit, emitLock, ended = ended)
                    displaced = if (decision == LeaseAdmission.TAKEOVER) {
                        ownership.takeOverController(token, next).displaced
                    } else {
                        ownership.adoptIdleConnection(token, next)?.displaced
                    }
                    if (decision == LeaseAdmission.TAKEOVER) {
                        inherited = ownership.currentCast(token, next)
                        // Before the install below: a listing that finds this socket
                        // installed must also find it waiting for its first `loadMedia`.
                        connection.inheritedCast.set(inherited)
                    }
                    generation = next
                    active = connection
                    if (decision == LeaseAdmission.TAKEOVER) {
                        // Posted under [serverLock], where every control loss is posted
                        // too: a revoke of this new lease cannot reach the main thread
                        // ahead of the move and be discarded as a stranger's.
                        val from = previous?.generation
                        if (inherited != null && from != null) main.post { commands.onControlLeaseMoved(from, next) }
                    } else {
                        // Under [serverLock] for the same reason: the loss of this lease
                        // must never reach the main thread ahead of its arrival.
                        val keyId = auth.record.keyId
                        main.post { commands.onPhoneReturned(keyId, next) }
                    }
                }
                decision
            }
            // The ticket has done its work the moment that decision is taken under
            // [serverLock]: a forget arriving from here on either finds this lease
            // installed and revokes it, or finds nothing to revoke.
            resume.getAndSet(null)?.let(outstandingResumes::remove)
            when (admission) {
                // The wire reason stays the generic proof failure. It is what this
                // phone gets on its next connection anyway, once `resumeInit` cannot
                // find the record, so the frame enumerates nothing new.
                LeaseAdmission.FORGOTTEN -> {
                    FlickLog.i("auth", "resume refused reason=forgotten keyIdFp=${FlickLog.fp(auth.record.keyId)} peer=$peer")
                    emit(deniedFrame(DENIED_PROOF))
                    return closePolicy("resume_forgotten")
                }
                LeaseAdmission.BUSY -> {
                    FlickLog.i("ws", "busy reason=active_cast")
                    if (auth.resumed) emit(resumed(auth, host, port))
                    emit(json(linkedMapOf("t" to "busy", "v" to 2, "reason" to "active_cast")))
                    close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "busy"))
                    return
                }
                LeaseAdmission.TAKEOVER ->
                    FlickLog.i("ws", "takeover keyIdFp=${FlickLog.fp(auth.record.keyId)} castIdFp=${inherited?.let(FlickLog::fp) ?: "none"} peer=$peer")
                LeaseAdmission.INSTALL -> Unit
            }
            library?.onControlProven(auth.record.keyId, peer)
            // Published as soon as the lease is this connection's, so a screen raised by
            // the very first command on it already names the phone that sent it. The key
            // id rides along in the same value rather than in a field beside it: this
            // runs on a Ktor worker and [onPhoneRenamed] runs on the main thread, and two
            // independent writes can interleave into one phone's key id beside another's
            // name.
            leaseholder.value = ControlPeer(auth.record.keyId, auth.record.label)
            if (auth.resumed) emit(resumed(auth, host, port))
            // The new lease is visible before the old idle socket is closed. Its finally
            // cannot release or poison this lease because every release checks token+gen.
            (displaced as? DefaultWebSocketServerSession)?.launch {
                runCatching { close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, ControlLossReason.SUPERSEDED.wire)) }
            }

            stateFeed(connection)
            // Seeded at the lease rather than at connect, so the first beat measures
            // this session and not the handshake that ran before it.
            val lastRxMs = AtomicLong(SystemClock.elapsedRealtime())
            heartbeat(connection, lastRxMs, lastTxMs)
            val pings = PingGate(SystemClock::elapsedRealtime)
            try {
                for (frame in incoming) {
                    // Monotonic, and taken before anything is parsed: this is when the
                    // frame reached the app, so every interval derived from it starts
                    // there rather than after work this loop chose to do first. Wall
                    // clock cannot be used — a TV that steps its clock mid-cast would
                    // otherwise report a negative or an invented delay.
                    val rxAtMs = SystemClock.elapsedRealtime()
                    lastRxMs.set(rxAtMs)
                    library?.onControlHeard(connection.keyId, rxAtMs)
                    if (frame !is Frame.Text || !frame.fin) { closeUnsupported(); return }
                    val text = frame.readText()
                    if (text.toByteArray(Charsets.UTF_8).size > CONTROL_MAX_FRAME_BYTES) { closeTooBig(); return }
                    val objectValue = StrictJson.objectOnly(text)
                    if (objectValue == null) { rejectMalformed(connection, null, null); return }
                    val type = objectValue.string("t")?.value
                    // Stamped before dispatch so the feed is already hot on the tick that
                    // reports the command's effect.
                    if (StateFeedCadence.heats(type)) connection.lastCommandAtMs.set(rxAtMs)
                    val command = controlCommandLabel(type)
                    // Info and not verbose, which is the whole difference between a
                    // diagnostic and a decoration: [FlickLog.v] reaches logcat only under
                    // BuildConfig.DEBUG, and the builds a stall like this is reproduced on
                    // are release ones. A line that exists only in the build nobody hits
                    // the bug on is not instrumentation.
                    if (logsFrameArrival(command)) FlickLog.i("ws", "frame in cmd=$command atMs=$rxAtMs")
                    val handled = authenticatedCommand(objectValue, connection, peer, pings)
                    // Paired with the line above by atMs, and the pair is the point: a
                    // frame that arrived on time and took thirty seconds to handle is a
                    // different defect from one the socket delivered thirty seconds
                    // late, and neither line alone tells the two apart.
                    val tookMs = SystemClock.elapsedRealtime() - rxAtMs
                    if (logsFrameCompletion(command, tookMs)) {
                        FlickLog.i("ws", "frame done cmd=$command tookMs=$tookMs atMs=$rxAtMs")
                    }
                    if (!handled) { rejectMalformed(connection, type, objectValue.string("castId")?.value); return }
                }
            } finally {
                val released = synchronized(serverLock) {
                    if (!ownership.release(token, connection.generation)) false else {
                        if (active?.token === token && active?.generation == connection.generation) active = null
                        generation = counter.incrementAndGet()
                        true
                    }
                }
                FlickLog.i("ws", "close gen=${connection.generation} peer=$peer released=$released")
                IncidentJournal.record("control_close", "gen" to connection.generation, "released" to released)
                // Reached only when this socket still HELD the lease when it ended —
                // every revoke above clears ownership first, so `released` is false
                // there. That is what makes DROPPED provable rather than assumed.
                if (released) notifyControlLost(connection.generation, ControlLossReason.DROPPED, connection.keyId)
                releaseDirectLink(peer, "control_close")
                library?.onControlEnded(connection.keyId, SystemClock.elapsedRealtime())
            }
        } finally {
            resume.getAndSet(null)?.let(outstandingResumes::remove)
            ended.complete()
        }
    }

    /**
     * `/control`'s pre-read gates, unweakened, then the library's own handshake and permit
     * pool (library-channel §2). The library never draws on [preAuthConnections].
     */
    private suspend fun DefaultWebSocketServerSession.librarySession(library: LibraryServer, bound: CompletableDeferred<Pair<String, Int>>) {
        val (host, port) = withTimeoutOrNull(BIND_PUBLISH_TIMEOUT_MS) { bound.await() } ?: return closePolicy("library not_bound")
        val hosts = call.request.headers.getAll(HttpHeaders.Host)
        val peer = peerIdentity(call.request.local)
        if (port !in 1..65535) return closePolicy("library port_unbound port=$port")
        if (hosts != listOf("$host:$port")) return closePolicy("library host_pin got=${hosts?.joinToString(",") ?: "none"} want=$host:$port")
        if (!MediaUrlValidator.isPrivateIpv4(peer)) return closePolicy("library peer_not_private peer=$peer")
        library.serve(this, peer, host, port)
    }

    /** The same pre-read gates as [librarySession] (update-channel §2); the update server has its own permit pool. */
    private suspend fun DefaultWebSocketServerSession.updateSession(update: UpdateServer, bound: CompletableDeferred<Pair<String, Int>>) {
        val (host, port) = withTimeoutOrNull(BIND_PUBLISH_TIMEOUT_MS) { bound.await() } ?: return closePolicy("update not_bound")
        val hosts = call.request.headers.getAll(HttpHeaders.Host)
        val peer = peerIdentity(call.request.local)
        if (port !in 1..65535) return closePolicy("update port_unbound port=$port")
        if (hosts != listOf("$host:$port")) return closePolicy("update host_pin got=${hosts?.joinToString(",") ?: "none"} want=$host:$port")
        if (!MediaUrlValidator.isPrivateIpv4(peer)) return closePolicy("update peer_not_private peer=$peer")
        update.serve(this, peer, host, port)
    }

    /** The same pre-read gates as [updateSession] (logs-channel §5.1); the logs server has its own permit pool. */
    private suspend fun DefaultWebSocketServerSession.logsSession(logs: LogsServer, bound: CompletableDeferred<Pair<String, Int>>) {
        val (host, port) = withTimeoutOrNull(BIND_PUBLISH_TIMEOUT_MS) { bound.await() } ?: return closePolicy("logs not_bound")
        val hosts = call.request.headers.getAll(HttpHeaders.Host)
        val peer = peerIdentity(call.request.local)
        if (port !in 1..65535) return closePolicy("logs port_unbound port=$port")
        if (hosts != listOf("$host:$port")) return closePolicy("logs host_pin got=${hosts?.joinToString(",") ?: "none"} want=$host:$port")
        if (!MediaUrlValidator.isPrivateIpv4(peer)) return closePolicy("logs peer_not_private peer=$peer")
        logs.serve(this, peer, host, port)
    }

    private suspend fun DefaultWebSocketServerSession.authenticate(
        emit: suspend (String) -> Unit,
        peer: String,
        host: String,
        port: Int,
        resume: AtomicReference<ResumeTicket?>,
    ): Handshake? {
        var malformed = 0
        var negotiation: Pair<String, String>? = null
        var challenge: Auth? = null
        val proofGate = ResumeProofGate()
        // A schema mismatch otherwise looks exactly like a silent six-second hang.
        fun overBudget(kind: String): Boolean {
            malformed++
            FlickLog.v("ws", "preauth malformed kind=$kind count=$malformed peer=$peer")
            return malformed >= MAX_PREAUTH_FRAMES
        }
        for (frame in incoming) {
            if (frame !is Frame.Text || !frame.fin) { closeUnsupported(); return null }
            val text = frame.readText()
            if (text.toByteArray(Charsets.UTF_8).size > CONTROL_MAX_FRAME_BYTES) { closeTooBig(); return null }
            val obj = StrictJson.objectOnly(text)
            if (obj == null) {
                if (challenge != null) { emit(deniedFrame(DENIED_UNKNOWN)); return null }
                if (overBudget("not_object")) return null
                continue
            }
            val type = obj.string("t")?.value
            if (challenge != null && type != "resumeProof") { emit(deniedFrame(DENIED_UNKNOWN)); return null }
            when (type) {
                "negotiate" -> {
                    if (negotiation != null || challenge != null || !obj.exactly(NEGOTIATE_FIELDS) || obj.integer("v") != 2L || obj.integer("minV") != 2L || obj.integer("maxV") != 2L || !id(obj.string("clientNonce")?.value)) {
                        if (overBudget("negotiate")) return null
                        continue
                    }
                    val clientNonce = obj.string("clientNonce")!!.value
                    negotiation = clientNonce to randomId()
                    emit(json(negotiatedFrameFields(clientNonce, negotiation.second, pairing.tvId, CAP)))
                }
                "pair" -> {
                    val negotiated = negotiation
                    if (!obj.exactly(PAIR_FIELDS) || obj.integer("v") != 2L || negotiated == null || obj.string("clientNonce")?.value != negotiated.first || obj.string("serverNonce")?.value != negotiated.second || !code(obj.string("code")?.value) || !label(obj.string("device")?.value, 80)) {
                        if (overBudget("pair")) return null
                        continue
                    }
                    negotiation = null // exactly one pair can consume a negotiation.
                    val pairResult = synchronized(serverLock) {
                        if (ownership.isBusy()) null else pairing.attemptPair(obj.string("code")!!.value, obj.string("device")!!.value, peer)
                    }
                    FlickLog.i("pair", "attempt result=${pairResult?.let { it::class.simpleName } ?: "Busy"} peer=$peer")
                    // Every refusal is answered HERE, inside the six-second window,
                    // before any confirmation exists — so the bytes a wrong code
                    // receives, and the moment it receives them, are what they were
                    // before this feature. Only a proven code opens the window below,
                    // which is what keeps the prompt from being an oracle for one.
                    //
                    // Both conditions have to hold. [pairOutcomePhase] is the rule the
                    // tests pin, rather than the shape of a `when` in here, and the
                    // cast is the reason the value can be used at all; requiring the
                    // two to agree means a divergence fails closed into a denial.
                    val confirming = pairResult as? PairAttemptResult.NeedsConfirmation
                    if (confirming == null || pairOutcomePhase(pairResult) != PairOutcomePhase.CONFIRM) {
                        emit(deniedFrame(deniedReasonFor(pairResult)))
                        return null
                    }
                    return Handshake.AwaitingConfirmation(
                        ticket = confirming.ticket,
                        clientNonce = negotiated.first,
                        serverNonce = negotiated.second,
                    )
                }
                "resumeInit" -> {
                    if (challenge != null || negotiation != null || !obj.exactly(RESUME_INIT_FIELDS) || obj.integer("v") != 2L || !id(obj.string("tvId")?.value) || !id(obj.string("keyId")?.value) || !id(obj.string("clientNonce")?.value)) {
                        if (overBudget("resumeInit")) return null
                        continue
                    }
                    val claimedKeyId = obj.string("keyId")!!.value
                    // Registered BEFORE the store is read, and the order is the
                    // whole guarantee — see [invalidateResumes]. Registering after
                    // would leave a handshake that had already read a credential
                    // invisible to a forget sweeping between the two. The
                    // `challenge != null` guard above admits exactly one
                    // `resumeInit` per session, so this can only ever run once.
                    val ticket = ResumeTicket(claimedKeyId)
                    outstandingResumes.add(ticket)
                    resume.set(ticket)
                    val record = pairing.findKey(obj.string("tvId")!!.value, claimedKeyId)
                    if (record == null) {
                        FlickLog.i("auth", "resume denied reason=unknown_key keyIdFp=${FlickLog.fp(claimedKeyId)} peer=$peer")
                        emit(deniedFrame(DENIED_PROOF))
                        return null
                    }
                    challenge = Auth(record, peer, obj.string("clientNonce")!!.value, randomId(), pairing.tvName, true)
                    proofGate.issue()
                    emit(challenge(challenge, host, port))
                }
                "resumeProof" -> {
                    val value = challenge
                    // Consume before validation: no alternate proof can be tried
                    // against this nonce pair, regardless of why it was rejected.
                    if (!proofGate.consume() || value == null || !obj.exactly(RESUME_PROOF_FIELDS) || obj.integer("v") != 2L || obj.string("tvId")?.value != pairing.tvId || obj.string("keyId")?.value != value.record.keyId || obj.string("clientNonce")?.value != value.clientNonce || obj.string("serverNonce")?.value != value.serverNonce || !proof(obj.string("proof")?.value) || !constant(obj.string("proof")!!.value, hmac(value, "client", host, port))) {
                        challenge = null
                        FlickLog.i("auth", "resume denied reason=proof peer=$peer")
                        emit(deniedFrame(DENIED_PROOF))
                        return null
                    }
                    challenge = null
                    return Handshake.Authenticated(value)
                }
                else -> if (overBudget("unknown_type")) return null
            }
        }
        return null
    }

    /**
     * Phase 2 of a first-time pairing: the TV asks the room, and this waits for the
     * answer. Returns null for every answer that is not an allow.
     *
     * There is no absolute deadline above this call, and that is safe for exactly one
     * reason — the code has already been proven. What bounds it instead is three
     * independent clocks on the same single-shot decision: this window, the manager's
     * own tick past the ticket's deadline, and the peer hanging up. Whichever lands
     * first is the answer all three then read back, so the screen and the wire cannot
     * disagree.
     *
     * Expiry resolves to a DENIAL. Nothing here can produce an allow that a person
     * did not press.
     */
    private suspend fun DefaultWebSocketServerSession.confirmPairing(
        emit: suspend (String) -> Unit,
        awaiting: Handshake.AwaitingConfirmation,
        peer: String,
        host: String,
        port: Int,
    ): Auth? {
        val ticket = awaiting.ticket
        val outcome = coroutineScope {
            // A phone that hangs up is no longer asking, so the TV must stop asking
            // the room about it — otherwise the card sits there for the rest of the
            // window naming a device that has gone, and the owner is answering a
            // question about nothing.
            val hangup = launch {
                runCatching { closeReason.await() }
                // A cancelled watcher means the decision has already landed, and
                // `runCatching` catches its own cancellation, so the check is what
                // stops this proposing a withdrawal after the answer.
                if (isActive) pairing.resolvePendingPair(ticket, PairConfirmationOutcome.WITHDRAWN)
            }
            val settled = withTimeoutOrNull(PairingManager.CONFIRM_WINDOW_MS) { ticket.await() }
                ?: pairing.resolvePendingPair(ticket, PairConfirmationOutcome.EXPIRED)
            hangup.cancel()
            settled
        }
        FlickLog.i("pair", "confirmation outcome=$outcome peer=$peer")
        if (outcome != PairConfirmationOutcome.ALLOWED) {
            // WITHDRAWN is usually the peer's own hang-up, so there may be nothing
            // left to answer. The other refusals are ordinary and must still be told.
            runCatching { emit(deniedFrame(deniedReasonForConfirmation(outcome))) }
            return null
        }
        val committed = pairing.commitConfirmedPair(ticket)
        return when (committed) {
            is PairAttemptResult.Success -> {
                val auth = Auth(
                    PairingRecord(committed.keyId, committed.key, committed.deviceLabel),
                    peer,
                    awaiting.clientNonce,
                    awaiting.serverNonce,
                    pairing.tvName,
                    false,
                )
                emit(paired(auth, host, port))
                auth
            }
            // A rejected durable write is the same `storage` denial it always was.
            else -> { runCatching { emit(deniedFrame(deniedReasonFor(committed))) }; null }
        }
    }

    private fun authenticatedCommand(o: StrictJsonValue.Obj, connection: Connection, peer: String, pings: PingGate): Boolean {
        val type = o.string("t")?.value ?: return false
        if (!ascii(type, 32) || o.integer("v") != 2L) return false
        fun castId() = o.string("castId")?.value?.takeIf(::id)
        fun stale(cast: String) = emit(connection, commandRejected(cast, type, "stale_cast"))
        when (type) {
            "ping" -> {
                val id = o.string("id")?.value
                if (!o.exactly(PING_FIELDS) || !id(id) || !pings.tryAcquire()) return false
                emit(connection, json(linkedMapOf("t" to "pong", "v" to 2, "id" to id)))
            }
            "loadMedia" -> {
                // Seven independent reject conditions used to collapse into one
                // silent `return false` that the phone reported as startup_timeout.
                fun reject(reason: String): Boolean {
                    FlickLog.i("cast", "loadMedia reject reason=$reason peer=$peer")
                    return false
                }
                val cast = castId() ?: return reject("fields")
                val duration = o.integer("durationMs") ?: return reject("duration")
                val start = o.integer("startMs") ?: return reject("start")
                val url = o.string("url")?.value
                val title = o.string("title")?.value
                if (!loadFieldsAccepted(o.fields.keys)) return reject("fields")
                if (!url(url, peer)) return reject("url")
                if (!label(title, 200)) return reject("title")
                if (!ms(duration)) return reject("duration")
                if (!ms(start) || (duration > 0 && start > duration)) return reject("start")
                val subtitle = if (SUB_URL_FIELD in o.fields) {
                    val subUrl = o.string(SUB_URL_FIELD)?.value
                    val subLabel = o.string(SUB_LABEL_FIELD)?.value
                    val subLang = o.string(SUB_LANG_FIELD)?.value
                    // subUrl is attacker-controlled and is fetched by the player,
                    // so it goes through the media URL's pinning rules unweakened.
                    if (!subtitleUrl(subUrl, peer)) return reject("subUrl")
                    if (!label(subLabel, 200)) return reject("subLabel")
                    if (SUB_LANG_FIELD in o.fields && !isSubtitleLanguageTag(subLang)) return reject("subLang")
                    ExternalSubtitle(subUrl!!, subLabel!!, subLang)
                } else {
                    null
                }
                // Decided under [serverLock], waited on WITHOUT it: the main thread takes
                // that lock itself (terminal results, a local stop, a forget), so waiting
                // for it while holding the lock could only ever end at the deadline.
                var inherited: String? = null
                val adoption = synchronized(serverLock) {
                    if (active?.token !== connection.token || active?.generation != connection.generation) return reject("ownership")
                    // The adoption, the hold and the spend of the inherited cast are one step
                    // under [audioTracksFeed]'s monitor, which every listing is decided under:
                    // none can see this socket owning the cast without also seeing it held.
                    // Order is [serverLock] then the feed monitor; nothing takes them the
                    // other way round.
                    val adopted = synchronized(audioTracksFeed) {
                        ownership.adoptCast(connection.token, connection.generation, cast).also {
                            if (it != ControlOwnership.CastAdoption.STALE_LEASE) {
                                // Spent by the first `loadMedia` on this socket whatever it asks
                                // for. A new cast may be the phone reattaching to a film it lost
                                // the socket of; a repeat may only be that on the socket that
                                // inherited the cast. Held before the inherited cast is spent,
                                // which is what lets this socket speak unprompted: from here
                                // until the reattach answer is on its way, a listing is only
                                // remembered. Released below on every path that is not a
                                // readopt, and by [sendReattached] on the one that is.
                                if (it == ControlOwnership.CastAdoption.NEW || connection.inheritedCast.get() == cast) {
                                    connection.listingsHeld.set(true)
                                }
                                inherited = connection.inheritedCast.getAndSet(null)
                            }
                        }
                    }
                    adopted.also {
                        if (it == ControlOwnership.CastAdoption.NEW) pairing.closeSurface()
                        if (it != ControlOwnership.CastAdoption.STALE_LEASE) DirectLinkReset.castStarted()
                    }
                }
                val reload = when (adoption) {
                    ControlOwnership.CastAdoption.STALE_LEASE -> return reject("stale_lease")
                    ControlOwnership.CastAdoption.DUPLICATE -> true
                    ControlOwnership.CastAdoption.NEW -> false
                }
                val reattach = !reload || inherited == cast
                val readopted = AtomicBoolean(false)
                var answering = false
                try {
                    val postedAtMs = SystemClock.elapsedRealtime()
                    // A reload that misses the deadline still runs when the main thread
                    // reaches it, as it always has: it is answered `loadAccepted` either way,
                    // and abandoning it would drop the subtitle the viewer just chose.
                    val adopted = onMainAdoption(connection, cast, abandonOnTimeout = !reload) {
                        val kept = if (reattach) commands.onReadoptMedia(connection.generation, connection.keyId, cast, url!!) else null
                        if (kept != null) {
                            readopted.set(true)
                            kept
                        } else {
                            // Not a reattach after all: released before the cast starts, on the
                            // thread every listing is offered from, so none of its own is missed.
                            releaseListings(connection)
                            if (reload) {
                                // A repeat for the live cast is how the phone attaches or
                                // removes an external subtitle mid-watch. Replaying the
                                // retained result unconditionally would discard the
                                // validated frame and silently drop the selection.
                                commands.onReloadMedia(connection.generation, cast, url!!, title!!, duration, start, subtitle, connection.keyId)
                                    ?: commands.replayResult(cast)
                            } else {
                                commands.onLoadMedia(connection.generation, cast, url!!, title!!, duration, start, subtitle, connection.keyId)
                            }
                        }
                    }
                    val adoptMs = SystemClock.elapsedRealtime() - postedAtMs
                    if (adopted is MainHandoff.Outcome.TimedOut && !reload) {
                        // Abandoned, so the main thread will never start this cast; the
                        // ownership it was adopted under is handed back before the refusal.
                        synchronized(serverLock) { ownership.clearCast(connection.token, connection.generation, cast) }
                        // Deliberately NOT one of the six sender-side validation rejects
                        // above. Those are the phone's frame being wrong; this is THIS TV's
                        // main thread failing to answer inside its budget, which is the stall
                        // the heartbeat instrumentation exists to catch — so it gets its own
                        // tag and its own count rather than hiding among faults that belong
                        // to the other device.
                        FlickLog.w(
                            "main",
                            "loadMedia stalled budgetMs=$MAIN_ADOPTION_TIMEOUT_MS " +
                                "n=${mainThreadStalls.incrementAndGet()} castIdFp=${FlickLog.fp(cast)}",
                        )
                        return false
                    }
                    if (mainAdoptionSlow(adoptMs)) {
                        FlickLog.w(
                            "main",
                            "loadMedia slow adoptMs=$adoptMs budgetMs=$MAIN_ADOPTION_TIMEOUT_MS " +
                                "kind=${if (reload) "reload" else "new"} castIdFp=${FlickLog.fp(cast)}",
                        )
                    }
                    val outcome = (adopted as? MainHandoff.Outcome.Done)?.value
                        ?: if (reload) ControlCastResult.Accepted(cast) else null
                    // Re-read under the lock the adoption was decided under, against the
                    // same token, generation and cast. Anything that took the lease away
                    // meanwhile — revoke, forget, teardown — has already closed this socket
                    // and posted the control loss that ends a session the main thread did
                    // start; anything that ended only the cast has sent its own terminal
                    // frame. Neither is owed a `loadAccepted`.
                    val stillOwned = synchronized(serverLock) {
                        // A new cast with no session behind it must not keep the lease
                        // busy: every other phone would be refused until this one hung up.
                        if (outcome == null) ownership.clearCast(connection.token, connection.generation, cast)
                        holdsLease(connection) && ownership.isCurrent(connection.token, connection.generation, cast)
                    }
                    if (outcome == null && adopted !is MainHandoff.Outcome.Refused) return reject("adopt_failed")
                    if (outcome == null || !stillOwned) {
                        FlickLog.i("cast", "loadMedia drop reason=ownership_changed castIdFp=${FlickLog.fp(cast)}")
                        return true
                    }
                    if (adopted is MainHandoff.Outcome.Done && readopted.get()) {
                        FlickLog.i("cast", "loadMedia reattach castIdFp=${FlickLog.fp(cast)} src=${FlickLog.endpoint(url)}")
                        answering = true
                        sendReattached(connection, cast)
                        return true
                    }
                    FlickLog.i("cast", "loadMedia accept castIdFp=${FlickLog.fp(cast)} src=${FlickLog.endpoint(url)} durationMs=$duration startMs=$start extSub=${subtitle != null} extSubLang=${subtitle?.language ?: "none"}")
                    sendResult(outcome)
                } finally {
                    // [sendReattached] owns the release once it is reached; every other way
                    // out — a refusal, a timeout, a lost lease, a readopt that finished
                    // after its deadline — must not leave this socket deaf to listings.
                    if (!answering) releaseListings(connection)
                }
            }
            "play", "pause", "cancelLoad", "stop" -> {
                val cast = castId() ?: return false
                if (!o.exactly(CAST_FIELDS)) return false
                if (!ownership.isCurrent(connection.token, connection.generation, cast)) {
                    val replay = if (type == "stop") onMainResult { commands.replayResult(cast) } else null
                    if (replay is ControlCastResult.Stopped) {
                        connection.emitBeforeClose(resultFrame(replay))
                        return true
                    }
                    stale(cast)
                } else if (type == "stop") {
                    return stopCast(connection, cast)
                } else post(connection, cast, type) {
                    when (type) {
                        "play" -> commands.onPlay(cast)
                        "pause" -> commands.onPause(cast)
                        "cancelLoad" -> if (commands.onCancelLoad(cast)) ownership.clearCast(connection.token, connection.generation, cast)
                        else -> Unit
                    }
                }
            }
            "seek" -> commandWithLong(o, connection, type, "posMs") { cast, value -> commands.onSeek(cast, value) }
            "skip" -> {
                val cast = castId() ?: return false
                val value = o.integer("deltaMs") ?: return false
                if (!o.exactly(SKIP_FIELDS) || value !in setOf(-10_000L, 10_000L)) return false
                if (!ownership.isCurrent(connection.token, connection.generation, cast)) stale(cast) else post(connection, cast, type) { commands.onSkip(cast, value) }
            }
            "setVolume" -> {
                val cast = castId() ?: return false
                val value = o.number("level") ?: return false
                if (!o.exactly(VOLUME_FIELDS) || value !in 0.0..1.0) return false
                if (!ownership.isCurrent(connection.token, connection.generation, cast)) stale(cast) else post(connection, cast, type) { commands.onSetVolume(cast, value.toFloat()) }
            }
            "setRotation" -> {
                val cast = castId() ?: return false
                val rotation = RotationCommandSchema.read(o) ?: return false
                if (!ownership.isCurrent(connection.token, connection.generation, cast)) stale(cast) else post(connection, cast, type) {
                    when (rotation) {
                        is RotationCommand.Explicit -> commands.onSetRotation(cast, rotation.degrees)
                        RotationCommand.Auto -> commands.onSetAutoRotation(cast)
                    }
                }
            }
            "setAudioDelay" -> {
                val cast = castId() ?: return false
                // `integer` refuses a fractional or exponent token outright, so a
                // non-integral delayMs is malformed here rather than rounded.
                val value = o.integer("delayMs") ?: return false
                if (!o.exactly(AUDIO_DELAY_FIELDS) || !AudioDelayPolicy.accepts(value)) return false
                if (!ownership.isCurrent(connection.token, connection.generation, cast)) stale(cast) else post(connection, cast, type) { commands.onSetAudioDelay(cast, value.toInt()) }
            }
            "setAudioTrack" -> {
                val cast = castId() ?: return false
                val index = audioTrackCommandIndex(o) ?: return false
                if (!ownership.isCurrent(connection.token, connection.generation, cast)) stale(cast) else post(connection, cast, type) { commands.onSetAudioTrack(cast, index) }
            }
            else -> return false
        }
        return true
    }

    private fun commandWithLong(o: StrictJsonValue.Obj, connection: Connection, type: String, field: String, action: (String, Long) -> Unit): Boolean {
        val cast = o.string("castId")?.value?.takeIf(::id) ?: return false
        val value = o.integer(field) ?: return false
        if (!o.exactly(setOf("t", "v", "castId", field)) || !ms(value)) return false
        if (!ownership.isCurrent(connection.token, connection.generation, cast)) emit(connection, commandRejected(cast, type, "stale_cast")) else post(connection, cast, type) { action(cast, value) }
        return true
    }

    /**
     * The re-check is not the same check the caller already made: ownership is
     * re-read on the main thread, where the cast can have been superseded between
     * validating the frame on the Ktor worker and running it. A drop here is
     * silent to the phone by design — the command was accepted on the wire — so
     * it is logged, because for the verbs nothing echoes back (rotation, audio
     * delay) this branch is otherwise indistinguishable from a frame the socket
     * never delivered.
     */
    private fun post(connection: Connection, castId: String, command: String, action: () -> Unit) = main.post {
        if (generation == connection.generation && ownership.isCurrent(connection.token, connection.generation, castId)) {
            action()
        } else {
            FlickLog.i("ws", "command drop cmd=$command reason=superseded gen=${connection.generation} castIdFp=${FlickLog.fp(castId)}")
        }
    }

    /**
     * The answer to a reattach: the film never stopped, so the phone is given the two
     * frames a cast start ends with, in that order, and nothing it would have to wait
     * on. One coroutine sends both — two launches are not ordered against each other.
     *
     * The audio-track listing follows in the same coroutine, inside its reattach budget
     * (see [AudioTracksFeed.reattach]): the phone that comes back may be a restarted
     * app holding no listing at all, and only this TV knows what the film carries.
     */
    private fun sendReattached(connection: Connection, castId: String) {
        if (!holdsLease(connection) || !ownership.isCurrent(connection.token, connection.generation, castId)) {
            releaseListings(connection)
            return
        }
        val accepted = resultFrame(ControlCastResult.Accepted(castId))
        val ready = resultFrame(ControlCastResult.Ready(castId, probeLatencyMs = 0L, startupMs = 0L))
        connection.session.launchInCallOrder {
            try {
                if (active?.token !== connection.token || generation != connection.generation) return@launchInCallOrder
                runCatching {
                    connection.emit(accepted)
                    connection.emit(ready)
                }
                // The listing is read only now, after `loadReady` has gone, and in the same
                // step that lets the main thread's listings through again — so it is the
                // CURRENT one, and a newer one can only queue behind it.
                synchronized(audioTracksFeed) {
                    connection.listingsHeld.set(false)
                    if (!holdsLease(connection)) return@synchronized
                    if (!audioTracksFeed.holds(castId)) {
                        FlickLog.i("ws", "audioTracks skip reason=no_listing castIdFp=${FlickLog.fp(castId)}")
                        return@synchronized
                    }
                    val tracks = audioTracksFeed.reattach(castId, connection.generation, SystemClock.elapsedRealtime())
                    if (tracks != null) {
                        FlickLog.i("ws", "audioTracks emit ${audioTracksSummary(tracks)} forced=reattach castIdFp=${FlickLog.fp(castId)}")
                        emitInOrder(connection, json(audioTracksFrameFields(castId, tracks)))
                    } else {
                        FlickLog.i("ws", "audioTracks skip reason=reattach_unchanged castIdFp=${FlickLog.fp(castId)}")
                    }
                }
            } finally {
                releaseListings(connection)
            }
        }
    }

    /** Lets listings reach [connection] again — see [Connection.listingsHeld]. */
    private fun releaseListings(connection: Connection) {
        synchronized(audioTracksFeed) { connection.listingsHeld.set(false) }
    }

    private fun stopCast(connection: Connection, castId: String): Boolean {
        if (!ownership.isCurrent(connection.token, connection.generation, castId)) return false
        if (!onMainBoolean { commands.onStop(castId) }) return false
        // Capture the owning lease before clearing so `stopped` remains correlated
        // even if an idle replacement authenticates immediately afterward.
        connection.emitBeforeClose(resultFrame(ControlCastResult.Stopped(castId)))
        synchronized(serverLock) { ownership.clearCast(connection.token, connection.generation, castId) }
        releaseDirectLink(connection.peer, "cast_stop")
        return true
    }

    private fun releaseDirectLink(peer: String, trigger: String) =
        onPeerQuiet(peer, trigger) { !ownership.isBusy() }

    /**
     * How many casts this TV's own main thread failed to adopt in time. Counted rather
     * than only logged because it is the one reject in `loadMedia` that indicts this
     * device, and a rate is what separates a one-off from a TV that is wedged.
     */
    private val mainThreadStalls = AtomicLong(0L)

    private fun holdsLease(connection: Connection) =
        active?.token === connection.token && active?.generation == connection.generation && generation == connection.generation

    /**
     * A `loadMedia` adoption on the main thread, waited for by a worker that holds no
     * lock — see [MainHandoff]. The ownership read it runs under is [post]'s, taken on
     * the main thread for the same reason.
     */
    private fun onMainAdoption(
        connection: Connection,
        castId: String,
        abandonOnTimeout: Boolean,
        block: () -> ControlCastResult?,
    ): MainHandoff.Outcome<ControlCastResult> {
        val handoff = MainHandoff<ControlCastResult>(abandonOnTimeout)
        val owned = { generation == connection.generation && ownership.isCurrent(connection.token, connection.generation, castId) }
        if (Looper.myLooper() == Looper.getMainLooper()) handoff.run(owned, block) else main.post { handoff.run(owned, block) }
        return handoff.await(MAIN_ADOPTION_TIMEOUT_MS)
    }

    /** Ktor calls on a worker; compose/player ownership stays on the main thread. */
    private fun onMainResult(block: () -> ControlCastResult?): ControlCastResult? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val result = AtomicReference<ControlCastResult?>()
        val done = CountDownLatch(1)
        main.post { runCatching { result.set(block()) }.also { done.countDown() } }
        return if (done.await(MAIN_ADOPTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) result.get() else null
    }
    private fun onMainBoolean(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val result = AtomicReference(false)
        val done = CountDownLatch(1)
        main.post { runCatching { result.set(block()) }.also { done.countDown() } }
        return done.await(MAIN_ADOPTION_TIMEOUT_MS, TimeUnit.MILLISECONDS) && result.get()
    }

    private fun DefaultWebSocketServerSession.stateFeed(connection: Connection) = launch {
        val cadence = StateFeedCadence()
        // Each `state` frame restates the whole playback state, so a frame still waiting
        // when a newer one is ready is worth nothing; see [LatestFrameSender].
        val outbox = LatestFrameSender(this) { payload -> if (holdsLease(connection)) connection.emit(payload) }
        try {
            while (isActive && generation == connection.generation) {
                val cast = ownership.currentCast(connection.token, connection.generation)
                if (cast != null && speaksUnprompted(connection.inheritedCast.get())) {
                    val nowMs = SystemClock.elapsedRealtime()
                    val frame = stateProvider()
                    val phase = frame.phase.wire.takeIf { it in PHASES } ?: "buffering"
                    val posMs = frame.posMs.coerceIn(0, MAX_MS)
                    val durationMs = frame.durationMs.coerceIn(0, MAX_MS)
                    val volume = frame.volume.toDouble().coerceIn(0.0, 1.0)
                    if (cadence.onTick(nowMs, cast, posMs, durationMs, frame.playing, phase, volume, connection.lastCommandAtMs.get())) {
                        outbox.offer(json(linkedMapOf("t" to "state", "v" to 2, "castId" to cast, "posMs" to posMs, "durationMs" to durationMs, "playing" to frame.playing, "bufferedMs" to frame.bufferedMs.coerceIn(0, MAX_MS), "phase" to phase, "volume" to volume, "seq" to sequence.incrementAndGet())))
                    }
                } else {
                    cadence.reset()
                }
                delay(STATE_TICK_MS)
            }
        } finally {
            outbox.close()
        }
    }

    /**
     * Whether the coroutine machinery servicing THIS socket stopped being serviced,
     * reported by the beat that finally got a thread back.
     *
     * A read loop parked in `for (frame in incoming)` is suspended and can log nothing
     * about itself, so the beat is a child of the same session scope and runs on the same
     * dispatcher. What it measures is its OWN lateness: a `delay` of
     * [CONTROL_HEARTBEAT_MS] that took materially longer to come back is a dispatcher
     * that had no thread for this session, and a channel resume for the read loop would
     * have been starved alongside it. That is the one thing a command's own timestamps
     * cannot say — they show when a frame was handled, never whether anything could have
     * handled it sooner.
     *
     * Silent while healthy, which is what lets it ship. Beating unconditionally would be
     * one line every [CONTROL_HEARTBEAT_MS] for the length of a film — thousands per cast
     * into logcat, and a 200-entry on-screen ring that evicts the bind, pairing and load
     * lines of the very session whoever opened it came to read. The information was only
     * ever in the beats that came late; the ones on time say nothing a reader did not
     * already assume.
     *
     * Deliberately NOT gated on how long since a frame ARRIVED. A control link carries
     * nothing at all while a film simply plays — the phone sends on user action, and its
     * pings are WebSocket control frames this loop never sees as text — so a quiet link
     * and a broken one look identical from here. Lateness is the honest signal because it
     * is measured against something this coroutine asked for itself.
     */
    private fun DefaultWebSocketServerSession.heartbeat(
        connection: Connection,
        lastRxMs: AtomicLong,
        lastTxMs: AtomicLong,
    ) = launch {
        while (isActive && generation == connection.generation) {
            val askedAtMs = SystemClock.elapsedRealtime()
            delay(CONTROL_HEARTBEAT_MS)
            if (ownership.currentCast(connection.token, connection.generation) == null) continue
            val now = SystemClock.elapsedRealtime()
            val lateByMs = now - askedAtMs - CONTROL_HEARTBEAT_MS
            if (!heartbeatStalled(lateByMs)) continue
            // Info and not verbose: [FlickLog.v] reaches logcat only under
            // BuildConfig.DEBUG, and a stall is reproduced on release builds. A line that
            // exists only in the build nobody hits the bug on is not instrumentation.
            FlickLog.i(
                "ws",
                "alive late byMs=$lateByMs sinceRxMs=${now - lastRxMs.get()} " +
                    "sinceTxMs=${now - lastTxMs.get()} gen=${connection.generation} atMs=$now",
            )
        }
    }

    private fun rejectMalformed(connection: Connection, type: String?, castId: String?) {
        if (ascii(type, 32) && id(castId)) emit(connection, commandRejected(castId!!, type!!, "malformed"))
        // The command's NAME, and nothing else taken off the frame. Refusing one closes the whole
        // control socket, so without this the log records that a cast was dropped and never which
        // command dropped it — which is the only question worth asking when a viewer reports the
        // connection failing.
        connection.session.launch { connection.session.closePolicy("postauth_malformed t=${controlCommandLabel(type)}") }
    }
    private fun emit(connection: Connection, payload: String) {
        if (active?.token !== connection.token || active?.generation != connection.generation || generation != connection.generation) return
        connection.session.launch { if (active?.token === connection.token && generation == connection.generation) connection.emit(payload) }
    }

    /**
     * [emit], but queued on the socket's fair send lock before this call returns, so
     * two frames sent this way leave in the order they were called. [emit]'s launch is
     * dispatched, and two dispatched launches race for the lock.
     */
    private fun emitInOrder(connection: Connection, payload: String) {
        if (!holdsLease(connection)) return
        connection.session.launchInCallOrder {
            if (holdsLease(connection)) runCatching { connection.emit(payload) }
        }
    }
    private fun notifyControlLost(lostGeneration: Long, reason: ControlLossReason, keyId: String?) {
        IncidentJournal.record("control_lost", "gen" to lostGeneration, "reason" to reason)
        main.post { commands.onControlLost(lostGeneration, reason, keyId) }
    }
    /**
     * The wire bytes are unchanged and stay generic; [reason] never leaves the
     * device. Five distinct pre-auth exits used to funnel through one argument-less
     * close, so an active rejection was indistinguishable from nothing listening.
     */
    private suspend fun DefaultWebSocketServerSession.closePolicy(reason: String) {
        FlickLog.w("ws", "close policy reason=$reason")
        runCatching { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "policy")) }
    }
    private suspend fun DefaultWebSocketServerSession.closeUnsupported() { runCatching { close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "unsupported")) } }
    private suspend fun DefaultWebSocketServerSession.closeTooBig() { runCatching { close(CloseReason(CloseReason.Codes.TOO_BIG, "size")) } }

    private fun paired(a: Auth, host: String, port: Int) = json(
        pairedFrameFields(
            key = a.record.key,
            keyId = a.record.keyId,
            tv = a.tv,
            tvId = pairing.tvId,
            peerIp = a.peerIp,
            serverHost = host,
            serverPort = port,
            capabilities = CAP,
        ),
    )
    private fun challenge(a: Auth, host: String, port: Int) = json(baseMap("resumeChallenge", a, host, port))
    private fun resumed(a: Auth, host: String, port: Int) = json(baseMap("resumed", a, host, port) + ("proof" to hmac(a, "server", host, port)))
    private fun baseMap(t: String, a: Auth, host: String, port: Int): LinkedHashMap<String, Any?> = linkedMapOf("t" to t, "v" to 2, "tv" to a.tv, "tvId" to pairing.tvId, "keyId" to a.record.keyId, "clientNonce" to a.clientNonce, "serverNonce" to a.serverNonce, "peerIp" to a.peerIp, "serverHost" to host, "serverPort" to port, "cap" to CAP)
    private fun hmac(a: Auth, role: String, host: String, port: Int): String {
        val key = android.util.Base64.decode(a.record.key, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        val values = listOf("Flick-Control-Resume-V2", role, "2", pairing.tvId, a.record.keyId, a.clientNonce, a.serverNonce, a.peerIp, host, port.toString(), a.tv, CAP.joinToString(","))
        val bytes = values.fold(ByteArray(0)) { prior, value -> prior + ByteBuffer.allocate(4).putInt(value.toByteArray(Charsets.UTF_8).size).array() + value.toByteArray(Charsets.UTF_8) }
        return android.util.Base64.encodeToString(mac.doFinal(bytes), android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
    }
    private fun resultFrame(result: ControlCastResult): String = when (result) {
        is ControlCastResult.Accepted -> json(linkedMapOf("t" to "loadAccepted", "v" to 2, "castId" to result.castId))
        is ControlCastResult.Ready -> json(linkedMapOf("t" to "loadReady", "v" to 2, "castId" to result.castId, "probeLatencyMs" to result.probeLatencyMs.coerceIn(0, 60_000), "startupMs" to result.startupMs.coerceIn(0, 60_000)))
        is ControlCastResult.Failed -> json(linkedMapOf<String, Any?>("t" to if (result.beforeReady) "loadFailed" else "error", "v" to 2, "castId" to result.castId, "code" to result.code.wire, "retryable" to result.retryable).apply { result.httpStatus?.takeIf { it in 100..599 }?.let { put("httpStatus", it) } })
        is ControlCastResult.Stopped -> json(stoppedFrameFields(result.castId))
    }
    private fun commandRejected(cast: String, command: String, code: String) = json(linkedMapOf("t" to "commandRejected", "v" to 2, "castId" to cast, "command" to command, "code" to code))
    private fun deniedFrame(reason: String) = json(deniedFrameFields(reason))
    // Android's org.json does NOT wrap a java.util.List into a JSONArray: put()
    // stores it raw and JSONStringer then emits it via toString() as a quoted
    // string, so `cap` would ship as "[a, b]" and fail the sender's array schema.
    private fun json(values: Map<String, Any?>): String = controlFrameJson(values)

    private fun ascii(value: String?, max: Int) = value != null && value.length <= max && value.all { it.code in 0x20..0x7e }
    private fun id(value: String?) = value?.matches(ID) == true
    private fun proof(value: String?) = value?.matches(PROOF) == true
    private fun code(value: String?) = value?.matches(CODE) == true
    private fun label(value: String?, max: Int) = value != null && value.codePointCount(0, value.length) <= max && normalizeLabel(value, max) == value && value.isNotBlank()
    private fun ms(value: Long) = value in 0..MAX_MS
    private fun url(value: String?, peer: String) = value != null && value.all { it.code <= 0x7f } && MediaUrlValidator.isValid(value, peer)
    private fun subtitleUrl(value: String?, peer: String) = value != null && value.all { it.code <= 0x7f } && MediaUrlValidator.isValidSubtitle(value, peer)
    private fun constant(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    private fun randomId() = android.util.Base64.encodeToString(ByteArray(16).also(SecureRandom()::nextBytes), android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)

    companion object {
        private const val MAX_MS = 604_800_000L
        private const val MAX_PREAUTH_CONNECTIONS = 4

        /**
         * Pre-auth sockets ONE remote address may hold at once.
         *
         * An honest phone opens exactly one: `ControlClient` closes the prior
         * session before it dials. Two is that one plus an overlapping retry from
         * the same phone — a reconnect arriving while the previous socket is still
         * inside its six-second authentication window — and no honest sender has a
         * third. Half of [MAX_PREAUTH_CONNECTIONS] is also the point of the number:
         * whatever one host is doing, two permits remain for everyone else.
         */
        private const val MAX_PREAUTH_CONNECTIONS_PER_PEER = 2
        private const val MAX_PREAUTH_FRAMES = 3
        private const val AUTH_TIMEOUT_MS = 6_000L
        // A socket accepted between listen() and the binding being published waits
        // rather than being rejected; it can never outlive the auth deadline.
        private const val BIND_PUBLISH_TIMEOUT_MS = 2_000L
        // A connect to this TV's own address; anything slower than this is not listening.
        private const val LISTEN_PROBE_TIMEOUT_MS = 1_000
        private val ID = Regex("^[A-Za-z0-9_-]{22}$")
        private val PROOF = Regex("^[A-Za-z0-9_-]{43}$")
        private val CODE = Regex("^[0-9]{4}$")
        private val CAP = listOf("cast-ack", "first-frame-ready", "structured-errors", "resume-hmac", "audio-delay")
        private val PHASES = setOf("buffering", "playing", "paused", "ended")
        /** How often the state feed samples the player; [StateFeedCadence] decides which samples are sent. */
        private const val STATE_TICK_MS = 100L
        private val NEGOTIATE_FIELDS = setOf("t", "v", "minV", "maxV", "clientNonce")
        private val PAIR_FIELDS = setOf("t", "v", "clientNonce", "serverNonce", "code", "device")
        private val RESUME_INIT_FIELDS = setOf("t", "v", "tvId", "keyId", "clientNonce")
        private val RESUME_PROOF_FIELDS = setOf("t", "v", "tvId", "keyId", "clientNonce", "serverNonce", "proof")
        private val PING_FIELDS = setOf("t", "v", "id")
        private val CAST_FIELDS = setOf("t", "v", "castId")
        private val SKIP_FIELDS = setOf("t", "v", "castId", "deltaMs")
        private val VOLUME_FIELDS = setOf("t", "v", "castId", "level")
    }
}

internal const val SUB_URL_FIELD = "subUrl"
internal const val SUB_LABEL_FIELD = "subLabel"
internal const val SUB_LANG_FIELD = "subLang"

/**
 * The `setAudioDelay` field set — exact, like every other command frame. It is
 * declared here rather than beside the other command field sets so the shape the
 * wire accepts can be asserted without a socket.
 */
internal val AUDIO_DELAY_FIELDS = setOf("t", "v", "castId", "delayMs")

/** The `setAudioTrack` field set — exact, like every other command frame. */
internal val AUDIO_TRACK_FIELDS = setOf("t", "v", "castId", "index")

/**
 * The `index` of a well-formed `setAudioTrack`, or null for a malformed frame. A
 * fractional, exponent or string index is refused rather than read, exactly as an
 * out-of-range `setVolume` level is: the phone only ever names an index the TV listed.
 */
internal fun audioTrackCommandIndex(o: StrictJsonValue.Obj): Int? {
    if (!o.exactly(AUDIO_TRACK_FIELDS)) return null
    val value = o.integer("index") ?: return null
    return value.takeIf { it in 0 until MAX_AUDIO_TRACKS }?.toInt()
}

private val LOAD_BASE_FIELDS = setOf("t", "v", "castId", "url", "title", "durationMs", "startMs")
private val LOAD_ALL_FIELDS = LOAD_BASE_FIELDS + setOf(SUB_URL_FIELD, SUB_LABEL_FIELD, SUB_LANG_FIELD)

/**
 * The v2 `loadMedia` field set, optionally extended by the external-subtitle
 * fields. A frame carrying no external subtitle must still be the exact base
 * set, so an un-updated sender is byte-for-byte unaffected. The subtitle fields
 * are only coherent together: a label or a language without a URL names nothing,
 * and a URL without a label would leave the panel with an unnamed row.
 */
internal fun loadFieldsAccepted(keys: Set<String>): Boolean {
    if (!keys.containsAll(LOAD_BASE_FIELDS) || !LOAD_ALL_FIELDS.containsAll(keys)) return false
    val hasUrl = SUB_URL_FIELD in keys
    return hasUrl == (SUB_LABEL_FIELD in keys) && (hasUrl || SUB_LANG_FIELD !in keys)
}

/**
 * BCP-47 as far as a subtitle track needs it: language, optional script,
 * optional region. Extensions and private-use subtags are refused rather than
 * forwarded to Media3 unexamined.
 */
internal fun isSubtitleLanguageTag(value: String?): Boolean =
    value != null && value.length <= 20 && value.matches(LANGUAGE_TAG)

private val LANGUAGE_TAG = Regex("^[A-Za-z]{2,3}(-[A-Za-z]{4})?(-([A-Za-z]{2}|[0-9]{3}))?$")

/**
 * The only thing taken off a control frame that a diagnostic line may carry: the
 * command's NAME, or nothing at all. Never a URL, a token, a label, a subtitle
 * path or any other payload field.
 *
 * Printable ASCII and no longer than any verb this protocol defines, which is the
 * same rule the `commandRejected` wire echo runs under — so what reaches logcat
 * and the on-screen ring cannot carry a newline or a control code however the
 * peer framed it. An over-long or non-printable `t` is reported as absent rather
 * than trimmed to fit; a truncation would still be bytes the peer chose.
 *
 * An EMPTY `t` is admitted by that printable-ASCII rule vacuously, so it does
 * reach here, and it would emit `cmd=` with nothing after it — which reads as a
 * line that got cut off rather than as a frame that named nothing.
 */
internal fun controlCommandLabel(type: String?): String =
    if (type != null && type.isNotEmpty() && type.length <= MAX_COMMAND_NAME && type.all { it.code in 0x20..0x7e }) type else "unnamed"

private const val MAX_COMMAND_NAME = 32

/**
 * Commands one gesture puts on the wire at up to ~25 frames a second, and therefore the
 * ones whose ARRIVAL is not worth a line each.
 *
 * A scrub throttles to one `seek` every 50 ms and a walked audio nudge emits one
 * `setAudioDelay` every 40 ms; a volume drag is not throttled at all. [FlickLog]'s ring
 * holds 200 entries, so a single walked nudge — 92 frames were observed on the verified TV
 * for one gesture — evicts the whole of the cast it was made during, including the load
 * and the first frame a diagnostician opened the buffer to read.
 *
 * The phone reached this conclusion first and stopped logging the same three verbs'
 * handoffs (`logsSendHandoff`). This is the receiving half of it, and the two sets are
 * deliberately identical: a verb whose send is too frequent to log is too frequent to log
 * on arrival, and a reader correlating the two logs should not have to know which end
 * dropped what.
 */
private val RateDrivenCommands = setOf("seek", "setVolume", "setAudioDelay", "ping")

/** Whether a frame of [command] is rare enough that its arrival is worth a line. */
internal fun logsFrameArrival(command: String): Boolean = command !in RateDrivenCommands

/**
 * Whether handling [command] is worth a line, having taken [tookMs].
 *
 * Dropping the completion line wholesale for the rate-driven verbs would throw away the
 * very thing the pair was written for — a frame that arrived on time and took thirty
 * seconds to HANDLE. So their completion is still logged; only once it has provably grown
 * past [CONTROL_SLOW_FRAME_MS], rather than for every frame that kept up.
 */
internal fun logsFrameCompletion(command: String, tookMs: Long): Boolean =
    logsFrameArrival(command) || tookMs >= CONTROL_SLOW_FRAME_MS

/**
 * How long handling a rate-driven frame may take before it is worth saying so.
 *
 * Mirrors the phone's `CONTROL_SLOW_SEND_MS` and for its reason: those verbs produce a
 * frame every 40-50 ms, so anything handled inside that interval is keeping up by
 * definition, and a threshold near it would fire on a single GC pause and bury the ring
 * exactly as a per-frame line would. Five of those intervals is a queue that has provably
 * grown rather than one that wobbled, and it stays two orders of magnitude below the tens
 * of seconds a stalled peer costs, so nothing this exists to catch can hide under it.
 */
internal const val CONTROL_SLOW_FRAME_MS = 250L

/**
 * How often a control socket carrying a live cast checks that it is still being
 * serviced. Declared at file scope rather than in the companion so the resolution
 * it has to meet can be asserted without binding a Ktor engine.
 */
internal const val CONTROL_HEARTBEAT_MS = 3_000L

/**
 * Whether a beat that came back [lateByMs] later than it asked to is evidence of a
 * stall rather than of an ordinary busy moment.
 *
 * A whole missed interval is the threshold, and it is chosen to be unarguable. A TV
 * decoding 4K reschedules a timer tens of milliseconds late constantly, and a beat that
 * cried about that would be the unconditional beat again wearing a condition. Losing a
 * full [CONTROL_HEARTBEAT_MS] is not jitter — nothing else on this dispatcher runs long
 * enough to cause it — and it is still a fifth of the sender's 15 s ping tolerance, so a
 * gap that would go on to cost a cast is named several beats before the phone gives up.
 */
internal fun heartbeatStalled(lateByMs: Long): Boolean = lateByMs >= CONTROL_HEARTBEAT_MS

/**
 * Whether a beat every [heartbeatMs] can tell a real stall of [stallMs] from a
 * beat that was merely late.
 *
 * One missing beat is scheduling noise on a TV already decoding 4K, so a stall has
 * to read as a RUN of them; three missing beats is the shortest run that is not
 * arguable, which puts the ceiling at a quarter of the shortest stall worth
 * naming. That stall is the sender's 15 s ping interval: a gap the ping outlives
 * never costs a cast, and one it does not is the whole reason the line exists.
 */
internal fun heartbeatResolvesStall(heartbeatMs: Long, stallMs: Long): Boolean =
    heartbeatMs > 0 && heartbeatMs * 4 <= stallMs

/**
 * Starts [block] undispatched, so whatever lock it takes first is queued for before this
 * returns. Two plain launches on a session are not ordered against each other: its
 * dispatcher is a thread pool, and the later one can reach the lock first.
 */
internal fun CoroutineScope.launchInCallOrder(block: suspend CoroutineScope.() -> Unit): Job =
    launch(start = CoroutineStart.UNDISPATCHED, block = block)

/**
 * Runs [close] once every frame already queued on [emitLock] has been handed to the socket,
 * so a terminal frame sent just before a revoke reaches the phone ahead of the close. [Mutex]
 * is fair: frames queued after this wait behind it. [close] must not take [emitLock] itself,
 * which is not reentrant.
 */
internal fun CoroutineScope.launchBehindEmits(emitLock: Mutex, close: suspend () -> Unit): Job =
    launchInCallOrder { emitLock.withLock { close() } }

/**
 * Completes once [close] has been handed over and [sessionEnded], so a stop that waits for it
 * (bounded by [CLOSE_HANDOFF_MS]) does not cut off a close still in the engine's buffers.
 * Its own job, never a child of the session: the session could not complete while it waited.
 */
internal fun closeAnswered(close: Job, sessionEnded: Job): Job =
    CoroutineScope(Dispatchers.Unconfined).launch {
        close.join()
        sessionEnded.join()
    }

/**
 * Whether forgetting [forgottenKeyId] must end the live control session.
 *
 * Only ever the phone being forgotten. Forgetting phone B while phone A holds the
 * lease — casting or idle — must leave A's socket exactly as it was, so a forget
 * aimed at one phone can never interrupt another's film. A null [activeKeyId]
 * means no phone holds the lease at all and there is nothing to end.
 */
internal fun forgetRevokesActiveConnection(forgottenKeyId: String, activeKeyId: String?): Boolean =
    activeKeyId != null && activeKeyId == forgottenKeyId

/**
 * Whether a forget must invalidate an outstanding resume handshake that claimed
 * [challengeKeyId]. [forgottenKeyId] is null for a forget-all, which invalidates
 * every one of them.
 *
 * A resume handshake caches the credential it reads at `resumeInit` and proves
 * against that copy, so "the record is gone" is not by itself a refusal — this is.
 * It is still only ever the phone being forgotten: another phone's half-finished
 * handshake is not a session to end, and dropping it would make forgetting phone B
 * cost phone A a reconnection for nothing.
 */
internal fun forgetInvalidatesResumeChallenge(challengeKeyId: String, forgottenKeyId: String?): Boolean =
    forgottenKeyId == null || forgottenKeyId == challengeKeyId

/**
 * The phone a cast surface names, as ONE value: the label it draws, and the key id
 * of the record that label came from.
 *
 * They are a single immutable value rather than two fields because they are written
 * from a Ktor worker when the lease installs and read-modified from the main thread
 * when a phone is renamed. Two independent writes can interleave into one phone's
 * key id beside another phone's name, which is a live cast labelled with the name of
 * a device that is not driving it.
 */
data class ControlPeer(val keyId: String, val label: String)

/**
 * What [ControlServer.controlPeer] must hold once [renamedKeyId] has taken [label]
 * — [current] unchanged when the rename names some other phone, or none at all.
 *
 * The identity compared is the KEY ID and never the label. The label is the value
 * being replaced, so it is stale here by definition, and two phones may honestly
 * carry the same one: matching on it would put the new name on whichever of them
 * held the lease. A null [current] is a TV nothing has connected to since it
 * started, which no rename can be about.
 *
 * An unchanged name returns a value equal to [current], so the flow conflates it and
 * no surface redraws.
 */
internal fun leaseholderAfterRename(current: ControlPeer?, renamedKeyId: String, label: String): ControlPeer? =
    if (current?.keyId == renamedKeyId) ControlPeer(renamedKeyId, label) else current

/** What a completed authentication is allowed to do with the control lease. */
internal enum class LeaseAdmission {
    FORGOTTEN,
    BUSY,
    INSTALL,

    /** The lease AND its running cast move to the new socket of the phone that holds them. */
    TAKEOVER,
}

/**
 * Whether a phone that has just authenticated may take the lease.
 *
 * [resumeRevoked] outranks [busy] deliberately. Both refuse, but `busy` is an
 * invitation to try again in a moment and a forgotten phone must never be given
 * one — its next attempt has to start at `resumeInit` and be denied by the
 * missing record, not queue behind a cast.
 *
 * [sameController] — the new socket proved the key id the current controller
 * proved — turns `busy` into a takeover. A phone whose own Wi-Fi blipped re-dials
 * at once, while this TV still holds the old socket half-open and would otherwise
 * refuse that phone its own film until TCP gave up on it, minutes later. Only
 * that key can do it: any other phone is still refused.
 */
internal fun leaseAdmission(resumeRevoked: Boolean, busy: Boolean, sameController: Boolean = false): LeaseAdmission = when {
    resumeRevoked -> LeaseAdmission.FORGOTTEN
    busy && sameController -> LeaseAdmission.TAKEOVER
    busy -> LeaseAdmission.BUSY
    else -> LeaseAdmission.INSTALL
}

/**
 * Whether this lease may put a frame on the wire that the phone did not ask for.
 *
 * A socket that took a running cast over stays silent until the phone's first
 * `loadMedia` spends [inheritedCast]. Every phone reads the frame after `resumed`
 * as its busy disposition, and anything there other than `busy` fails the
 * handshake as a protocol error — on an older phone, one that marks a working
 * pairing for repair. A terminal result is still sent: holding it back would
 * leave the phone reattaching to a cast this TV has already ended.
 */
internal fun speaksUnprompted(inheritedCast: String?): Boolean = inheritedCast == null

// The complete `denied` reason vocabulary. Only "code" and "expired" are derived
// from what the user typed, so the frame stays non-enumerating: it is not an
// oracle for guessing a key id, a device, or whether a TV has ever been paired.
internal const val DENIED_CODE = "code"
internal const val DENIED_EXPIRED = "expired"
internal const val DENIED_SURFACE = "surface"
internal const val DENIED_LOCKED = "locked"
internal const val DENIED_BUSY = "busy"
internal const val DENIED_STORAGE = "storage"
internal const val DENIED_PROOF = "proof"
internal const val DENIED_UNKNOWN = "unknown"

internal val DENIED_REASONS = setOf(
    DENIED_CODE, DENIED_EXPIRED, DENIED_SURFACE, DENIED_LOCKED,
    DENIED_BUSY, DENIED_STORAGE, DENIED_PROOF, DENIED_UNKNOWN,
)

/** A null result is the ownership busy short-circuit, which never reaches PairingManager. */
internal fun deniedReasonFor(result: PairAttemptResult?): String = when (result) {
    null -> DENIED_BUSY
    is PairAttemptResult.InvalidCode -> DENIED_CODE
    is PairAttemptResult.Expired -> DENIED_EXPIRED
    is PairAttemptResult.SurfaceClosed -> DENIED_SURFACE
    is PairAttemptResult.LockedOut -> DENIED_LOCKED
    is PairAttemptResult.PersistenceFailed -> DENIED_STORAGE
    // Neither is a denial: both are outcomes no caller may reach this function with,
    // and `unknown` is what a mistake here says on the wire rather than a guess.
    is PairAttemptResult.Success -> DENIED_UNKNOWN
    is PairAttemptResult.NeedsConfirmation -> DENIED_UNKNOWN
}

/** Whether a `pair` frame's outcome may outlive the six-second authentication window. */
internal enum class PairOutcomePhase {
    /** Answered on the spot, in the bytes and at the moment it always was. */
    REFUSED,

    /** The user-decision window opens. Reachable only with a proven code. */
    CONFIRM,
}

/**
 * The gate between the two phases, and the reason a wrong code cannot use the prompt
 * as an oracle: exactly one outcome opens the long window, and
 * [PairingManager.attemptPair] produces it only after `constantTimeEquals` succeeds.
 * Everything else — a wrong code, an expired one, a closed or sealed surface, a
 * lockout, a busy TV, a failed write — is refused inside the deadline.
 *
 * Pulled out as its own rule because it is the security claim of the whole change,
 * and a claim that lives only in the shape of a `when` is a claim nothing tests.
 */
internal fun pairOutcomePhase(result: PairAttemptResult?): PairOutcomePhase =
    if (result is PairAttemptResult.NeedsConfirmation) PairOutcomePhase.CONFIRM else PairOutcomePhase.REFUSED

/**
 * The `denied` reason for a confirmation that did not end in an allow.
 *
 * The v2 vocabulary is frozen and **none of the eight honestly names "someone at the
 * television declined"**, so this picks the least misleading rather than inventing a
 * ninth:
 *
 * - Expiry is `expired`. The phone's copy — "that code expired, a new one is on the
 *   TV" — is true in every part: the window ran out, the code was consumed proving
 *   itself, and a fresh one is on screen by the time the frame lands.
 * - An explicit deny and a withdrawn prompt are both `surface`, which is the only
 *   name that says something true about the receiver without asserting a cause that
 *   did not happen: this TV's pairing surface did not authorize you. `code` was
 *   rejected because it tells the user their digits were wrong and to retype them,
 *   when they were right; `unknown` was rejected because it maps to "start again,
 *   this pairing could not be completed", which is the phrasing that costs a stored
 *   pairing its trust on the resume path.
 *
 * A deny is therefore distinguishable on the wire from a wrong code. That is
 * deliberate and costs nothing: reaching a human takes seconds and a wrong code is
 * refused in milliseconds, so the timing already says it far louder than any reason
 * string could, and what it reveals — that a single-use code which has now been
 * consumed was correct — is worth nothing to whoever learns it.
 */
internal fun deniedReasonForConfirmation(outcome: PairConfirmationOutcome): String = when (outcome) {
    PairConfirmationOutcome.EXPIRED -> DENIED_EXPIRED
    PairConfirmationOutcome.DENIED, PairConfirmationOutcome.WITHDRAWN -> DENIED_SURFACE
    // Not a denial at all; the caller checks for it first. Saying `unknown` here
    // keeps a defect from being reported as a plausible cause.
    PairConfirmationOutcome.ALLOWED -> DENIED_UNKNOWN
}

internal fun deniedFrameFields(reason: String): LinkedHashMap<String, Any?> = linkedMapOf(
    "t" to "denied",
    "v" to 2,
    "reason" to if (reason in DENIED_REASONS) reason else DENIED_UNKNOWN,
)

/**
 * The peer identity fed to the private-IPv4 gate, to per-host pairing throttling
 * and to field 8 of the resume HMAC transcript.
 *
 * `remoteHost` resolves `InetSocketAddress.getHostName()` — a blocking
 * reverse-DNS (PTR) query on the LAN, which returns a HOSTNAME on any router
 * running dnsmasq (most consumer/ISP routers answer PTR for DHCP clients).
 * `remoteAddress` uses `getHostString()` and is the only non-resolving,
 * non-header-derived peer identity available. `local` is used rather than
 * `origin` because `origin` is overridable by a Forwarded/XForwardedHeaders
 * plugin, while `local` is always the CIO connection point derived from the
 * accepted socket. The sender validates `peerIp` as an IPv4 literal, so this must
 * never be a name. When the socket address is null Ktor returns the literal
 * "unknown", which correctly fails the gate — fail-closed is intended.
 */
internal fun peerIdentity(point: RequestConnectionPoint): String =
    point.remoteAddress.removePrefix("::ffff:")

/** `paired` deliberately has no negotiation nonces or proof (control v2 §4). */
internal fun pairedFrameFields(
    key: String,
    keyId: String,
    tv: String,
    tvId: String,
    peerIp: String,
    serverHost: String,
    serverPort: Int,
    capabilities: List<String>,
): LinkedHashMap<String, Any?> = linkedMapOf(
    "t" to "paired",
    "v" to 2,
    "key" to key,
    "keyId" to keyId,
    "tv" to tv,
    "tvId" to tvId,
    "peerIp" to peerIp,
    "serverHost" to serverHost,
    "serverPort" to serverPort,
    "cap" to capabilities,
)

internal fun negotiatedFrameFields(
    clientNonce: String,
    serverNonce: String,
    tvId: String,
    capabilities: List<String>,
): LinkedHashMap<String, Any?> = linkedMapOf(
    "t" to "negotiated",
    "v" to 2,
    "clientNonce" to clientNonce,
    "serverNonce" to serverNonce,
    "tvId" to tvId,
    "cap" to capabilities,
)

/**
 * Converts protocol collections explicitly because Android's JSONObject does not.
 *
 * Nested maps become `JSONObject`s built by `put` in the map's own order rather than
 * through `JSONArray(Collection)`'s reflective wrap: the platform keeps a
 * `JSONObject`'s keys in insertion order, and building each one here is what makes
 * that the order the frame's own [LinkedHashMap] states.
 */
internal fun controlFrameJson(values: Map<String, Any?>): String = controlJsonObject(values).toString()

private fun controlJsonObject(values: Map<*, *>): JSONObject = JSONObject().also { target ->
    values.forEach { (key, value) -> target.put(key as String, controlJsonValue(value)) }
}

private fun controlJsonValue(value: Any?): Any? = when (value) {
    is Map<*, *> -> controlJsonObject(value)
    is Collection<*> -> JSONArray().also { array -> value.forEach { array.put(controlJsonValue(it)) } }
    else -> value
}

internal fun stoppedFrameFields(castId: String): LinkedHashMap<String, Any?> = linkedMapOf(
    "t" to "stopped",
    "v" to 2,
    "castId" to castId,
)

/**
 * The film is playing silent. Four keys and never a fifth: the phone validates
 * this frame against an exact-key allowlist, so a field added here without a
 * coordinated release is a refused frame and a closed control socket.
 *
 * [mime] is always a string — the receiver sends its own unknown literal rather
 * than a null or an absent key, so the phone has one shape to read.
 */
internal fun audioSilentFrameFields(castId: String, mime: String): LinkedHashMap<String, Any?> = linkedMapOf(
    "t" to "audio_silent",
    "v" to 2,
    "castId" to castId,
    "mime" to mime,
)

/** At most this many audio tracks are listed; `setAudioTrack.index` is bounded by it too. */
internal const val MAX_AUDIO_TRACKS = 16
internal const val MAX_AUDIO_TRACK_NAME = 60
private const val MAX_AUDIO_TRACK_LANG = 35
private const val MAX_AUDIO_TRACK_MIME = 64
private const val MAX_AUDIO_TRACK_CHANNELS = 32
internal const val AUDIO_TRACK_LANG_UNDETERMINED = "und"
internal const val AUDIO_TRACK_MIME_UNKNOWN = "unknown"
private val AUDIO_TRACK_LANG = Regex("[A-Za-z0-9-]{1,$MAX_AUDIO_TRACK_LANG}")

/** `lang` on the wire: the tag as Media3 reports it when it has the wire's shape, else `und`. */
internal fun audioTrackWireLang(raw: String?): String =
    raw?.takeIf { AUDIO_TRACK_LANG.matches(it) && !it.equals(AUDIO_TRACK_LANG_UNDETERMINED, ignoreCase = true) }
        ?: AUDIO_TRACK_LANG_UNDETERMINED

/**
 * `name` on the wire: the container title in the canonical label form the phone checks
 * it against, or `""`.
 *
 * Two things [normalizeLabel] alone does not guarantee. A cap that falls just after a
 * collapsed space leaves a trailing one, which the phone's normaliser would strip — so
 * the value would no longer equal its own canonical form and the phone would refuse the
 * frame and close the socket. And a lone surrogate cannot survive UTF-8 encoding, so the
 * phone would read a different string than this TV checked. Both are removed here, and
 * the result is re-checked rather than assumed.
 *
 * Code points this TV's Unicode tables do not assign are dropped too. The phone checks
 * the name against its OWN platform's tables, and a phone on a newer Android may know
 * such a code point as a format character its normaliser strips — the name would fail
 * its canonical check there and cost the socket.
 */
internal fun audioTrackWireName(raw: String?): String {
    if (raw == null) return ""
    val wellFormed = StringBuilder()
    raw.codePoints().forEach { codePoint ->
        val type = Character.getType(codePoint)
        if (type != Character.SURROGATE.toInt() && type != Character.UNASSIGNED.toInt()) wellFormed.appendCodePoint(codePoint)
    }
    val name = normalizeLabel(wellFormed.toString(), MAX_AUDIO_TRACK_NAME).trimEnd()
    return if (normalizeLabel(name, MAX_AUDIO_TRACK_NAME) == name) name else ""
}

/** `mime` on the wire: printable ASCII up to 64 characters, else the `unknown` literal `audio_silent` uses. */
internal fun audioTrackWireMime(raw: String?): String =
    raw?.takeIf { it.length in 1..MAX_AUDIO_TRACK_MIME && it.all { c -> c.code in 0x20..0x7e } } ?: AUDIO_TRACK_MIME_UNKNOWN

/** `ch` on the wire; 0 is unknown, and so is anything a channel count cannot be. */
internal fun audioTrackWireChannels(raw: Int): Int = if (raw in 0..MAX_AUDIO_TRACK_CHANNELS) raw else 0

/**
 * The listing's `tracks` array: the first [MAX_AUDIO_TRACKS] audio tracks, each
 * exactly `index,lang,name,mime,ch,ok,sel` in that order, `index` equal to its position
 * and at most one `sel`. Empty when the film has no audio track, which is never sent.
 */
internal fun audioTrackWireEntries(tracks: List<AudioTrackInfo>): List<LinkedHashMap<String, Any?>> {
    var selectedSeen = false
    return tracks.take(MAX_AUDIO_TRACKS).mapIndexed { position, track ->
        val selected = track.selected && !selectedSeen
        if (selected) selectedSeen = true
        linkedMapOf(
            "index" to position,
            "lang" to audioTrackWireLang(track.language),
            "name" to audioTrackWireName(track.label),
            "mime" to audioTrackWireMime(track.mimeType),
            "ch" to audioTrackWireChannels(track.channelCount),
            "ok" to track.supported,
            "sel" to selected,
        )
    }
}

/**
 * The listing frame. Four keys and never a fifth — the phone validates both levels
 * against exact-key allowlists, and a refused frame closes its control socket.
 */
internal fun audioTracksFrameFields(castId: String, entries: List<Map<String, Any?>>): LinkedHashMap<String, Any?> = linkedMapOf(
    "t" to "audioTracks",
    "v" to 2,
    "castId" to castId,
    "tracks" to entries,
)

/** `n=… sel=… ok=…` for a log line: counts and the selected index only, never a track name. */
internal fun audioTracksSummary(entries: List<Map<String, Any?>>): String {
    val selected = entries.firstOrNull { it["sel"] == true }?.get("index") ?: "none"
    return "n=${entries.size} sel=$selected ok=${entries.count { it["ok"] == true }}"
}

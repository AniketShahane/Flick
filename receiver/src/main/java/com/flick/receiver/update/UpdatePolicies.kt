package com.flick.receiver.update

/**
 * The TV's half of the update handshake (§3), one instance per socket. Pure: the server
 * sends what [onFrame] returns and closes on [Step.Deny] and [Step.Violation].
 *
 * [findKey] answers the pairing key for exactly `(tvId, keyId)`, or null. A denial changes
 * nothing in the pairing store: this class can only read it.
 */
class UpdateHandshake(
    private val tvId: String,
    private val peerIp: String,
    private val serverHost: String,
    private val serverPort: Int,
    private val findKey: (tvId: String, keyId: String) -> String?,
    private val newNonce: () -> String,
) {
    sealed interface Step {
        data class Reply(val frame: String) : Step

        /** Send `updDenied`, then close 1008. */
        data object Deny : Step

        /** Close 1008 without a word: the frame was malformed or out of place. */
        data object Violation : Step

        /** An unknown type (§10); the six-second deadline still bounds the handshake. */
        data object Ignore : Step

        /** Proven. [readyFrame] is the `updReady` to send. */
        data class Authenticated(val keyId: String, val readyFrame: String) : Step
    }

    private class Challenge(val keyId: String, val key: String, val clientNonce: String, val serverNonce: String)

    private var helloSeen = false
    private var challenge: Challenge? = null
    private var finished = false
    private var ignored = 0

    fun onFrame(frame: UpdatePhoneFrame): Step {
        if (finished) return Step.Violation
        return when (frame) {
            is UpdatePhoneFrame.Hello -> hello(frame)
            is UpdatePhoneFrame.Proof -> proof(frame)
            is UpdatePhoneFrame.Unknown -> if (++ignored >= MAX_IGNORED) finish(Step.Violation) else Step.Ignore
            else -> finish(Step.Violation)
        }
    }

    private fun hello(frame: UpdatePhoneFrame.Hello): Step {
        if (helloSeen) return finish(Step.Deny)
        helloSeen = true
        if (frame.tvId != tvId) return finish(Step.Deny)
        val key = findKey(frame.tvId, frame.keyId) ?: return finish(Step.Deny)
        val serverNonce = newNonce()
        challenge = Challenge(frame.keyId, key, frame.clientNonce, serverNonce)
        return Step.Reply(
            UpdateFrames.challenge(tvId, frame.keyId, frame.clientNonce, serverNonce, peerIp, serverHost, serverPort),
        )
    }

    private fun proof(frame: UpdatePhoneFrame.Proof): Step {
        // Consumed before anything is compared: one proof per challenge, whatever was wrong with it.
        val issued = challenge ?: return finish(Step.Deny)
        challenge = null
        if (frame.clientNonce != issued.clientNonce || frame.serverNonce != issued.serverNonce) return finish(Step.Deny)
        val expected = runCatching {
            UpdateAuth.proof(issued.key, "client", tvId, issued.keyId, issued.clientNonce, issued.serverNonce, peerIp, serverHost, serverPort)
        }.getOrNull() ?: return finish(Step.Deny)
        if (!UpdateAuth.constantTimeEquals(expected, frame.proof)) return finish(Step.Deny)
        val server = UpdateAuth.proof(issued.key, "server", tvId, issued.keyId, issued.clientNonce, issued.serverNonce, peerIp, serverHost, serverPort)
        return finish(Step.Authenticated(issued.keyId, UpdateFrames.ready(issued.serverNonce, server)))
    }

    private fun finish(step: Step): Step {
        finished = true
        challenge = null
        return step
    }

    companion object {
        /** §10: the third ignored frame before authentication closes the socket. */
        const val MAX_IGNORED = 3
    }
}

/**
 * What the offer decision reads. Each answer is asked for only when every earlier check has
 * passed: [bringToFront] has a visible side effect, and must not run for an offer already refused.
 */
interface UpdateOfferFacts {
    suspend fun busy(): Boolean
    fun runningVersionCode(): Long
    fun freeCacheBytes(): Long

    /** True when Flick is in front, after asking to come forward if it was not. */
    suspend fun bringToFront(timeoutMs: Long): Boolean
    fun installAllowed(): Boolean
}

object UpdateOfferPolicy {
    const val FRONT_TIMEOUT_MS = 5_000L
    const val STORAGE_HEADROOM_BYTES = 64L * 1024 * 1024

    /** §5, in order; null accepts the offer. */
    suspend fun decide(offer: UpdateOffer, facts: UpdateOfferFacts): UpdateRefusal? = when {
        facts.busy() -> UpdateRefusal.BUSY
        offer.versionCode <= facts.runningVersionCode() -> UpdateRefusal.NOT_NEWER
        offer.size !in 1..UpdateWire.MAX_SIZE -> UpdateRefusal.TOO_LARGE
        facts.freeCacheBytes() < storageNeeded(offer.size) -> UpdateRefusal.STORAGE
        !facts.bringToFront(FRONT_TIMEOUT_MS) -> UpdateRefusal.NOT_OPEN
        !facts.installAllowed() -> UpdateRefusal.INSTALL_BLOCKED
        else -> null
    }

    /** §5.4: the received file and Android's staged copy together, plus headroom; unreachable for a size out of range. */
    fun storageNeeded(size: Long): Long =
        if (size in 1..UpdateWire.MAX_SIZE) 2 * size + STORAGE_HEADROOM_BYTES else Long.MAX_VALUE
}

/** §2: `/update`'s own pre-auth permit pool. */
object UpdateLimits {
    const val MAX_PREAUTH_CONNECTIONS = 2
    const val MAX_PREAUTH_CONNECTIONS_PER_PEER = 1
}

object UpdateCommitPolicy {
    /** §7: asked again immediately before the commit; false abandons the staged session. */
    fun mayCommit(castBusy: Boolean, forgotten: Boolean): Boolean = !castBusy && !forgotten
}

/**
 * Byte accounting for one accepted offer (§6). Times are on one monotonic clock passed in.
 * The caller waits at most [waitBudgetMs] for the next frame and reports a [Verdict.TIMEOUT]
 * when that wait runs out.
 */
class UpdateTransfer(val size: Long, private val startedAtMs: Long) {
    enum class Verdict { MORE, COMPLETE, VIOLATION, TIMEOUT }

    var received: Long = 0L
        private set

    private var lastFrameAtMs = startedAtMs
    private var done = false

    fun onFrame(bytes: Int, nowMs: Long): Verdict {
        if (done) return Verdict.VIOLATION
        if (expired(nowMs)) return finish(Verdict.TIMEOUT)
        if (bytes !in 1..UpdateWire.MAX_FRAME_BYTES) return finish(Verdict.VIOLATION)
        if (bytes > size - received) return finish(Verdict.VIOLATION)
        received += bytes
        lastFrameAtMs = nowMs
        return if (received == size) finish(Verdict.COMPLETE) else Verdict.MORE
    }

    /** How long the next frame may take; zero or less means the transfer has timed out. */
    fun waitBudgetMs(nowMs: Long): Long =
        minOf(startedAtMs + TOTAL_MS, lastFrameAtMs + GAP_MS) - nowMs

    fun expired(nowMs: Long): Boolean = waitBudgetMs(nowMs) < 0

    private fun finish(verdict: Verdict): Verdict {
        done = true
        return verdict
    }

    companion object {
        const val TOTAL_MS = 180_000L
        const val GAP_MS = 15_000L
    }
}

/** What Android read from a received file. [certificateDigests] are lowercase hex SHA-256 of each certificate's encoding. */
data class ArchiveFacts(val packageName: String, val versionCode: Long, val certificateDigests: Set<String>)

/** The running build, as §7 compares against it. */
data class RunningFacts(val packageName: String, val versionCode: Long, val certificateDigests: Set<String>)

/** Reads an APK on disk; null when Android cannot parse it or reports no signing certificates. */
fun interface ApkInspector {
    fun inspect(path: String): ArchiveFacts?
}

object UpdateVerification {
    /**
     * §7, in order; null passes. [inspect] runs only once the hash matched. An empty
     * certificate set on either side never passes.
     */
    fun verify(offer: UpdateOffer, receivedSha256: String, running: RunningFacts, inspect: () -> ArchiveFacts?): UpdateFailure? {
        if (receivedSha256 != offer.sha256) return UpdateFailure.HASH
        val archive = inspect() ?: return UpdateFailure.PARSE
        if (archive.certificateDigests.isEmpty()) return UpdateFailure.PARSE
        if (archive.packageName != running.packageName) return UpdateFailure.PACKAGE
        if (running.certificateDigests.isEmpty() || archive.certificateDigests != running.certificateDigests) {
            return UpdateFailure.SIGNATURE
        }
        if (archive.versionCode != offer.versionCode || archive.versionCode <= running.versionCode) return UpdateFailure.VERSION
        return null
    }
}

/** §8: the offered build and the wall time it was committed at. */
data class InstallMarker(val versionCode: Long, val atWallMs: Long)

object InstallMarkerPolicy {
    const val FRESH_MS = 10L * 60 * 1000

    /** A wall clock that went backwards reads as stale, never as fresh. */
    fun fresh(marker: InstallMarker?, ownVersionCode: Long, nowWallMs: Long): Boolean {
        if (marker == null || marker.versionCode != ownVersionCode) return false
        val age = nowWallMs - marker.atWallMs
        return age in 0 until FRESH_MS
    }
}

/**
 * The §12 journal outcomes. One line ends each offer on the TV's side; after [INSTALLING],
 * Android's first answer adds exactly one more ([CONFIRM] or `failed:install`).
 */
object UpdateOutcome {
    const val INSTALLING = "installing"
    const val CONFIRM = "confirm"

    /** The phone went away, or was forgotten, before the TV reached a verdict. */
    const val DROPPED = "failed:dropped"
    const val VIOLATION = "failed:violation"

    fun refused(reason: UpdateRefusal): String = "refused:${reason.wire}"

    fun failed(reason: UpdateFailure): String = "failed:${reason.wire}"
}

/** Android may answer one commit more than once (confirmation, then the result); only its first answer is journaled. */
class FirstAnswers {
    private val seen = HashSet<Int>()

    /** True the first time for [sessionId]; always true for an unknown (negative) id. */
    fun take(sessionId: Int): Boolean = synchronized(seen) { sessionId < 0 || seen.add(sessionId) }
}

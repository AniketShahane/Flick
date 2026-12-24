package com.flick.receiver.net

/**
 * When an `audioTracks` listing goes on the wire, for the one cast it last heard of.
 *
 * Rules, all per cast and all reset when a listing for a different cast arrives:
 *
 * - A listing equal to the last one emitted is not sent again — the player republishes
 *   its tracks on every reload and rebuild, and nothing about the film changed.
 * - A forced listing is always sent: it answers a `setAudioTrack`, and the phone holds
 *   a pending pick that only a listing resolves, changed or not.
 * - Every reattach answer resends the current listing. A phone that is up to date may
 *   still have lost the last one — a TV-remote pick queued on a socket that had already
 *   died silently — and only this TV knows what the film carries now.
 * - Except for a phone that predates the frame. It closes its socket on any frame it
 *   does not know and redials at once, so its signature is a reattach answered less
 *   than [suspicionWindowMs] after a listing went out on another lease. Once a cast has
 *   seen [suspiciousBudget] such reattaches, every later reattach resends only a
 *   listing that changed since the last emit — at most three drops per cast for that
 *   phone (the ready listing plus two resends) instead of an endless reconnect loop.
 *   An up-to-date phone that happens to match the signature twice loses only the
 *   unchanged resends; a change still reaches it.
 *
 * Emissions are kept per lease (the control socket's generation), because suspicion is
 * about the listing that went out on the PREVIOUS socket, never the one being answered.
 *
 * A listing that could not be delivered (no lease, a takeover socket that has not yet
 * spoken, a reattach whose answer has not yet gone out) is still remembered as the
 * cast's latest, so the reattach answer carries it. Thread-safe: listings arrive on the
 * main thread, reattaches on a socket worker; callers that pair a check of their own
 * with a call here hold this object's monitor across both.
 */
internal class AudioTracksFeed(
    private val suspiciousBudget: Int = SUSPICIOUS_REATTACHES,
    private val suspicionWindowMs: Long = SUSPICION_WINDOW_MS,
) {
    private var castId: String? = null
    private var latest: List<Map<String, Any?>>? = null
    private var lastEmitted: List<Map<String, Any?>>? = null
    private var lastEmitLease: Long? = null
    private var lastEmitAtMs = 0L
    private var suspiciousReattaches = 0

    /**
     * Records [entries] as [castId]'s latest; true when the caller must emit them now on
     * [lease], which is then recorded as that lease's emission at [nowMs].
     */
    @Synchronized
    fun offer(castId: String, entries: List<Map<String, Any?>>, forced: Boolean, deliverable: Boolean, lease: Long, nowMs: Long): Boolean {
        adopt(castId)
        latest = entries
        if (!deliverable) return false
        if (!forced && entries == lastEmitted) return false
        emitted(entries, lease, nowMs)
        return true
    }

    /** Whether a listing for [castId] is remembered at all — a reattach with none has nothing to resend. */
    @Synchronized
    fun holds(castId: String): Boolean = castId == this.castId && latest != null

    /**
     * The listing the reattach answer on [lease] for [castId] carries, at [nowMs] (when
     * the answer goes out), or null for none.
     */
    @Synchronized
    fun reattach(castId: String, lease: Long, nowMs: Long): List<Map<String, Any?>>? {
        if (castId != this.castId) return null
        val current = latest ?: return null
        val restrained = suspiciousReattaches >= suspiciousBudget
        val previous = lastEmitLease
        if (previous != null && previous != lease && nowMs - lastEmitAtMs in 0 until suspicionWindowMs) suspiciousReattaches++
        if (restrained && current == lastEmitted) return null
        emitted(current, lease, nowMs)
        return current
    }

    private fun emitted(entries: List<Map<String, Any?>>, lease: Long, nowMs: Long) {
        lastEmitted = entries
        lastEmitLease = lease
        lastEmitAtMs = nowMs
    }

    private fun adopt(castId: String) {
        if (castId == this.castId) return
        this.castId = castId
        latest = null
        lastEmitted = null
        lastEmitLease = null
        lastEmitAtMs = 0L
        suspiciousReattaches = 0
    }

    companion object {
        const val SUSPICIOUS_REATTACHES = 2
        const val SUSPICION_WINDOW_MS = 8_000L
    }
}

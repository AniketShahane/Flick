package com.flick.receiver.net

/**
 * When an `audioTracks` listing goes on the wire, for the one cast it last heard of.
 *
 * Three rules, all per cast and all reset when a listing for a different cast arrives:
 *
 * - A listing equal to the last one emitted is not sent again — the player republishes
 *   its tracks on every reload and rebuild, and nothing about the film changed.
 * - A forced listing is always sent: it answers a `setAudioTrack`, and the phone holds
 *   a pending pick that only a listing resolves, changed or not.
 * - A reattach resends the current listing at most [reattachBudget] times per cast,
 *   then only when it changed since the last emit. The bound is for a phone that
 *   predates the frame: it closes its socket on any frame it does not know, and an
 *   unconditional resend would turn every reconnect into the next drop.
 *
 * A listing that could not be delivered (no lease, a takeover socket that has not yet
 * spoken) is still remembered as the cast's latest, so the reattach that follows
 * carries it. Thread-safe: listings arrive on the main thread, reattaches on a socket
 * worker.
 */
internal class AudioTracksFeed(private val reattachBudget: Int = REATTACH_RESENDS) {
    private var castId: String? = null
    private var latest: List<Map<String, Any?>>? = null
    private var lastEmitted: List<Map<String, Any?>>? = null
    private var reattachResends = 0

    /** Records [entries] as [castId]'s latest; true when the caller must emit them now. */
    @Synchronized
    fun offer(castId: String, entries: List<Map<String, Any?>>, forced: Boolean, deliverable: Boolean): Boolean {
        adopt(castId)
        latest = entries
        if (!deliverable) return false
        if (!forced && entries == lastEmitted) return false
        lastEmitted = entries
        return true
    }

    /** The listing a reattach answer for [castId] carries, or null for none. */
    @Synchronized
    fun reattach(castId: String): List<Map<String, Any?>>? {
        if (castId != this.castId) return null
        val current = latest ?: return null
        if (reattachResends < reattachBudget) {
            reattachResends++
        } else if (current == lastEmitted) {
            return null
        }
        lastEmitted = current
        return current
    }

    private fun adopt(castId: String) {
        if (castId == this.castId) return
        this.castId = castId
        latest = null
        lastEmitted = null
        reattachResends = 0
    }

    companion object {
        const val REATTACH_RESENDS = 2
    }
}

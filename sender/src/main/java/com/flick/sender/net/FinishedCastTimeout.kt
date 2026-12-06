package com.flick.sender.net

import com.flick.sender.model.PlaybackPhase

/**
 * When a cast whose film has finished is ended for the viewer, so the phone's foreground
 * service and CPU lock and the TV's panel can rest. A film the TV has confirmed ENDED for
 * [TIMEOUT_MS] without a break is over; any other confirmed phase is the viewer replaying
 * or seeking back, and a later ENDED counts afresh.
 *
 * Times are `elapsedRealtime`, which keeps counting while the phone sleeps. Tracks one cast
 * at a time and reports its expiry once; its caller is single-threaded.
 */
internal class FinishedCastTimeout {
    private var castId: String? = null
    private var endedAtMs: Long? = null
    private var expired = false

    /** One TV-confirmed state for the Active [castId]. */
    fun onConfirmed(castId: String, phase: PlaybackPhase, nowMs: Long) {
        if (castId != this.castId) {
            clear()
            this.castId = castId
        }
        if (phase != PlaybackPhase.ENDED) {
            endedAtMs = null
        } else if (endedAtMs == null) {
            endedAtMs = nowMs
        }
    }

    /** When [castId]'s countdown runs out, or null while nothing is counting for it. */
    fun deadlineMs(castId: String): Long? =
        endedAtMs?.takeIf { castId == this.castId && !expired }?.plus(TIMEOUT_MS)

    /**
     * How long [castId]'s film has been ENDED, the first time this is asked at or past its
     * deadline; null before, after, and for any other cast.
     */
    fun takeExpiry(castId: String, nowMs: Long): Long? {
        val dueAtMs = deadlineMs(castId) ?: return null
        if (nowMs < dueAtMs) return null
        expired = true
        return nowMs - (dueAtMs - TIMEOUT_MS)
    }

    fun clear() {
        castId = null
        endedAtMs = null
        expired = false
    }

    companion object {
        const val TIMEOUT_MS = 10L * 60L * 1000L

        /** How soon the timer looks again at a deadline that passed while the cast could not be ended. */
        const val RECHECK_MS = 1_000L
    }
}

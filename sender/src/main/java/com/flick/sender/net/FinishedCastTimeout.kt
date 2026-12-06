package com.flick.sender.net

import com.flick.sender.model.PlaybackPhase

/**
 * When a cast whose film has finished is ended for the viewer: once the TV has confirmed
 * ENDED for [TIMEOUT_MS] in an unbroken run. Any other confirmed phase, or a silence longer
 * than [GAP_MS], starts the count afresh.
 *
 * Times are `elapsedRealtime`. Tracks one cast at a time and reports its expiry once; its
 * caller is single-threaded.
 */
internal class FinishedCastTimeout {
    private var castId: String? = null
    private var endedSinceMs: Long? = null
    private var lastEndedAtMs = 0L
    private var expired = false

    /** One TV-confirmed state for the Active [castId]. */
    fun onConfirmed(castId: String, phase: PlaybackPhase, nowMs: Long) {
        if (castId != this.castId) {
            clear()
            this.castId = castId
        }
        if (phase != PlaybackPhase.ENDED) {
            endedSinceMs = null
            return
        }
        if (endedSinceMs == null || nowMs - lastEndedAtMs > GAP_MS) endedSinceMs = nowMs
        lastEndedAtMs = nowMs
    }

    /**
     * How long [castId]'s film has sat ended in this run, the first time this is asked with
     * the run at least [TIMEOUT_MS] long and its latest ENDED no older than [GAP_MS]; null
     * otherwise, and then nothing is used up.
     */
    fun takeExpiry(castId: String, nowMs: Long): Long? {
        if (castId != this.castId || expired) return null
        val sinceMs = endedSinceMs ?: return null
        if (nowMs - sinceMs < TIMEOUT_MS || nowMs - lastEndedAtMs > GAP_MS) return null
        expired = true
        return nowMs - sinceMs
    }

    fun clear() {
        castId = null
        endedSinceMs = null
        lastEndedAtMs = 0L
        expired = false
    }

    companion object {
        const val TIMEOUT_MS = 10L * 60L * 1000L

        /**
         * The TV repeats ENDED about once a second, and once every
         * [RestPolicy.TV_RESTING_INTERVAL_MS] after a minute of it, so a longer silence is an
         * outage during which the film may have been replayed.
         */
        const val GAP_MS = 30_000L
    }
}

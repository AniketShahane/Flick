package com.flick.receiver.session

import com.flick.receiver.net.ControlCastResult
import com.flick.receiver.net.ControlLossReason
import com.flick.receiver.player.PlaybackPhase

/**
 * A playing cast whose control socket died, held for the phone that owned it.
 *
 * [keyId] is null only when the loss could not name that phone, and then nothing can
 * re-adopt it: the hold just runs out into today's face.
 */
internal data class OrphanedCast(
    val keyId: String?,
    val castId: String,
    val url: String,
    val deadlineElapsedMs: Long,
)

/**
 * When a cast outlives the control socket it was started on, and who may pick it up.
 *
 * Pure, because the cases that decide it — the other phone, the same phone with a
 * different film, a frame one millisecond late — are the ones a TV on a real network
 * cannot be asked to reproduce.
 */
internal object CastReattachPolicy {
    /**
     * How long a film waits for its phone. A blip is over in seconds, but the outages
     * that cost viewers the film were the ones that are not: a phone carried out of
     * range, a router that takes a minute to come back. The film is frozen on its last
     * frame by then, and holding it is what lets it carry on from that frame by itself.
     * Above the phone's own reattach window, so its last attempt still lands inside
     * this one; the player's own retry budget ends a film that cannot be fetched at
     * about the same point.
     */
    const val ORPHAN_GRACE_MS = 600_000L

    /**
     * How soon a film that was still showing picture when its hold ran out is looked at
     * again. Media that keeps arriving with the control link down is a film nobody can
     * drive from a phone, not a film that stopped, and ending it would take the picture
     * off a screen someone is watching.
     */
    const val PLAYING_RECHECK_MS = 30_000L

    /**
     * How long the phone a film is held for has, once it holds a control lease again,
     * to pick the film back up. A reattach sends its load within a second or two of
     * connecting; a phone that connects and says nothing about the film has dropped it
     * — the viewer stopped it there while the link was down, or its app restarted —
     * and nothing it can still send would reach the held cast.
     */
    const val RETURNED_GRACE_MS = 15_000L

    /**
     * Only a socket that simply stopped answering, under a film that had started, on a
     * TV still in front. Everything this TV does on purpose — a stop, a Forget, its own
     * server going down, another cast — keeps the teardown it always had, and so does a
     * loss before the first frame: there is nothing playing to keep.
     */
    fun entersGrace(reason: ControlLossReason, active: Boolean, foreground: Boolean): Boolean =
        reason == ControlLossReason.DROPPED && active && foreground

    /**
     * The same phone, the same cast and the same bytes, inside the window. The URL is
     * part of it because a phone whose own address moved is serving from somewhere
     * else, and the running player could never reach it again.
     */
    fun readopts(orphan: OrphanedCast?, keyId: String, castId: String, url: String, nowElapsedMs: Long): Boolean =
        orphan != null &&
            orphan.keyId != null &&
            orphan.keyId == keyId &&
            orphan.castId == castId &&
            orphan.url == url &&
            nowElapsedMs < orphan.deadlineElapsedMs

    /** Whether a hold that has run out is extended — see [PLAYING_RECHECK_MS]. */
    fun outlastsHold(phase: PlaybackPhase): Boolean = phase == PlaybackPhase.Playing

    /**
     * Whether a `loadMedia` naming a cast this TV already failed starts the film again
     * instead of being answered with that failure.
     *
     * The retained failure exists for a retransmit on the socket that was told about it.
     * A load for the same cast on a LATER lease can only be the phone reattaching to a
     * film it never heard had failed — the failure had no socket to travel on — and
     * what failed it was the link that has just come back. A failure the film itself
     * earned is not retryable and is still the answer.
     */
    fun restartsAfterFailure(retained: ControlCastResult, failedLease: Long?, askingLease: Long): Boolean =
        retained is ControlCastResult.Failed && retained.retryable && failedLease != askingLease

    /**
     * The other route back: the phone's new socket took the lease over before the old
     * one was ever seen to die, so nothing was orphaned and the lease has already moved.
     * Only a film that is actually playing is answered as kept; one still starting gets
     * its `loadReady` from its own first frame.
     */
    fun continues(liveCastId: String?, liveUrl: String?, active: Boolean, castId: String, url: String): Boolean =
        active && liveCastId == castId && liveUrl == url
}

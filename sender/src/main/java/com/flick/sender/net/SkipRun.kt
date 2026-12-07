package com.flick.sender.net

import kotlin.math.abs

/**
 * What one run of ±10s taps owes the wire, apart from the quiet window that ends it
 * ([SkipBurstTimer]).
 *
 * A run that opens with a FORWARD tap sends that tap's seek at once (the leading edge),
 * because +10 s lands inside the TV's forward buffer — always at least 14 s ahead — so it
 * costs no refill and the quiet window was most of what the viewer waited for. Taps that
 * follow still coalesce into one trailing seek when the window ends, sent only if they
 * moved the head off the leading target. A run that opens with a BACK tap waits the
 * window out exactly as before: the back buffer is a few seconds at most, so a −10 s seek
 * refills, and sending one per tap would pay that refill once per tap. A forward run that
 * opens within [SeekPolicy.LEADING_SEEK_SPACING_MS] of another seek waits too, so the TV
 * never reads the pair as a drag.
 *
 * Plain state with no clock and no `org.json`, so the decisions are testable on the JVM;
 * [PlaybackSession] owns the wire and the head. Seeks are absolute and idempotent, so a
 * trailing seek overtaking a leading one still in flight cannot corrupt the position.
 */
internal class SkipRun {

    /** The target the leading seek put on the wire, or null when this run sent none. */
    var leadingTargetMs: Long? = null
        private set

    /** Whether the TV has reported the leading seek's landing. */
    var leadingLanded: Boolean = false
        private set

    /**
     * One tap moved the head to [targetMs]. [opensRun] is true when no run was
     * accumulating. Returns the position to seek to now, or null to wait for the window.
     *
     * A tap under a drag never leads: the drag owns the wire, and its release decides
     * what is owed. Nor does one while [seekedRecently]: a seek left too recently
     * ([SeekPolicy.seekedRecently]).
     */
    fun tap(opensRun: Boolean, deltaMs: Long, targetMs: Long, scrubbing: Boolean, seekedRecently: Boolean): Long? {
        if (!opensRun) return null
        leadingLanded = false
        leadingTargetMs = if (deltaMs > 0L && !scrubbing && !seekedRecently) targetMs else null
        return leadingTargetMs
    }

    /**
     * Whether a `state` frame reporting [reportedMs] is the landing of the leading seek,
     * by the same [SeekPolicy.RECONCILE_MS] the head reconciles on. True at most once per
     * run, so the caller can settle its pending seek on it exactly once.
     */
    fun landedBy(reportedMs: Long): Boolean {
        val leading = leadingTargetMs ?: return false
        if (leadingLanded) return false
        if (abs(leading - reportedMs) > SeekPolicy.RECONCILE_MS) return false
        leadingLanded = true
        return true
    }

    /**
     * Whether the run's taps still owe the TV a seek to [targetMs], with the head at
     * [targetMs] — the trailing seek at the window's end, or the seek a drag's release
     * owes for a run it cancelled. Not a reset: [close] ends the run.
     */
    fun owes(targetMs: Long): Boolean = leadingTargetMs != targetMs

    /** The run is over: committed, superseded by a drag or a seek, or its cast is gone. */
    fun close() {
        leadingTargetMs = null
        leadingLanded = false
    }
}

package com.flick.sender.net

/** Where this phone's served address stands, read off the interface the cast is served on. */
internal enum class ServedAddress {
    /** The URL the TV holds still names this phone. */
    SAME,

    /** The interface holds no address right now: a blip that may yet come back unchanged. */
    ABSENT,

    /** The interface came back on another address, so the URL the TV holds names nobody. */
    CHANGED,
}

/** What one reattach dial left the loop able to do next. */
internal enum class ReattachDial { RESUMED, RETRY, REFUSED }

/**
 * Putting a lost control link back under a cast the TV is still playing.
 *
 * A Wi-Fi blip removes the address of whichever side blipped, and Android destroys every
 * TCP socket bound to it — the control WebSocket and the media connection alike — while
 * the TV holds tens of seconds of buffer. The receiver keeps an orphaned cast for
 * [RECEIVER_ORPHAN_GRACE_MS] and re-adopts it for a `loadMedia` from the same key naming
 * the same cast and URL, so nothing about the film has to restart: this phone only has to
 * get back in before that grace runs out. A receiver that no longer holds the cast treats
 * the same frame as a new cast, which is what [ControlRecoveryPolicy]'s re-cast would have
 * cost anyway.
 *
 * The outages that cost viewers the film were never the blips. They were the ones that
 * outlast the buffer — a phone carried out of range, a router that takes minutes to come
 * back — and for those the TV sits on its last frame retrying the URL this phone still
 * serves. Staying in the window is what lets that film carry on from that frame.
 *
 * It sits in FRONT of [ControlRecoveryPolicy] and leaves it unchanged: every way out of a
 * reattach that did not land is that policy's terminal, re-cast or block wait.
 */
internal object ControlReattachPolicy {

    /**
     * The receiver's orphan grace. The window below has to close inside it. A receiver
     * from before the grace was lengthened lets go at 45 s, and answers a later dial as a
     * new cast.
     */
    const val RECEIVER_ORPHAN_GRACE_MS = 600_000L

    /**
     * How long the phone keeps re-dialing. Five seconds under the receiver's grace, because
     * a dial that lands at the very end still has a `loadMedia` to deliver, and one that
     * arrives after the orphan was released starts the film again rather than re-adopting.
     *
     * The price is this phone's to pay: the cast's server, its foreground service, its
     * wake and Wi-Fi locks and a discovery browse all stay up for the length of the
     * window, where a window of forty seconds let go of them at once. A film nobody is
     * coming back to pays that for ten minutes; stopping the cast on the phone ends it.
     */
    const val WINDOW_MS = 595_000L

    /** The first wait, doubling per dial up to [RETRY_CAP_MS]. */
    const val RETRY_BASE_MS = 500L

    /**
     * The ceiling on one wait, and so the longest a path that has come back goes unnoticed.
     * A dial is a few packets, and the TV's player is retrying the film on a shorter beat
     * than this already.
     */
    const val RETRY_CAP_MS = 8_000L

    /**
     * Reattaches begun inside any [ControlRecoveryPolicy.STREAK_WINDOW_MS]. Counted over
     * the window rather than as a chain: a link that drops twice a minute for an hour and
     * is put back each time is a film still being watched, and only one dropping as fast
     * as it is put back is the loop this stops.
     */
    const val MAX_ATTEMPTS = 6

    /**
     * Direct-link releases one reattach makes without waiting, and the spacing of any
     * after them. An unanswered dial is the fingerprint of a link only this phone still
     * holds, but a release during an outage on both sides can leave the TV holding one
     * alone, so minutes of unanswered dials may not each spend one.
     */
    const val EAGER_LINK_RELEASES = 3
    const val LINK_RELEASE_SPACING_MS = 60_000L

    /**
     * Dials that are each logged, and how often one is after them. A window of minutes
     * makes dozens of identical dials, and one line apiece would push the loss that
     * started them out of the log's ring.
     */
    const val EAGER_DIAL_LOGS = 5
    const val DIAL_LOG_EVERY = 8

    private const val RETRY_MAX_DOUBLINGS = 5

    /**
     * Whether a control link lost under [reachedActive] should be re-dialed in place.
     *
     * The media-serving witness [ControlRecoveryPolicy.mediaPathServing] is deliberately not
     * asked: a TV playing from its buffer pulls nothing for seconds at a time, and the blip
     * this exists for destroys the media connection too. [serverRunning] is the question
     * that matters here — this phone still serving the cast the TV holds a URL for.
     */
    fun reattaches(
        reachedActive: Boolean,
        serverRunning: Boolean,
        canDial: Boolean,
        address: ServedAddress,
        attempt: Int,
    ): Boolean =
        reachedActive && serverRunning && canDial && address != ServedAddress.CHANGED && attempt <= MAX_ATTEMPTS

    /** Which reattach inside the streak window one begun at [nowMs] would be. */
    fun attempt(startedAtMs: List<Long>, nowMs: Long): Int =
        startedAtMs.count { nowMs - it in 0L..ControlRecoveryPolicy.STREAK_WINDOW_MS } + 1

    /** Whether the window opened at [armedAtMs] is still open at [nowMs]. */
    fun open(armedAtMs: Long, nowMs: Long): Boolean =
        armedAtMs > 0L && nowMs - armedAtMs < WINDOW_MS

    /**
     * How stale the last served byte may be and still be a TV that is playing the film,
     * for [continues]. Far longer than [ControlRecoveryPolicy.SERVING_WINDOW_MS], which
     * asks about this second: a playing TV fills its buffer and then reads nothing until
     * that has played down, and for a light file that is most of three minutes.
     */
    const val PULLING_WINDOW_MS = 180_000L

    /**
     * Whether the re-dialing goes on at [nowMs].
     *
     * Past the window it does for exactly as long as [tvPulling]: a TV still taking the
     * film off this phone is playing it, and every way out of the window ends the server
     * it is being played from. The control link is the only thing missing, and the dial
     * is the only thing that can put it back.
     */
    fun continues(armedAtMs: Long, nowMs: Long, tvPulling: Boolean): Boolean =
        armedAtMs > 0L && (nowMs - armedAtMs < WINDOW_MS || tvPulling)

    /**
     * [servedOwned] is whether this phone still holds the served address on any interface;
     * [interfaceAddress] is what the interface the cast was served on holds now, or null.
     */
    fun address(served: String, servedOwned: Boolean, interfaceAddress: String?): ServedAddress = when {
        servedOwned || interfaceAddress == served -> ServedAddress.SAME
        interfaceAddress == null -> ServedAddress.ABSENT
        else -> ServedAddress.CHANGED
    }

    /** Whether a dial is worth spending: from no address it only fails. */
    fun dials(address: ServedAddress): Boolean = address == ServedAddress.SAME

    /**
     * The wait before the next tick, after [dials] dials so far.
     *
     * An absent address is polled at the base rate whatever has gone before: its return is
     * the moment the dial becomes worth making, and a doubled wait would spend the window
     * sleeping past it.
     */
    fun nextDelayMs(dials: Int, addressAbsent: Boolean): Long {
        if (addressAbsent || dials <= 0) return RETRY_BASE_MS
        val doublings = (dials - 1).coerceIn(0, RETRY_MAX_DOUBLINGS)
        return (RETRY_BASE_MS shl doublings).coerceAtMost(RETRY_CAP_MS)
    }

    /**
     * [delayMs], cut short so no wait sleeps past the end of the window opened at
     * [armedAtMs]. Past that end it is left whole: the dialing only goes on there under
     * [continues], and a wait cut to nothing would spin.
     */
    fun delayWithinWindowMs(delayMs: Long, armedAtMs: Long, nowMs: Long): Long {
        val leftMs = armedAtMs + WINDOW_MS - nowMs
        return if (leftMs > 0L) delayMs.coerceAtMost(leftMs) else delayMs
    }

    /** Whether dial number [dial] is logged; [sameAnswer] is it ending as the one before did. */
    fun logsDial(dial: Int, sameAnswer: Boolean): Boolean =
        dial <= EAGER_DIAL_LOGS || !sameAnswer || dial % DIAL_LOG_EVERY == 0

    /**
     * Whether an unanswered dial drops this phone's direct link, after [releases] this
     * reattach has already made, the last of them at [lastReleaseAtMs].
     */
    fun releasesLink(releases: Int, lastReleaseAtMs: Long, nowMs: Long): Boolean =
        releases < EAGER_LINK_RELEASES || nowMs - lastReleaseAtMs >= LINK_RELEASE_SPACING_MS

    /**
     * What a dial's answer means for the window.
     *
     * `busy` is retried rather than refused: a receiver without the same-key takeover still
     * holds this phone's own half-open socket, and one with it may be mid-handover. Every
     * other answer the TV gave on purpose — a credential it refused, a protocol it does not
     * speak — is the TV answering with a failure, and the window ends on it.
     */
    fun classify(result: ControlClient.Result): ReattachDial = when (result) {
        is ControlClient.Result.Resumed -> ReattachDial.RESUMED
        ControlClient.Result.Busy,
        is ControlClient.Result.Unreachable,
        is ControlClient.Result.TimedOut,
        is ControlClient.Result.RejectedByTv,
        -> ReattachDial.RETRY
        is ControlClient.Result.Denied ->
            if (result.reason in TRANSIENT_DENIALS) ReattachDial.RETRY else ReattachDial.REFUSED
        else -> ReattachDial.REFUSED
    }

    /**
     * The `startMs` the reattach load carries: the TV's last reported position, clamped to
     * the duration that goes on the wire, because the receiver answers startMs > durationMs
     * by closing the control socket. A receiver that re-adopts ignores it; one that does not
     * starts there.
     */
    fun loadStartMs(confirmedMs: Long, wireDurationMs: Long): Long {
        val position = confirmedMs.coerceAtLeast(0L)
        return if (wireDurationMs > 0L) position.coerceAtMost(wireDurationMs) else position
    }

    /**
     * Whether the TV answered the reattach load by starting the film afresh rather than
     * re-adopting it. A re-adopt reports no probe and no startup, since nothing was opened;
     * a fresh start reset everything the receiver keeps per cast.
     */
    fun restarted(probeLatencyMs: Long, startupMs: Long): Boolean = probeLatencyMs != 0L || startupMs != 0L

    /**
     * Whether the re-cast fallback may run once the reattach has given up. The serving
     * witness still gates it: bytes at the loss are the evidence the old rule used, and
     * bytes now are a TV that came back to pull them.
     *
     * [windowClosed] is the reattach having run its whole length. Bytes at the loss are
     * minutes old by then and say nothing about the TV now, and a re-cast would be one
     * more sweep of the dial that has just failed for all of them — where the terminal
     * leaves [ControlRecoveryPolicy.waitsOn] to go on checking behind it.
     */
    fun fallbackServing(servingAtLoss: Boolean, servingNow: Boolean, windowClosed: Boolean): Boolean =
        servingNow || (servingAtLoss && !windowClosed)

    private val TRANSIENT_DENIALS = setOf("surface", "locked", "busy", "storage")
}

package com.flick.sender.net

import com.flick.sender.library.SilentResumeKind

/**
 * Whether a resume the person is waiting on gets a second sweep before the face.
 *
 * Its faults are often a second or two long: a VPN switching on or off destroys this
 * app's sockets while routing settles, the TV's control server may be re-binding, and
 * a Wi-Fi direct link one side has just torn down blacks the pair out until the other
 * side follows. One more sweep a second later rides most of those out.
 *
 * Constraints: only one, because nothing is on screen while it runs and every sweep
 * can cost a full connect timeout per candidate; only for a dial the person started,
 * because the recovery paths already have their own windows (reattach, re-cast, block
 * wait) and a longer tick there would outlast its own foreground check; and only on
 * Wi-Fi, because every fault it is for happens there.
 */
internal object ResumeRetryPolicy {

    const val RETRY_DELAY_MS = 1_000L

    fun sweepsAgain(sweep: Int, userDial: Boolean, onWifi: Boolean): Boolean =
        sweep == 1 && userDial && onWifi
}

/**
 * Whether a silent resume gets a second sweep (library contract §13.3).
 *
 * Only a resume a knock stands behind: the TV reached this phone moments ago, so a dial it
 * did not answer is a fault a second long rather than a TV that is off. A resume for the app
 * coming to the foreground has no such proof, and a second sweep would only double its
 * silent wait. One more and no further, because the TV knocks again by itself.
 *
 * [transportOnly]: every failed dial of the sweep was the network's doing. An answer that
 * questions the pairing or the protocol is not asked for twice.
 */
internal object SilentResumeRetry {

    fun sweepsAgain(sweep: Int, knocked: Boolean, transportOnly: Boolean, onWifi: Boolean): Boolean =
        sweep == 1 && knocked && transportOnly && onWifi

    /**
     * A knock's own resume races the TV's grace (30 s on a current TV, 15 s on an older one)
     * with a /library dial still to come after it, and the TV answered across this LAN a moment
     * ago: three seconds of silence is many round trips there. Only the connect and upgrade are
     * held to it; a TV that answered keeps control's whole window for the handshake. Every other
     * resume keeps control's window for the connect too.
     */
    const val KNOCK_CONNECT_TIMEOUT_MS = 3_000L

    /**
     * The pause before a knock's second sweep when the first one dropped a one-sided direct
     * link: the link needs a moment to come down before a dial can take the router path.
     */
    const val KNOCK_RELEASE_SETTLE_MS = 750L

    fun connectTimeoutMs(kind: SilentResumeKind): Long =
        if (kind == SilentResumeKind.KNOCK) KNOCK_CONNECT_TIMEOUT_MS else ControlClient.OPEN_TIMEOUT_MS

    /**
     * The pause before the second sweep. A knock's resume has no second to spare, so it waits only
     * for a direct link it has just [released] to settle.
     */
    fun pauseMs(kind: SilentResumeKind, released: Boolean): Long = when {
        kind != SilentResumeKind.KNOCK -> ResumeRetryPolicy.RETRY_DELAY_MS
        released -> KNOCK_RELEASE_SETTLE_MS
        else -> 0L
    }

    /** Whether the knock's own address is dialed ahead of the stored endpoint (see [ResumeCandidates.forKnock]). */
    fun knockFirst(kind: SilentResumeKind): Boolean = kind == SilentResumeKind.KNOCK
}

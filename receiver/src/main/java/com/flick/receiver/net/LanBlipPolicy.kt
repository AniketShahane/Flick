package com.flick.receiver.net

/** What one sample of this TV's LAN address means while it is bound to [LanBlipPolicy]'s host. */
internal enum class LanBlipVerdict {
    /** No address yet, and the blip window is still open: sample again. */
    WAIT,

    /** The bound address is back: the binding, and any cast on it, stay. */
    KEEP,

    /** A different address: a real move, released and rebound exactly as before. */
    CHANGED,

    /** Still nothing at the end of the window: released exactly as before. */
    RELEASE,
}

/**
 * Whether a missing address is a blip or a departure.
 *
 * A station that briefly loses its association — band steering, a mesh hand-off, an
 * access point's inactivity kick, a re-key — has its address removed for a second or
 * two and then gets the same one back. Releasing on the first empty sample tore down the
 * cast, the control server and the advertisement for that.
 */
internal object LanBlipPolicy {
    /** How long an address may be missing before it is treated as gone, with no film on. */
    const val LAN_BLIP_GRACE_MS = 20_000L

    /**
     * The same wait while a film is on screen: as long as that film is held for its
     * phone (`CastReattachPolicy.ORPHAN_GRACE_MS`). Releasing ends the film, and a router
     * that restarts takes the address away for a minute or two and then hands the same
     * one back — to a TV still showing the frame it stopped on, and a phone still
     * serving it.
     */
    const val LAN_BLIP_FILM_GRACE_MS = 600_000L

    const val LAN_BLIP_RESAMPLE_MS = 1_000L

    /** [filmOnScreen] is read on every sample: a film that ends mid-wait ends the longer wait too. */
    fun decide(boundHost: String, sample: String?, waitedMs: Long, filmOnScreen: Boolean = false): LanBlipVerdict = when {
        sample == boundHost -> LanBlipVerdict.KEEP
        sample != null -> LanBlipVerdict.CHANGED
        waitedMs < (if (filmOnScreen) LAN_BLIP_FILM_GRACE_MS else LAN_BLIP_GRACE_MS) -> LanBlipVerdict.WAIT
        else -> LanBlipVerdict.RELEASE
    }
}

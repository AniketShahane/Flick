package com.flick.sender.library

/**
 * Settings' one answer to "can my TV wake this phone?" (§8.1, §13): yes, or the single thing
 * that stops it. Ordered so the one named is the one to fix first: each later one is moot
 * until it is. Only [READY] says the TV can wake the phone, and only once the doorbell is
 * really listening.
 */
internal enum class TvWakeStatus {
    READY,
    LIBRARY_OFF,
    NO_TV,
    MEDIA_ACCESS,
    BATTERY,
    RESTRICTED,

    /** Everything holds; ready mode starts as the app leaves the screen. */
    ON_LEAVE,

    /** Ready mode runs, and this phone is on no Wi-Fi a paired TV is on. */
    AWAY,

    /** Ready mode runs on the TV's network, and the listener is not bound (yet). */
    NOT_LISTENING,
}

internal object TvWakeStatusPolicy {
    /**
     * [restricted]: Android has put Flick in its restricted standby bucket (API 30+).
     * [serviceRunning]: the ready service is promoted in ready mode in this process.
     * [listenerBound]: its doorbell holds a port. [onTvNetwork]: a Wi-Fi network this phone is
     * on shares a subnet with a paired TV, so the listener has somewhere to bind.
     */
    fun status(
        libraryOn: Boolean,
        paired: Boolean,
        mediaAccess: Boolean,
        batteryExempt: Boolean,
        restricted: Boolean,
        serviceRunning: Boolean,
        listenerBound: Boolean,
        onTvNetwork: Boolean,
    ): TvWakeStatus = when {
        !libraryOn -> TvWakeStatus.LIBRARY_OFF
        !paired -> TvWakeStatus.NO_TV
        !mediaAccess -> TvWakeStatus.MEDIA_ACCESS
        !batteryExempt -> TvWakeStatus.BATTERY
        restricted -> TvWakeStatus.RESTRICTED
        !serviceRunning -> TvWakeStatus.ON_LEAVE
        listenerBound -> TvWakeStatus.READY
        !onTvNetwork -> TvWakeStatus.AWAY
        else -> TvWakeStatus.NOT_LISTENING
    }
}

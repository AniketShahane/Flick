package com.flick.sender.library

/**
 * Settings' one answer to "can my TV wake this phone?" (§8.1, §13): yes, or the single thing
 * that stops it. Ordered so the one named is the one to fix first: each later one is moot
 * until it is.
 */
internal enum class TvWakeStatus {
    READY,
    LIBRARY_OFF,
    NO_TV,
    MEDIA_ACCESS,
    BATTERY,
    RESTRICTED,
    STOPPED,
}

internal object TvWakeStatusPolicy {
    /** [restricted]: Android has put Flick in its restricted standby bucket (API 30+). */
    fun status(
        libraryOn: Boolean,
        paired: Boolean,
        mediaAccess: Boolean,
        batteryExempt: Boolean,
        restricted: Boolean,
        stopped: Boolean,
    ): TvWakeStatus = when {
        !libraryOn -> TvWakeStatus.LIBRARY_OFF
        !paired -> TvWakeStatus.NO_TV
        !mediaAccess -> TvWakeStatus.MEDIA_ACCESS
        !batteryExempt -> TvWakeStatus.BATTERY
        restricted -> TvWakeStatus.RESTRICTED
        stopped -> TvWakeStatus.STOPPED
        else -> TvWakeStatus.READY
    }
}

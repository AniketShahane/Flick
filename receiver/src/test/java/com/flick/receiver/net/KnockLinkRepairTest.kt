package com.flick.receiver.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KnockLinkRepairTest {
    private val quiet = IdleLinkChecks.DELAYS_MS.first()

    @Test
    fun neverWhileACastIsLoadingOrPlaying() {
        assertFalse(KnockLinkRepair.allowed(castActive = true, lastMediaByteAtMs = Long.MIN_VALUE, nowMs = 1_000_000L))
        assertFalse(KnockLinkRepair.allowed(castActive = true, lastMediaByteAtMs = 0L, nowMs = 1_000_000L))
    }

    @Test
    fun onlyOnceThePhonesOwnTeardownHasHadItsTime() {
        // Both ends hold the link until the phone drops it, up to 32 s after the stream stops.
        assertTrue(quiet > IdleLinkChecks.PHONE_IDLE_TEARDOWN_MAX_MS)
        assertFalse(KnockLinkRepair.allowed(castActive = false, lastMediaByteAtMs = 100_000L, nowMs = 100_000L + quiet - 1))
        assertTrue(KnockLinkRepair.allowed(castActive = false, lastMediaByteAtMs = 100_000L, nowMs = 100_000L + quiet))
    }

    @Test
    fun aTvThatHasPlayedNothingMayRepair() {
        // Long.MIN_VALUE is "no media byte yet"; subtracting it from a clock would overflow.
        assertTrue(KnockLinkRepair.allowed(castActive = false, lastMediaByteAtMs = Long.MIN_VALUE, nowMs = 5L))
    }
}

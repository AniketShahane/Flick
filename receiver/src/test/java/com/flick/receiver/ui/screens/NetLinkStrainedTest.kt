package com.flick.receiver.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The playback chrome's Wi-Fi pill is a warning: it may appear over the film only for
 * a link that is worth a word, never as a readout of a healthy one.
 */
class NetLinkStrainedTest {

    @Test fun aHealthyFiveGigahertzLinkSaysNothing() {
        assertFalse(netLinkStrained("5 GHz", -52))
        assertFalse(netLinkStrained("5 GHz", -69))
        assertFalse(netLinkStrained("6 GHz", -40))
    }

    @Test fun twoPointFourGigahertzIsAlwaysWorthAWord() {
        assertTrue(netLinkStrained("2.4 GHz", -40))
        assertTrue(netLinkStrained("2.4 GHz", 0))
    }

    @Test fun aWeakSignalIsWorthAWordOnAnyBand() {
        assertTrue(netLinkStrained("5 GHz", -70))
        assertTrue(netLinkStrained("5 GHz", -88))
    }

    @Test fun aReadingTheTvNeverTookIsNeverWeak() {
        // 0 is what WifiTelemetry reports when it has no RSSI.
        assertFalse(netLinkStrained("5 GHz", 0))
    }

    @Test fun noBandIsNoPill() {
        // Ethernet, or a failed read: the receiver never guesses a radio.
        assertFalse(netLinkStrained(null, -88))
        assertFalse(netLinkStrained(null, 0))
    }
}

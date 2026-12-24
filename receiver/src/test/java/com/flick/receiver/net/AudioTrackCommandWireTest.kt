package com.flick.receiver.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `setAudioTrack` as the server reads it, on real frame text. Ownership and the
 * stale-cast answer are every cast verb's, unchanged; what is new is whether a frame is
 * a command at all — and a malformed one is refused like an out-of-range `setVolume`.
 */
class AudioTrackCommandWireTest {

    private val castId = "MDEyMzQ1Njc4OWFiY2RlZg"

    private fun index(body: String): Int? = StrictJson.objectOnly(body)?.let(::audioTrackCommandIndex)

    @Test fun theFrameIsExactlyTheFourFields() {
        assertEquals(setOf("t", "v", "castId", "index"), AUDIO_TRACK_FIELDS)
    }

    @Test fun acceptsTheFixtureAndEveryIndexTheListingCanCarry() {
        assertEquals(1, index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":1}"""))
        (0..15).forEach { assertEquals(it, index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":$it}""")) }
    }

    @Test fun refusesAnIndexOutsideTheListingsBound() {
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":16}"""))
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":-1}"""))
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":9223372036854775808}"""))
    }

    @Test fun refusesAnIndexThatIsNotAJsonInteger() {
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":1.0}"""))
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":1e0}"""))
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":"1"}"""))
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":true}"""))
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":null}"""))
    }

    @Test fun refusesAMissingOrExtraField() {
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId"}"""))
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":1,"lang":"en"}"""))
        assertNull(index("""{"t":"setAudioTrack","v":2,"index":1}"""))
    }

    @Test fun refusesADuplicateIndexKey() {
        assertNull(index("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":1,"index":1}"""))
    }

    /** Not a rate-driven verb: one pick is one frame, and its arrival is worth a line. */
    @Test fun aPickIsLoggedOnArrival() {
        assertEquals(true, logsFrameArrival("setAudioTrack"))
    }
}

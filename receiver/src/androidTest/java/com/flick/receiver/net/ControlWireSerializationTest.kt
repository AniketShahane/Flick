package com.flick.receiver.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlWireSerializationTest {

    @Test fun negotiatedCapabilitiesSerializeAsAnArrayOnAndroid() {
        val payload = controlFrameJson(
            negotiatedFrameFields(
                clientNonce = "ERITFBUWFxgZGhscHR4fIA",
                serverNonce = "ISIjJCUmJygpKissLS4vMA",
                tvId = "ABEiM0RVZneImaq7zN3u_w",
                capabilities = listOf("cast-ack", "first-frame-ready", "structured-errors", "resume-hmac", "audio-delay"),
            ),
        )

        val frame = JSONObject(payload)
        assertTrue(frame.get("cap") is JSONArray)
        assertEquals(
            listOf("cast-ack", "first-frame-ready", "structured-errors", "resume-hmac", "audio-delay"),
            frame.getJSONArray("cap").let { array ->
                List(array.length()) { index -> array.getString(index) }
            },
        )
    }

    /**
     * The audio-track listing on the platform org.json, which is the one that runs on the
     * TV: an array of objects, both levels in the fixture's key order. The platform
     * escapes `/` as `\/` — legal JSON that every parser reads back as `/` — so that is
     * the only difference from the fixture's displayed bytes, and the test says so
     * rather than hiding it.
     */
    @Test fun audioTracksSerializeAsTheFixtureOnAndroid() {
        val entries = audioTrackWireEntries(
            listOf(
                com.flick.receiver.player.AudioTrackInfo(0, 1, 0, "hi", null, "audio/eac3", 6, supported = true, selected = true),
                com.flick.receiver.player.AudioTrackInfo(1, 2, 0, "en", "Director's commentary", "audio/mp4a-latm", 2, supported = true, selected = false),
                com.flick.receiver.player.AudioTrackInfo(2, 3, 0, null, null, "audio/vnd.dts", 6, supported = false, selected = false),
            ),
        )
        val payload = controlFrameJson(audioTracksFrameFields("MDEyMzQ1Njc4OWFiY2RlZg", entries))

        assertEquals(AUDIO_TRACKS_FIXTURE, payload.replace("\\/", "/"))
        val tracks = JSONObject(payload).getJSONArray("tracks")
        assertTrue(tracks.get(0) is JSONObject)
        assertEquals("audio/eac3", tracks.getJSONObject(0).getString("mime"))
    }

    private companion object {
        const val AUDIO_TRACKS_FIXTURE = """{"t":"audioTracks","v":2,"castId":"MDEyMzQ1Njc4OWFiY2RlZg","tracks":[{"index":0,"lang":"hi","name":"","mime":"audio/eac3","ch":6,"ok":true,"sel":true},{"index":1,"lang":"en","name":"Director's commentary","mime":"audio/mp4a-latm","ch":2,"ok":true,"sel":false},{"index":2,"lang":"und","name":"","mime":"audio/vnd.dts","ch":6,"ok":false,"sel":false}]}"""
    }
}

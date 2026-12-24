package com.flick.sender.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `audioTracks` (TV → phone) and `setAudioTrack` (phone → TV), control-channel.md §7.
 *
 * Every frame goes through the same two gates the control socket uses: the lexical pass
 * and the platform parser ([StrictControlJson.parse]), then [ControlFrameSchema.event] over
 * [ControlFrameSchema.fields]. A frame refused by either closes the socket on a device,
 * so "refused" here means refused by either.
 */
class AudioTracksWireTest {
    private val castId = "MDEyMzQ1Njc4OWFiY2RlZg"

    /** The canonical fixture, byte for byte as the TV emits it. */
    private val fixture = """{"t":"audioTracks","v":2,"castId":"MDEyMzQ1Njc4OWFiY2RlZg","tracks":[""" +
        """{"index":0,"lang":"hi","name":"","mime":"audio/eac3","ch":6,"ok":true,"sel":true},""" +
        """{"index":1,"lang":"en","name":"Director's commentary","mime":"audio/mp4a-latm","ch":2,"ok":true,"sel":false},""" +
        """{"index":2,"lang":"und","name":"","mime":"audio/vnd.dts","ch":6,"ok":false,"sel":false}]}"""

    private fun accepted(text: String): Boolean {
        val parsed = StrictControlJson.parse(text) as? StrictControlJson.Result.Object ?: return false
        return ControlFrameSchema.event(ControlFrameSchema.fields(parsed.value))
    }

    private fun entry(
        index: Int,
        lang: String = "\"en\"",
        name: String = "\"\"",
        mime: String = "\"audio/eac3\"",
        ch: String = "6",
        ok: String = "true",
        sel: String = "false",
        indexToken: String = index.toString(),
    ) = """{"index":$indexToken,"lang":$lang,"name":$name,"mime":$mime,"ch":$ch,"ok":$ok,"sel":$sel}"""

    private fun frame(entries: List<String>) =
        """{"t":"audioTracks","v":2,"castId":"$castId","tracks":[${entries.joinToString(",")}]}"""

    private fun one(entry: String) = frame(listOf(entry))

    @Test fun theCanonicalFixtureIsAcceptedAndReadBackExactly() {
        assertTrue(accepted(fixture))
        val json = (StrictControlJson.parse(fixture) as StrictControlJson.Result.Object).value
        val tracks = AudioTracksWire.tracks(json)
        assertNotNull(tracks)
        assertEquals(
            listOf(
                AudioTrack(0, "hi", "", "audio/eac3", 6, ok = true, selected = true),
                AudioTrack(1, "en", "Director's commentary", "audio/mp4a-latm", 2, ok = true, selected = false),
                AudioTrack(2, "und", "", "audio/vnd.dts", 6, ok = false, selected = false),
            ),
            tracks,
        )
    }

    @Test fun theBoundsThemselvesAreAccepted() {
        assertTrue(accepted(frame(List(16) { entry(it) })))
        assertTrue(accepted(one(entry(0, ch = "0"))))
        assertTrue(accepted(one(entry(0, ch = "32"))))
        // Nothing selected is legal: every track unsupported, or none chosen yet.
        assertTrue(accepted(frame(listOf(entry(0, ok = "false"), entry(1, ok = "false")))))
        assertTrue(accepted(one(entry(0, lang = "\"" + "a".repeat(35) + "\""))))
        assertTrue(accepted(one(entry(0, lang = "\"zh-Hant-TW\""))))
        // Sixty code points, each a surrogate pair: the cap is on code points, not chars.
        assertTrue(accepted(one(entry(0, name = "\"" + "\uD83C\uDFAC".repeat(60) + "\""))))
        assertTrue(accepted(one(entry(0, mime = "\"" + "a".repeat(64) + "\""))))
        assertTrue(accepted(one(entry(0, mime = "\"unknown\""))))
    }

    @Test fun theListingItselfIsRefusedWhenEmptyTooLongOrNotAnArray() {
        assertFalse(accepted(frame(emptyList())))
        assertFalse(accepted(frame(List(17) { entry(it) })))
        assertFalse(accepted("""{"t":"audioTracks","v":2,"castId":"$castId","tracks":${entry(0)}}"""))
        assertFalse(accepted("""{"t":"audioTracks","v":2,"castId":"$castId","tracks":"none"}"""))
        assertFalse(accepted(frame(listOf("\"track\""))))
        assertFalse(accepted(frame(listOf("[0]"))))
        assertFalse(accepted(frame(listOf("null"))))
    }

    @Test fun theEnvelopeIsExact() {
        assertFalse(accepted(fixture.replace("\"v\":2", "\"v\":3")))
        assertFalse(accepted(fixture.replace(castId, "not-a-cast")))
        assertFalse(accepted(fixture.replace("{\"t\":\"audioTracks\",", "{\"t\":\"audioTracks\",\"extra\":1,")))
        assertFalse(accepted("""{"t":"audioTracks","v":2,"tracks":[${entry(0)}]}"""))
    }

    @Test fun anIndexMustBeItsOwnPosition() {
        assertFalse(accepted(frame(listOf(entry(1)))))
        assertFalse(accepted(frame(listOf(entry(0), entry(0)))))
        assertFalse(accepted(one(entry(0, indexToken = "0.0"))))
        assertFalse(accepted(one(entry(0, indexToken = "\"0\""))))
    }

    @Test fun atMostOneTrackIsSelected() {
        assertFalse(accepted(frame(listOf(entry(0, sel = "true"), entry(1, sel = "true")))))
    }

    @Test fun languageTagsAreBoundedAscii() {
        assertFalse(accepted(one(entry(0, lang = "\"en US\""))))
        assertFalse(accepted(one(entry(0, lang = "\"" + "a".repeat(36) + "\""))))
        assertFalse(accepted(one(entry(0, lang = "\"\""))))
        assertFalse(accepted(one(entry(0, lang = "\"en_US\""))))
        assertFalse(accepted(one(entry(0, lang = "\"hé\""))))
        assertFalse(accepted(one(entry(0, lang = "7"))))
    }

    @Test fun aNameMustAlreadyBeCanonical() {
        assertFalse(accepted(one(entry(0, name = "\" Commentary\""))))
        assertFalse(accepted(one(entry(0, name = "\"Commentary \""))))
        assertFalse(accepted(one(entry(0, name = "\"Two  spaces\""))))
        assertFalse(accepted(one(entry(0, name = "\"" + "x".repeat(61) + "\""))))
        assertFalse(accepted(one(entry(0, name = "\"Line\\nbreak\""))))
        assertFalse(accepted(one(entry(0, name = "\"Bell\\u0007\""))))
        assertFalse(accepted(one(entry(0, name = "\"Zero\\u200bwidth\""))))
        assertFalse(accepted(one(entry(0, name = "null"))))
        assertTrue(accepted(one(entry(0, name = "\"Director's commentary\""))))
    }

    @Test fun aMimeIsPrintableAsciiUpToSixtyFour() {
        assertFalse(accepted(one(entry(0, mime = "\"\""))))
        assertFalse(accepted(one(entry(0, mime = "\"audio/é\""))))
        assertFalse(accepted(one(entry(0, mime = "\"" + "a".repeat(65) + "\""))))
        assertFalse(accepted(one(entry(0, mime = "\"audio/\\u0001\""))))
    }

    @Test fun channelsAreAnIntegerUpToThirtyTwo() {
        assertFalse(accepted(one(entry(0, ch = "33"))))
        assertFalse(accepted(one(entry(0, ch = "-1"))))
        assertFalse(accepted(one(entry(0, ch = "2.0"))))
        assertFalse(accepted(one(entry(0, ch = "2e0"))))
        assertFalse(accepted(one(entry(0, ch = "\"2\""))))
    }

    @Test fun okAndSelAreJsonBooleans() {
        assertFalse(accepted(one(entry(0, ok = "\"true\""))))
        assertFalse(accepted(one(entry(0, ok = "1"))))
        assertFalse(accepted(one(entry(0, sel = "\"false\""))))
        assertFalse(accepted(one(entry(0, sel = "0"))))
    }

    @Test fun anEntryHasExactlyItsSevenFields() {
        assertFalse(accepted(one(entry(0).replace("}", ",\"extra\":1}"))))
        assertFalse(accepted(one(entry(0).replace(",\"ok\":true", ""))))
        assertFalse(accepted(one("{}")))
    }

    @Test fun aDuplicateKeyInsideAnEntryIsRefused() {
        val duplicated = one(entry(0).replaceFirst("{", "{\"index\":0,"))
        assertFalse(accepted(duplicated))
        // Refused by the lexical pass itself, before any parser can keep one of the two.
        assertFalse(StrictControlJson.hasUniqueTopLevelObject(duplicated))
        assertFalse(StrictControlJson.hasUniqueTopLevelObject(one(entry(0).replaceFirst("{", "{\"in\\u0064ex\":0,"))))
    }

    @Test fun plainMapsAreReadLikeParsedEntries() {
        val track = mapOf("index" to 0, "lang" to "hi", "name" to "", "mime" to "audio/eac3", "ch" to 6, "ok" to true, "sel" to true)
        val frame = mapOf("t" to "audioTracks", "v" to 2, "castId" to castId, "tracks" to listOf(track))
        assertTrue(ControlFrameSchema.event(frame))
        assertFalse(ControlFrameSchema.event(frame + ("tracks" to listOf(track + ("ch" to 6L.toDouble())))))
        assertFalse(ControlFrameSchema.event(frame + ("tracks" to listOf(track - "sel"))))
    }

    @Test fun setAudioTrackGoesOutAsExactlyFourFields() {
        val sent = ControlProtocolV2.command("setAudioTrack", castId).put("index", 1)
        // Compared as a parsed object: the reference org.json on this classpath does not
        // keep insertion order (see RotationWireTest), the platform's does.
        val fixture = JSONObject("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":1}""")
        val keys = fixture.keys().asSequence().toSet()
        assertEquals(keys, sent.keys().asSequence().toSet())
        keys.forEach { assertEquals(it, fixture.get(it), sent.get(it)) }
        assertTrue(sent.get("index") is Int)
    }

    @Test fun thePhoneNeverAcceptsTheVerbItSends() {
        assertFalse(accepted("""{"t":"setAudioTrack","v":2,"castId":"$castId","index":1}"""))
    }
}

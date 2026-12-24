package com.flick.receiver.net

import com.flick.receiver.player.AudioTrackInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `audioTracks` listing as the phone will validate it: exact keys at both levels,
 * every bound, `index` equal to position, at most one `sel`, and a `name` that already
 * equals its canonical form. A frame that fails any of those is refused and costs the
 * control socket, so the builder is held to all of them here — for the frozen fixture
 * byte for byte, and for every awkward thing a container can declare.
 */
class AudioTracksWireTest {

    private val castId = "MDEyMzQ1Njc4OWFiY2RlZg"

    private val fixtureTracks = listOf(
        track(0, "hi", null, "audio/eac3", 6, supported = true, selected = true),
        track(1, "en", "Director's commentary", "audio/mp4a-latm", 2, supported = true, selected = false),
        track(2, null, null, "audio/vnd.dts", 6, supported = false, selected = false),
    )

    // --- the frozen fixture ----------------------------------------------------------

    @Test fun theFixtureListingIsBuiltByteForByte() {
        val fields = audioTracksFrameFields(castId, audioTrackWireEntries(fixtureTracks))
        assertEquals(FIXTURE, orderedJson(fields))
    }

    @Test fun bothLevelsCarryExactlyTheFixturesKeysInItsOrder() {
        val fields = audioTracksFrameFields(castId, audioTrackWireEntries(fixtureTracks))
        assertEquals(listOf("t", "v", "castId", "tracks"), fields.keys.toList())
        @Suppress("UNCHECKED_CAST")
        (fields["tracks"] as List<Map<String, Any?>>).forEach { entry ->
            assertEquals(listOf("index", "lang", "name", "mime", "ch", "ok", "sel"), entry.keys.toList())
        }
    }

    /**
     * The production serialiser itself, run on the reference org.json: the listing must
     * leave as an array of OBJECTS with the fixture's values. (Key ORDER is the device
     * test's to prove — this org.json keeps keys in a HashMap; the platform's keeps them
     * in insertion order, see ControlWireSerializationTest.)
     */
    @Test fun controlFrameJsonSerialisesTheListingAsAnArrayOfObjects() {
        val payload = controlFrameJson(audioTracksFrameFields(castId, audioTrackWireEntries(fixtureTracks)))
        val frame = JSONObject(payload)
        assertTrue(frame.get("tracks") is JSONArray)
        assertTrue(frame.getJSONArray("tracks").get(1) is JSONObject)
        assertEquals(plain(JSONObject(FIXTURE)), plain(frame))
    }

    /** The capabilities list goes through the same serialiser and must not change shape. */
    @Test fun aListOfStringsStillSerialisesAsAnArrayOfStrings() {
        val caps = listOf("cast-ack", "first-frame-ready", "structured-errors", "resume-hmac", "audio-delay")
        val frame = JSONObject(controlFrameJson(negotiatedFrameFields("a", "b", "c", caps)))
        val array = frame.getJSONArray("cap")
        assertEquals(caps, List(array.length()) { array.getString(it) })
    }

    // --- canonicalisation ---------------------------------------------------------------

    @Test fun languageKeepsAWireShapedTagAndOtherwiseSaysUnd() {
        assertEquals("hi", audioTrackWireLang("hi"))
        assertEquals("pt-BR", audioTrackWireLang("pt-BR"))
        assertEquals("zh-Hant-TW", audioTrackWireLang("zh-Hant-TW"))
        assertEquals("und", audioTrackWireLang(null))
        assertEquals("und", audioTrackWireLang(""))
        assertEquals("und", audioTrackWireLang("   "))
        assertEquals("und", audioTrackWireLang("UND"))
        assertEquals("und", audioTrackWireLang("en US"))
        assertEquals("und", audioTrackWireLang("en_US"))
        assertEquals("und", audioTrackWireLang("français"))
        assertEquals("und", audioTrackWireLang("a".repeat(36)))
        assertEquals("a".repeat(35), audioTrackWireLang("a".repeat(35)))
    }

    @Test fun nameIsTheCanonicalLabelCappedAtSixtyCodePoints() {
        assertEquals("", audioTrackWireName(null))
        assertEquals("", audioTrackWireName("   \n\t "))
        assertEquals("Director's commentary", audioTrackWireName("  Director's \n\n commentary\u200B "))
        assertEquals("ab", audioTrackWireName("a\u0007b"))
        assertEquals("x".repeat(60), audioTrackWireName("x".repeat(61)))
        // Sixty astral code points are 120 UTF-16 units; the cap is on code points.
        val emoji = "\uD83C\uDFAC"
        assertEquals(emoji.repeat(60), audioTrackWireName(emoji.repeat(70)))
    }

    /**
     * The cap can land just after a collapsed space. Left there, the phone's normaliser
     * would strip it, the value would not equal its own canonical form, and the phone
     * would refuse the whole frame.
     */
    @Test fun aCapThatLandsOnASpaceLeavesNoTrailingSpace() {
        val raw = "x".repeat(59) + " tail"
        val name = audioTrackWireName(raw)
        assertEquals("x".repeat(59), name)
        assertEquals(name, normalizeLabel(name, MAX_AUDIO_TRACK_NAME))
    }

    @Test fun aLoneSurrogateIsDroppedBecauseUtf8CannotCarryIt() {
        assertEquals("ab", audioTrackWireName("a\uD83Cb"))
    }

    /**
     * A code point this TV's tables leave unassigned may be a format character on a phone
     * running a newer Unicode, whose normaliser would strip it and refuse the frame.
     */
    @Test fun anUnassignedCodePointIsDroppedSoANewerPhoneCannotDisagree() {
        val unassigned = intArrayOf(0x0378, 0xE0080, 0x10FFFE)
        for (codePoint in unassigned) {
            assertEquals(Character.UNASSIGNED.toInt(), Character.getType(codePoint))
            val raw = "Hindi" + String(Character.toChars(codePoint)) + " dub"
            assertEquals("U+%04X".format(codePoint), "Hindi dub", audioTrackWireName(raw))
        }
        // Dropped before the cap is measured, so it cannot eat into the 60.
        val padded = "x".repeat(30) + String(Character.toChars(0x0378)).repeat(10) + "y".repeat(30)
        assertEquals("x".repeat(30) + "y".repeat(30), audioTrackWireName(padded))
    }

    @Test fun mimeIsPrintableAsciiUpToSixtyFourOrUnknown() {
        assertEquals("audio/eac3-joc", audioTrackWireMime("audio/eac3-joc"))
        assertEquals("unknown", audioTrackWireMime(null))
        assertEquals("unknown", audioTrackWireMime(""))
        assertEquals("unknown", audioTrackWireMime("audio/é"))
        assertEquals("unknown", audioTrackWireMime("audio/x\n"))
        assertEquals("unknown", audioTrackWireMime("a".repeat(65)))
        assertEquals("a".repeat(64), audioTrackWireMime("a".repeat(64)))
    }

    @Test fun channelsAreZeroToThirtyTwoWithZeroForUnknown() {
        assertEquals(0, audioTrackWireChannels(-1))
        assertEquals(0, audioTrackWireChannels(0))
        assertEquals(6, audioTrackWireChannels(6))
        assertEquals(32, audioTrackWireChannels(32))
        assertEquals(0, audioTrackWireChannels(33))
    }

    @Test fun onlyTheFirstSixteenTracksAreListedAndIndexIsAlwaysThePosition() {
        val many = (0 until 20).map { track(it, "en", null, "audio/mp4a-latm", 2, supported = true, selected = it == 3) }
        val entries = audioTrackWireEntries(many)
        assertEquals(16, entries.size)
        assertEquals((0 until 16).toList(), entries.map { it["index"] })
        assertEquals(listOf(3), entries.filter { it["sel"] == true }.map { it["index"] })
    }

    /** Zero selected is legal; a pick past the sixteenth track is simply not listed. */
    @Test fun aSelectedTrackPastTheSixteenthLeavesNoEntrySelected() {
        val many = (0 until 20).map { track(it, "en", null, "audio/mp4a-latm", 2, supported = true, selected = it == 18) }
        assertTrue(audioTrackWireEntries(many).none { it["sel"] == true })
    }

    @Test fun twoSelectedTracksNeverReachTheWire() {
        val both = listOf(
            track(0, "en", null, "audio/mp4a-latm", 2, supported = true, selected = true),
            track(1, "fr", null, "audio/mp4a-latm", 2, supported = true, selected = true),
        )
        assertEquals(listOf(true, false), audioTrackWireEntries(both).map { it["sel"] })
    }

    @Test fun aFilmWithoutAudioHasNoEntriesAndSoNoFrame() {
        assertEquals(emptyList<Any>(), audioTrackWireEntries(emptyList()))
    }

    /**
     * Every awkward value a container can declare, through the builder, then through a
     * checker written from the spec rather than from the builder.
     */
    @Test fun everyBuiltListingPassesTheSpecRules() {
        val awkward = listOf(
            track(0, null, null, null, Int.MIN_VALUE, supported = false, selected = false),
            track(1, "", "", "", -1, supported = true, selected = true),
            track(2, "x-very-long-private-tag-beyond-thirty-five", "\u0000\u0001\u001f", "audio/\u00ff", 99, supported = true, selected = true),
            track(3, "en", "  " + "word ".repeat(30), "a".repeat(80), 8, supported = true, selected = false),
            track(4, "zh-Hant", "\u202Eright-to-left\u202C name", "audio/true-hd", 8, supported = false, selected = false),
            track(5, "und", "\uD83C\uDFAC".repeat(61), "audio/eac3-joc", 16, supported = true, selected = false),
            track(6, "fr", "tab\there", "audio/opus", 2, supported = true, selected = false),
        )
        val fields = audioTracksFrameFields(castId, audioTrackWireEntries(awkward))
        assertSpecValid(fields)
        assertSpecValid(audioTracksFrameFields(castId, audioTrackWireEntries(fixtureTracks)))
    }

    @Test fun theLogSummaryCarriesCountsAndNeverAName() {
        val summary = audioTracksSummary(audioTrackWireEntries(fixtureTracks))
        assertEquals("n=3 sel=0 ok=2", summary)
        assertFalse(summary.contains("commentary"))
        assertEquals("n=1 sel=none ok=1", audioTracksSummary(audioTrackWireEntries(listOf(track(0, "en", null, "audio/opus", 2, supported = true, selected = false)))))
    }

    // --- the spec, independently --------------------------------------------------------

    private fun assertSpecValid(fields: Map<String, Any?>) {
        assertEquals(setOf("t", "v", "castId", "tracks"), fields.keys)
        assertEquals("audioTracks", fields["t"])
        assertEquals(2, fields["v"])
        @Suppress("UNCHECKED_CAST")
        val tracks = fields["tracks"] as List<Map<String, Any?>>
        assertTrue(tracks.size in 1..16)
        var selected = 0
        tracks.forEachIndexed { position, entry ->
            assertEquals(setOf("index", "lang", "name", "mime", "ch", "ok", "sel"), entry.keys)
            assertEquals(position, entry["index"])
            val lang = entry["lang"] as String
            assertTrue(lang, lang.length in 1..35 && lang.all { it.isLetterOrDigit() && it.code < 0x80 || it == '-' })
            val name = entry["name"] as String
            if (name.isNotEmpty()) {
                assertTrue(name.codePointCount(0, name.length) <= 60)
                assertEquals(name, phoneNormalizedLabel(name, 60))
            }
            val mime = entry["mime"] as String
            assertTrue(mime.length in 1..64 && mime.all { it.code in 0x20..0x7e })
            val ch = entry["ch"] as Int
            assertTrue(ch in 0..32)
            assertTrue(entry["ok"] is Boolean)
            if (entry["sel"] as Boolean) selected++
        }
        assertTrue(selected <= 1)
    }

    /** `ControlProtocolV2.normalizedLabel` on the phone, transcribed: the value the phone compares against. */
    private fun phoneNormalizedLabel(value: String, maximum: Int): String? {
        val normalized = StringBuilder()
        var whitespacePending = false
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            index += Character.charCount(codePoint)
            if (Character.getType(codePoint) == Character.FORMAT.toInt()) continue
            if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
                if (normalized.isNotEmpty()) whitespacePending = true
                continue
            }
            if (Character.isISOControl(codePoint)) continue
            if (whitespacePending) normalized.append(' ')
            normalized.appendCodePoint(codePoint)
            whitespacePending = false
        }
        val compact = normalized.toString()
        if (compact.isEmpty()) return null
        val end = compact.offsetByCodePoints(0, compact.codePointCount(0, compact.length).coerceAtMost(maximum))
        return compact.substring(0, end)
    }

    @Test fun thePhonesNormaliserIsTheOneTheReceiverChecksAgainst() {
        listOf("a  b", " lead", "trail ", "x\u200By", "\u0007bell").forEach {
            assertEquals(phoneNormalizedLabel(it, 60) ?: "", normalizeLabel(it, 60))
        }
        assertNull(phoneNormalizedLabel("   ", 60))
    }

    /**
     * Compact JSON in each map's own key order — the platform org.json's output for these
     * values, which contain no character it would escape except `/` (see the device test).
     */
    private fun orderedJson(value: Any?): String = when (value) {
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (k, v) -> "\"$k\":${orderedJson(v)}" }
        is List<*> -> value.joinToString(",", "[", "]") { orderedJson(it) }
        is String -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        else -> value.toString()
    }

    /** A parsed JSON value as plain Kotlin collections, so two parses compare by value. */
    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is JSONArray -> List(value.length()) { plain(value.get(it)) }
        else -> value
    }

    private fun track(
        index: Int,
        language: String?,
        label: String?,
        mime: String?,
        channels: Int,
        supported: Boolean,
        selected: Boolean,
    ) = AudioTrackInfo(index, 0, index, language, label, mime, channels, supported, selected)

    private companion object {
        const val FIXTURE = """{"t":"audioTracks","v":2,"castId":"MDEyMzQ1Njc4OWFiY2RlZg","tracks":[{"index":0,"lang":"hi","name":"","mime":"audio/eac3","ch":6,"ok":true,"sel":true},{"index":1,"lang":"en","name":"Director's commentary","mime":"audio/mp4a-latm","ch":2,"ok":true,"sel":false},{"index":2,"lang":"und","name":"","mime":"audio/vnd.dts","ch":6,"ok":false,"sel":false}]}"""
    }
}

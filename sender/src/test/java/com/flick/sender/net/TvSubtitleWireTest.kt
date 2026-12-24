package com.flick.sender.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The TV subtitle routes' bodies against tv-subtitle-search.md §3. Asserted as parsed
 * structure: the JVM org.json does not keep key order, the platform one does.
 */
class TvSubtitleWireTest {

    @Test fun languageResolutionPrefersAnExactCodeThenThePrimarySubtagThenEnglish() {
        val resolve = OpenSubtitlesSearchPolicy::resolveLanguage
        assertEquals(OpenSubtitlesLanguage.PORTUGUESE_BRAZIL, resolve("pt-br"))
        assertEquals(OpenSubtitlesLanguage.PORTUGUESE_BRAZIL, resolve("PT-BR"))
        assertEquals(OpenSubtitlesLanguage.CHINESE_TRADITIONAL, resolve("zh-TW"))
        assertEquals(OpenSubtitlesLanguage.ENGLISH, resolve("en-US"))
        assertEquals(OpenSubtitlesLanguage.FRENCH, resolve("fr-CA"))
        assertEquals(OpenSubtitlesLanguage.SPANISH, resolve("es-419"))
        assertEquals(OpenSubtitlesLanguage.GERMAN, resolve("de"))
        assertEquals(OpenSubtitlesLanguage.AZERBAIJANI, resolve("az-AZ"))
        // No code is a bare "pt" or "zh": the primary subtag names nothing, so the default.
        assertEquals(OpenSubtitlesLanguage.ENGLISH, resolve("pt"))
        assertEquals(OpenSubtitlesLanguage.ENGLISH, resolve("zh-Hant-HK"))
        assertEquals(OpenSubtitlesLanguage.ENGLISH, resolve("xx-YY"))
    }

    @Test fun aMalformedTagCountsAsNoTag() {
        val resolve = OpenSubtitlesSearchPolicy::resolveLanguage
        for (tag in listOf(null, "", "fr_CA", "fr CA", "fr;", "é", "f".repeat(36), "fr\u0000")) {
            assertEquals(tag.toString(), OpenSubtitlesSearchPolicy.DefaultLanguage, resolve(tag))
        }
        assertEquals(OpenSubtitlesLanguage.FRENCH, resolve("fr-" + "a".repeat(32)))
    }

    @Test fun exactCodeLookupIgnoresCaseAndNothingElse() {
        assertEquals(OpenSubtitlesLanguage.ENGLISH, OpenSubtitlesSearchPolicy.languageOfCode("EN"))
        assertEquals(null, OpenSubtitlesSearchPolicy.languageOfCode("en-US"))
        assertEquals(null, OpenSubtitlesSearchPolicy.languageOfCode(null))
    }

    @Test fun theContractsSearchExampleRoundTrips() {
        val body = TvSubtitleWire.found(
            lang = "en",
            query = "Dune Part Two",
            languages = listOf(TvSubtitleLanguage("ab", "Abkhazian"), TvSubtitleLanguage("en", "English")),
            results = listOf(
                OnlineSubtitle(
                    fileId = 7483920,
                    fileName = "Dune.Part.Two.2024.2160p.WEB-DL.srt",
                    language = "en",
                    release = "ignored",
                    downloads = 182345,
                    hashMatch = true,
                    trusted = true,
                    featureTitle = "Dune: Part Two",
                    featureYear = 2024,
                ),
            ),
        )
        val expected = JSONObject(
            """{"v":1,"status":"ok","lang":"en","query":"Dune Part Two",
             "languages":[{"code":"ab","name":"Abkhazian"},{"code":"en","name":"English"}],
             "results":[{"id":"7483920","name":"Dune.Part.Two.2024.2160p.WEB-DL.srt","lang":"en",
               "match":true,"trusted":true,"sdh":false,"machine":false,"forced":false,
               "downloads":182345,"work":"Dune: Part Two","year":2024}]}""",
        )
        assertSameJson(expected, JSONObject(body))
    }

    @Test fun unknownOptionalFieldsAreOmittedAndFlagsMapAsTheContractSays() {
        val body = JSONObject(
            TvSubtitleWire.found(
                lang = "fr",
                query = null,
                languages = emptyList(),
                results = listOf(
                    OnlineSubtitle(
                        fileId = 12,
                        fileName = "a.srt",
                        language = null,
                        release = "",
                        downloads = -4,
                        aiTranslated = true,
                        hearingImpaired = true,
                        foreignPartsOnly = true,
                        featureParentTitle = "Show",
                        featureTitle = "Episode name",
                        season = 2,
                        episode = 1,
                    ),
                ),
            ),
        )
        assertFalse(body.has("query"))
        val row = body.getJSONArray("results").getJSONObject(0)
        assertEquals(
            setOf("id", "name", "lang", "match", "trusted", "sdh", "machine", "forced", "downloads", "work", "season", "episode"),
            keysOf(row),
        )
        assertEquals("fr", row.getString("lang"))
        assertTrue(row.getBoolean("machine"))
        assertTrue(row.getBoolean("sdh"))
        assertTrue(row.getBoolean("forced"))
        assertEquals(0, row.getInt("downloads"))
        assertEquals("Show", row.getString("work"))
        assertEquals(2, row.getInt("season"))
        assertEquals(1, row.getInt("episode"))
    }

    @Test fun namesAreCanonicalLabelsCappedAt200CodePointsAndSurviveEscaping() {
        val hostile = "a/b\"c\\d\u0007e\u200Bf  g\n" + "😀".repeat(300)
        val row = JSONObject(
            TvSubtitleWire.found("en", null, emptyList(), listOf(subtitle(1, hostile))),
        ).getJSONArray("results").getJSONObject(0)
        val name = row.getString("name")
        assertEquals(ControlProtocolV2.normalizedLabel(hostile, 200), name)
        assertEquals(200, name.codePointCount(0, name.length))
        assertTrue(name.startsWith("a/b\"c\\def g "))
    }

    @Test fun atMostThirtyResultsAndTheBodyStaysUnder64KiB() {
        // The widest row the caps allow: four-byte name and work at 200 code points each.
        val many = (1L..40L).map {
            subtitle(it, "😀".repeat(300)).copy(featureTitle = "😀".repeat(300), featureYear = 2024)
        }
        val body = TvSubtitleWire.found("en", "q", languagesLikeThePhone(), many)
        assertTrue(body.toByteArray(Charsets.UTF_8).size <= TvSubtitleWire.MAX_BODY_BYTES)
        val results = JSONObject(body).getJSONArray("results")
        assertEquals(30, results.length())
        assertEquals("1", results.getJSONObject(0).getString("id"))
    }

    @Test fun failureAndAttachedBodiesCarryOnlyTheirFields() {
        for (status in TvSubtitleStatus.entries) {
            assertSameJson(
                JSONObject().put("v", 1).put("status", status.wire),
                JSONObject(TvSubtitleWire.failure(status)),
            )
        }
        assertSameJson(
            JSONObject("""{"v":1,"status":"attached","label":"English","left":17}"""),
            JSONObject(TvSubtitleWire.attached("English", 17)),
        )
        assertSameJson(
            JSONObject("""{"v":1,"status":"attached"}"""),
            JSONObject(TvSubtitleWire.attached(null, null)),
        )
    }

    @Test fun everyOutcomeArmMapsToItsContractStatus() {
        assertEquals("ok", TvSubtitleStatus.of(SubtitleSearchOutcome.Found(emptyList())).wire)
        assertEquals("no_key", TvSubtitleStatus.of(SubtitleSearchOutcome.NoKey).wire)
        assertEquals("offline", TvSubtitleStatus.of(SubtitleSearchOutcome.Offline).wire)
        assertEquals("bad_key", TvSubtitleStatus.of(SubtitleSearchOutcome.BadKey).wire)
        assertEquals("rate", TvSubtitleStatus.of(SubtitleSearchOutcome.RateLimited).wire)
        assertEquals("unavailable", TvSubtitleStatus.of(SubtitleSearchOutcome.Unavailable).wire)

        val fetch = mapOf(
            SubtitleFetchOutcome.NoKey to "no_key",
            SubtitleFetchOutcome.Offline to "offline",
            SubtitleFetchOutcome.BadKey to "bad_key",
            SubtitleFetchOutcome.RateLimited to "rate",
            SubtitleFetchOutcome.QuotaSpent to "quota",
            SubtitleFetchOutcome.LinkRejected to "link",
            SubtitleFetchOutcome.TooLarge to "too_large",
            SubtitleFetchOutcome.NotSaved to "not_saved",
            SubtitleFetchOutcome.Unreadable to "unreadable",
            SubtitleFetchOutcome.Unavailable to "unavailable",
        )
        fetch.forEach { (outcome, wire) -> assertEquals(wire, TvSubtitleStatus.of(outcome).wire) }
        // Ready is the one arm a JVM cannot build (it holds a Uri); the broker test covers it.
    }

    @Test fun idsAreDecimalFileIdsOnly() {
        assertEquals(7483920L, TvSubtitleBroker.parseId("7483920"))
        for (bad in listOf(null, "", "0", "-1", "+1", "1e3", " 1", "0x10", "99999999999999999999", "١٢")) {
            assertEquals(bad.toString(), null, TvSubtitleBroker.parseId(bad))
        }
    }

    private fun languagesLikeThePhone() =
        OpenSubtitlesLanguage.entries.map { TvSubtitleLanguage(it.code, it.name.lowercase()) }

    private fun subtitle(id: Long, name: String) =
        OnlineSubtitle(fileId = id, fileName = name, language = "en", release = "", downloads = 1)

    companion object {
        fun keysOf(json: JSONObject): Set<String> = json.keys().asSequence().toSet()

        fun assertSameJson(expected: Any?, actual: Any?) {
            when (expected) {
                is JSONObject -> {
                    assertTrue("$actual is not an object", actual is JSONObject)
                    actual as JSONObject
                    assertEquals(keysOf(expected), keysOf(actual))
                    keysOf(expected).forEach { assertSameJson(expected.get(it), actual.get(it)) }
                }
                is JSONArray -> {
                    assertTrue("$actual is not an array", actual is JSONArray)
                    actual as JSONArray
                    assertEquals(expected.length(), actual.length())
                    for (i in 0 until expected.length()) assertSameJson(expected.get(i), actual.get(i))
                }
                else -> assertEquals(expected, actual)
            }
        }
    }
}

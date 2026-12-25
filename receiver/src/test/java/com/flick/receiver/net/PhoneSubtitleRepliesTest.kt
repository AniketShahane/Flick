package com.flick.receiver.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSubtitleRepliesTest {

    private fun search(body: String) = PhoneSubtitleReplies.parseSearch(body.toByteArray(Charsets.UTF_8))
    private fun fetch(body: String) = PhoneSubtitleReplies.parseFetch(body.toByteArray(Charsets.UTF_8))
    private fun searchFailure(body: String) = (search(body) as PhoneSearchReply.Failed).reason
    private fun fetchFailure(body: String) = (fetch(body) as PhoneFetchReply.Failed).reason

    @Test
    fun theContractSearchExampleParsesVerbatim() {
        val reply = search(
            """{"v":1,"status":"ok","lang":"en","query":"Dune Part Two",
 "languages":[{"code":"ab","name":"Abkhazian"},{"code":"en","name":"English"}],
 "results":[{"id":"7483920","name":"Dune.Part.Two.2024.2160p.WEB-DL.srt","lang":"en",
   "match":true,"trusted":true,"sdh":false,"machine":false,"forced":false,
   "downloads":182345,"work":"Dune: Part Two","year":2024}]}""",
        ) as PhoneSearchReply.Ok
        assertEquals("en", reply.lang)
        assertEquals("Dune Part Two", reply.query)
        assertEquals(
            listOf(OnlineSubtitleLanguage("ab", "Abkhazian"), OnlineSubtitleLanguage("en", "English")),
            reply.languages,
        )
        assertEquals(
            listOf(
                OnlineSubtitleResult(
                    id = "7483920", name = "Dune.Part.Two.2024.2160p.WEB-DL.srt", lang = "en",
                    match = true, trusted = true, sdh = false, machine = false, forced = false,
                    downloads = 182345, work = "Dune: Part Two", year = 2024, season = null, episode = null,
                ),
            ),
            reply.results,
        )
    }

    @Test
    fun theContractFetchExampleParsesVerbatim() {
        assertEquals(
            PhoneFetchReply.Attached(label = "English", left = 17),
            fetch("""{"v":1,"status":"attached","label":"English","left":17}"""),
        )
        assertEquals(PhoneFetchReply.Attached(null, null), fetch("""{"v":1,"status":"attached"}"""))
    }

    @Test
    fun everyFailureCodeMapsOneToOne() {
        val codes = mapOf(
            "no_key" to OnlineSubtitleFailure.NoKey, "offline" to OnlineSubtitleFailure.Offline,
            "bad_key" to OnlineSubtitleFailure.BadKey, "rate" to OnlineSubtitleFailure.Rate,
            "quota" to OnlineSubtitleFailure.Quota, "link" to OnlineSubtitleFailure.Link,
            "too_large" to OnlineSubtitleFailure.TooLarge, "not_saved" to OnlineSubtitleFailure.NotSaved,
            "unreadable" to OnlineSubtitleFailure.Unreadable, "unknown_id" to OnlineSubtitleFailure.UnknownId,
            "busy" to OnlineSubtitleFailure.Busy, "stale" to OnlineSubtitleFailure.Stale,
            "unavailable" to OnlineSubtitleFailure.Unavailable,
        )
        for ((wire, reason) in codes) {
            assertEquals(wire, reason, fetchFailure("""{"v":1,"status":"$wire"}"""))
            assertEquals(wire, reason, searchFailure("""{"v":1,"status":"$wire"}"""))
        }
    }

    @Test
    fun anUnknownStatusOrVersionIsUnavailable() {
        assertEquals(OnlineSubtitleFailure.Unavailable, searchFailure("""{"v":1,"status":"teapot"}"""))
        assertEquals(OnlineSubtitleFailure.Unavailable, fetchFailure("""{"v":1,"status":"teapot"}"""))
        assertEquals(OnlineSubtitleFailure.Unavailable, searchFailure("""{"v":2,"status":"ok","lang":"en","results":[]}"""))
        assertEquals(OnlineSubtitleFailure.Unavailable, fetchFailure("""{"v":2,"status":"attached"}"""))
        assertEquals(OnlineSubtitleFailure.Unavailable, fetchFailure("""{"status":"attached"}"""))
        assertEquals(OnlineSubtitleFailure.Unavailable, fetchFailure("""{"v":"1","status":"attached"}"""))
        assertEquals(OnlineSubtitleFailure.Unavailable, fetchFailure("""{"v":1.0,"status":"attached"}"""))
    }

    @Test
    fun oneRoutesSuccessIsNoSuccessOnTheOther() {
        assertEquals(OnlineSubtitleFailure.Unavailable, searchFailure("""{"v":1,"status":"attached"}"""))
        assertEquals(OnlineSubtitleFailure.Unavailable, fetchFailure("""{"v":1,"status":"ok","lang":"en","results":[]}"""))
    }

    @Test
    fun unknownFieldsAreIgnoredAndNullReadsAsAbsent() {
        val reply = search(
            """{"v":1,"status":"ok","lang":"en","extra":{"nested":[1,2]},"languages":[{"code":"en","name":"English","flag":"x"}],
               "results":[{"id":"1","name":"A.srt","rating":9.5,"work":null,"year":null,"hearing":true}]}""",
        ) as PhoneSearchReply.Ok
        assertNull(reply.query)
        val result = reply.results.single()
        assertNull(result.work)
        assertNull(result.year)
        assertEquals(false, result.match)
        assertEquals(PhoneFetchReply.Attached("English", null), fetch("""{"v":1,"status":"attached","label":"English","new":true}"""))
    }

    @Test
    fun aKnownFieldOfTheWrongTypeFailsTheWholeBody() {
        val bad = listOf(
            """{"v":1,"status":"ok","lang":1,"results":[]}""",
            """{"v":1,"status":"ok","lang":"en","results":{}}""",
            """{"v":1,"status":"ok","lang":"en"}""",
            """{"v":1,"status":"ok","lang":"en","query":5,"results":[]}""",
            """{"v":1,"status":"ok","lang":"en","languages":{},"results":[]}""",
            """{"v":1,"status":"ok","lang":"en","languages":[{"code":"en"}],"results":[]}""",
            """{"v":1,"status":"ok","lang":"en","languages":[{"code":"e n","name":"x"}],"results":[]}""",
            """{"v":1,"status":"ok","lang":"en","results":["x"]}""",
            """{"v":1,"status":"ok","lang":"en","results":[{"id":7,"name":"a"}]}""",
            """{"v":1,"status":"ok","lang":"en","results":[{"id":"7a","name":"a"}]}""",
            """{"v":1,"status":"ok","lang":"en","results":[{"id":"7"}]}""",
            """{"v":1,"status":"ok","lang":"en","results":[{"id":"7","name":"a","match":"yes"}]}""",
            """{"v":1,"status":"ok","lang":"en","results":[{"id":"7","name":"a","downloads":"9"}]}""",
            """{"v":1,"status":"ok","lang":"en","results":[{"id":"7","name":"a","downloads":-1}]}""",
            """{"v":1,"status":"ok","lang":"en","results":[{"id":"7","name":"a","year":2024.5}]}""",
            """{"v":1,"status":"ok","lang":"en","results":[{"id":"7","name":"a","season":"2"}]}""",
            """{"v":1,"status":5}""",
        )
        bad.forEach { assertEquals(it, OnlineSubtitleFailure.Unavailable, searchFailure(it)) }
        assertEquals(OnlineSubtitleFailure.Unavailable, fetchFailure("""{"v":1,"status":"attached","label":3}"""))
        assertEquals(OnlineSubtitleFailure.Unavailable, fetchFailure("""{"v":1,"status":"attached","left":"17"}"""))
    }

    @Test
    fun nonObjectsInvalidJsonAndInvalidUtf8AreUnavailable() {
        listOf("[]", "\"ok\"", "1", "", "{", """{"v":1,"status":"ok"} x""", """{"v":1,"v":1,"status":"busy"}""").forEach {
            assertEquals(it, OnlineSubtitleFailure.Unavailable, searchFailure(it))
        }
        val invalid = byteArrayOf('{'.code.toByte(), '"'.code.toByte(), 0xC3.toByte(), 0x28, '"'.code.toByte(), ':'.code.toByte(), '1'.code.toByte(), '}'.code.toByte())
        assertEquals(PhoneSearchReply.Failed(OnlineSubtitleFailure.Unavailable), PhoneSubtitleReplies.parseSearch(invalid))
    }

    @Test
    fun aBodyPastSixtyFourKibIsUnavailableEvenIfValid() {
        val padding = " ".repeat(PhoneSubtitleReplies.MAX_BODY_BYTES)
        assertEquals(OnlineSubtitleFailure.Unavailable, fetchFailure("""{"v":1,"status":"attached"}$padding"""))
        val exact = """{"v":1,"status":"attached"}""".let { it + " ".repeat(PhoneSubtitleReplies.MAX_BODY_BYTES - it.length) }
        assertTrue(fetch(exact) is PhoneFetchReply.Attached)
    }

    @Test
    fun resultsAreCappedAtThirtyAndNamesAreCleaned() {
        val many = (1..40).joinToString(",") { """{"id":"$it","name":"N$it"}""" }
        val reply = search("""{"v":1,"status":"ok","lang":"en","results":[$many]}""") as PhoneSearchReply.Ok
        assertEquals(30, reply.results.size)
        assertEquals("1", reply.results.first().id)

        val long = "x".repeat(300)
        val cleaned = search("""{"v":1,"status":"ok","lang":"en","results":[{"id":"1","name":"a\nb\u0007c$long","season":2,"episode":1}]}""") as PhoneSearchReply.Ok
        val result = cleaned.results.single()
        assertEquals(200, result.name.codePointCount(0, result.name.length))
        assertTrue(result.name.startsWith("a b c"))
        assertEquals(2, result.season)
        assertEquals(1, result.episode)
    }

    @Test
    fun theTransportIsReadBeforeTheBody() {
        assertEquals(
            PhoneSearchReply.Failed(OnlineSubtitleFailure.PhoneTooOld),
            PhoneSubtitleReplies.search(PhoneHttpOutcome.Answered(404, null)),
        )
        assertEquals(
            PhoneFetchReply.Failed(OnlineSubtitleFailure.Unreachable),
            PhoneSubtitleReplies.fetch(PhoneHttpOutcome.Unreachable),
        )
        listOf(302, 403, 500, 503).forEach { status ->
            assertEquals(
                PhoneSearchReply.Failed(OnlineSubtitleFailure.Unavailable),
                PhoneSubtitleReplies.search(PhoneHttpOutcome.Answered(status, null)),
            )
        }
    }
}

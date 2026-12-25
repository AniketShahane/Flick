package com.flick.receiver.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneSubtitleRoutesTest {
    private val token = "AbCdEfGhIjKlMnOpQrSt_-"
    private val media = "http://192.168.1.20:8080/v/$token"

    @Test
    fun buildsTheExactRoutesFromTheCanonicalMediaUrl() {
        val routes = PhoneSubtitleRoutes.fromMediaUrl(media)!!
        assertEquals("http://192.168.1.20:8080/o/$token/search?lang=en-US", routes.search("en-US"))
        assertEquals("http://192.168.1.20:8080/o/$token/search?lang=pt-br", routes.search("pt-br"))
        assertEquals("http://192.168.1.20:8080/o/$token/fetch?id=7483920", routes.fetch("7483920"))
    }

    @Test
    fun aMalformedLanguageIsLeftOutAndABadIdBuildsNothing() {
        val routes = PhoneSubtitleRoutes.fromMediaUrl(media)!!
        listOf(null, "", "en_US", "en US", "en&x=1", "é", "a".repeat(36)).forEach {
            assertEquals(it.toString(), "http://192.168.1.20:8080/o/$token/search", routes.search(it))
        }
        listOf("", "12a", "-1", "1 2", "1".repeat(19), "../x").forEach { assertNull(it, routes.fetch(it)) }
    }

    @Test
    fun acceptsOnlyTheCanonicalMediaShape() {
        val refused = listOf(
            null,
            "",
            "https://192.168.1.20:8080/v/$token",
            "http://192.168.1.20:8081/v/$token",
            "http://192.168.1.20/v/$token",
            "http://8.8.8.8:8080/v/$token",
            "http://phone.local:8080/v/$token",
            "http://192.168.1.20:8080/s/$token",
            "http://192.168.1.20:8080/v/${token}x",
            "http://192.168.1.20:8080/v/$token?x=1",
            "http://192.168.1.20:8080/v/$token#f",
            "http://u@192.168.1.20:8080/v/$token",
            "http://192.168.1.20:8080/v/AbCdEfGhIjKlMnOpQrS%41_-",
            "http://192.168.1.20:8080/o/$token/search",
        )
        refused.forEach { assertNull(it.toString(), PhoneSubtitleRoutes.fromMediaUrl(it)) }
    }

    @Test
    fun theClientAsksNothingForARefusedUrl() = kotlinx.coroutines.runBlocking {
        var asked = 0
        val client = PhoneSubtitleClient { _, _ -> asked++; PhoneHttpOutcome.Unreachable }
        assertEquals(PhoneSearchReply.Failed(OnlineSubtitleFailure.Unavailable), client.search("http://8.8.8.8:8080/v/$token", "en"))
        assertEquals(PhoneFetchReply.Failed(OnlineSubtitleFailure.Unavailable), client.fetch(media, "x"))
        assertEquals(0, asked)
        val urls = mutableListOf<Pair<String, Boolean>>()
        val recording = PhoneSubtitleClient { url, post -> urls += url to post; PhoneHttpOutcome.Answered(404, null) }
        recording.search(media, "en")
        recording.fetch(media, "42")
        assertEquals(
            listOf(
                "http://192.168.1.20:8080/o/$token/search?lang=en" to false,
                "http://192.168.1.20:8080/o/$token/fetch?id=42" to true,
            ),
            urls,
        )
    }
}

package com.flick.sender.logs.upload

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** The real Ktor CIO client against a loopback server: no redirect is followed, headers and bodies travel whole. */
class KtorTransportTest {

    private lateinit var server: EmbeddedServer<*, *>
    private var port = 0
    @Volatile private var seen: String? = null
    @Volatile private var redirectedTo = false

    @Before fun setUp() {
        server = embeddedServer(CIO, environment = applicationEnvironment { }, configure = {
            connector {
                host = LOOPBACK
                port = 0
            }
        }) {
            routing {
                put("/echo") {
                    seen = "${call.request.headers["Authorization"]}|${call.request.headers["User-Agent"]}|" +
                        "${call.request.headers["Content-Type"]}|${call.receiveText()}"
                    call.response.headers.append("GitHub-Authentication-Token-Expiration", "2027-12-28 19:00:00 UTC")
                    call.respondText("""{"ok":true}""", ContentType.Application.Json, HttpStatusCode.Created)
                }
                get("/moved") { call.respondRedirect("/elsewhere") }
                get("/elsewhere") {
                    redirectedTo = true
                    call.respondText("{}")
                }
                get("/big") { call.respondText("x".repeat(KtorTransport.MAX_BODY * 2)) }
            }
        }
        server.start(false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
    }

    @After fun tearDown() {
        server.stop(0, 0)
    }

    private val transport = KtorTransport(requireHttps = false, timeoutMs = 10_000)

    private fun url(path: String) = "http://$LOOPBACK:$port$path"

    @Test fun aPutCarriesItsHeadersAndBody() = runBlocking {
        val reply = transport.send(
            HttpRequest("PUT", url("/echo"), listOf("Authorization" to "Bearer t", "User-Agent" to "Flick/1"), """{"a":1}"""),
        )
        assertEquals(201, reply.status)
        assertEquals("""{"ok":true}""", reply.body)
        assertEquals("2027-12-28 19:00:00 UTC", reply.headers[GitHubApi.EXPIRY_HEADER])
        val sent = seen!!.split('|')
        assertEquals("Bearer t", sent[0])
        assertEquals("Flick/1", sent[1])
        assertTrue(sent[2], sent[2].startsWith("application/json"))
        assertEquals("""{"a":1}""", sent[3])
    }

    @Test fun aRedirectIsReturnedNotFollowed() = runBlocking {
        val reply = transport.send(HttpRequest("GET", url("/moved"), emptyList(), null))
        assertEquals(302, reply.status)
        assertTrue("the redirect was followed", !redirectedTo)
    }

    @Test fun anAnswerIsReadOnlyToItsCap() = runBlocking {
        assertEquals(KtorTransport.MAX_BODY, transport.send(HttpRequest("GET", url("/big"), emptyList(), null)).body.length)
    }

    @Test fun plainHttpIsRefusedOutsideTests() = runBlocking {
        try {
            KtorTransport().send(HttpRequest("GET", url("/elsewhere"), emptyList(), null))
            fail("plain http was sent")
        } catch (_: IOException) {
        }
        assertTrue(!redirectedTo)
    }

    @Test fun noServerIsAnIOException() = runBlocking {
        server.stop(0, 0)
        try {
            transport.send(HttpRequest("GET", url("/echo"), emptyList(), null))
            fail("no exception")
        } catch (_: IOException) {
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}

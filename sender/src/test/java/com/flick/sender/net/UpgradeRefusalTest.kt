package com.flick.sender.net

import com.flick.sender.update.TvUpdateLink
import io.ktor.client.plugins.websocket.WebSocketException
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * The 404 check reads Ktor's message, so it is pinned here against the real client and a real
 * server: a Ktor upgrade that rewords the refusal fails this test instead of turning every
 * TV without `/update` or `/library` into a generic failure.
 */
class UpgradeRefusalTest {

    private lateinit var server: EmbeddedServer<*, *>
    private var port = 0

    @Before fun setUp() {
        server = embeddedServer(CIO, environment = applicationEnvironment { }, configure = {
            connector {
                host = LOOPBACK
                port = 0
            }
        }) {
            routing {
                get("/forbidden") { call.respond(HttpStatusCode.Forbidden) }
            }
        }
        server.start(false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
    }

    @After fun tearDown() {
        server.stop(0, 0)
    }

    @Test fun anUpgradeToAMissingRouteReadsAsNotFound() {
        assertTrue(refusal("/update").refusedAsNotFound())
        assertTrue(refusal("/library").refusedAsNotFound())
    }

    @Test fun anotherRefusedUpgradeDoesNot() {
        assertFalse(refusal("/forbidden").refusedAsNotFound())
    }

    private fun refusal(path: String): WebSocketException = runBlocking {
        val client = TvUpdateLink.newClient()
        try {
            withTimeout(10_000) { client.webSocketSession(host = LOOPBACK, port = port, path = path) }
            fail("the upgrade to $path was accepted")
            error("unreachable")
        } catch (e: WebSocketException) {
            e
        } finally {
            client.close()
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}

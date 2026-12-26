package com.flick.sender

import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.response.respondText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [mediaEngine] on a port it cannot bind fails that one start and nothing else. Ktor's CIO
 * engine runs its listener in a root coroutine that rethrows a failed bind, which on Android
 * ends the whole process unless the engine's context handles it.
 */
class MediaEngineBindTest {

    private val servers = CopyOnWriteArrayList<EmbeddedServer<*, *>>()

    @After fun tearDown() {
        servers.forEach { runCatching { it.stop(0, 300) } }
    }

    @Test fun aTakenPortFailsTheStartWithoutCrashingTheApp() {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught.add(error) }
        val taken = ServerSocket(0, 50, InetAddress.getByName(LOOPBACK))
        try {
            val refused = mediaEngine(LOOPBACK, taken.localPort, idleTimeoutSeconds = 30) { routing { } }
            servers.add(refused)
            val failure = runCatching { refused.start(false) }.exceptionOrNull()
            assertTrue("the start on a taken port did not fail: $failure", generateSequence(failure) { it.cause }.any { it is BindException })
            // The engine's own coroutine ends after the start has already failed.
            Thread.sleep(1_000)
            assertEquals(emptyList<Throwable>(), uncaught.toList())

            val next = mediaEngine(LOOPBACK, 0, idleTimeoutSeconds = 30) { routing { get("/") { call.respondText("ok") } } }
            servers.add(next)
            next.start(false)
            assertEquals(emptyList<Throwable>(), uncaught.toList())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            taken.close()
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}

package com.flick.sender

import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [mediaEngine] on a port it cannot bind fails that one start and nothing else. Ktor's CIO
 * engine runs its listener in a root coroutine that rethrows a failed bind, which on Android
 * ends the whole process unless the engine's context handles it, and the handler that does so
 * must not make anything else fatal.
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

    /**
     * The same handler is the one CIO gives every connection, so a coroutine that fails inside a
     * request must stay as harmless as it was under Ktor's own handler: logged, never fatal.
     */
    @Test fun aFailureInsideOneRequestDoesNotCrashTheApp() {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught.add(error) }
        try {
            val failed = CountDownLatch(1)
            val server = mediaEngine(LOOPBACK, 0, idleTimeoutSeconds = 30) {
                routing {
                    get("/") {
                        launch { failed.countDown(); throw IllegalStateException("a transfer failed") }
                        awaitCancellation()
                    }
                }
            }
            servers.add(server)
            server.start(false)
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            Socket().use { socket ->
                socket.connect(InetSocketAddress(LOOPBACK, port), 5_000)
                socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: $LOOPBACK:$port\r\n\r\n".toByteArray(Charsets.US_ASCII))
                assertTrue(failed.await(10, TimeUnit.SECONDS))
                Thread.sleep(500)
            }
            assertEquals(emptyList<Throwable>(), uncaught.toList())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}

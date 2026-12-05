package com.flick.sender

import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/**
 * The engine the media server runs on, against the one thing every cast does to it: the TV
 * fills its buffer and stops reading while the phone still has most of a film to send.
 *
 * These run the real Ktor artifact over real sockets, because the fault they guard was in
 * the library and invisible from this app's code: its socket writer retried a write the
 * kernel had refused without ever waiting, so a parked transfer burned a whole CPU core
 * (KTOR-9959). A dependency change that brings that back has to fail here, not on a phone.
 */
class MediaEngineBackpressureTest {

    private val servers = CopyOnWriteArrayList<EmbeddedServer<*, *>>()
    private val sockets = CopyOnWriteArrayList<Socket>()

    @After fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        servers.forEach { runCatching { it.stop(0, 300) } }
    }

    @Test fun aPlayerThatStopsReadingCostsNoCpu() {
        val cpuBefore = processCpuNanos()
        assumeTrue("this JVM has no process CPU clock", cpuBefore != null)
        val film = serve(FILM_BYTES)
        val player = open(film.port)
        readHead(player.getInputStream())
        read(player.getInputStream(), FIRST_BYTES)
        // Long enough for every buffer between the two ends to fill, so the measured window
        // is nothing but a writer with bytes in hand and nowhere to put them.
        Thread.sleep(SETTLE_MS)

        val start = processCpuNanos()!!
        Thread.sleep(STALL_MS)
        val burnedMs = (processCpuNanos()!! - start) / 1_000_000L

        // A spinning writer burns the whole window; a parked one a few milliseconds. Half
        // the window leaves room for a busy build machine without ever passing a spin.
        assertTrue("a parked transfer burned $burnedMs ms of CPU in $STALL_MS ms", burnedMs < STALL_MS / 2)
    }

    @Test fun theFilmArrivesWholeOnceThePlayerReadsOn() {
        val film = serve(FILM_BYTES)
        val player = open(film.port)
        readHead(player.getInputStream())
        val crc = CRC32()
        var got = read(player.getInputStream(), FIRST_BYTES, crc)
        Thread.sleep(SETTLE_MS)

        // Exactly the rest: the connection is kept alive, so there is no end of stream to read to.
        got += read(player.getInputStream(), FILM_BYTES - got, crc)

        assertEquals(FILM_BYTES, got)
        assertEquals(crcOf(FILM_BYTES), crc.value)
        assertTrue(film.transfers.single().done.await(END_WAIT_S, TimeUnit.SECONDS))
        assertEquals("completed", film.transfers.single().outcome)
    }

    @Test fun aPlayerThatSeeksAwayEndsItsTransfer() {
        val film = serve(FILM_BYTES)
        val player = open(film.port)
        readHead(player.getInputStream())
        read(player.getInputStream(), FIRST_BYTES)

        // A player that seeks drops the connection with bytes still unread, which Android
        // sends as a reset. Asked for outright, so every platform's close is that one.
        player.setSoLinger(true, 0)
        player.close()

        val transfer = film.transfers.single()
        assertTrue("the transfer outlived its player", transfer.done.await(END_WAIT_S, TimeUnit.SECONDS))
        assertNotEquals("completed", transfer.outcome)
    }

    @Test fun stoppingMidFilmEndsTheTransferAndThePortListensAgain() {
        val film = serve(FILM_BYTES)
        val player = open(film.port)
        readHead(player.getInputStream())
        read(player.getInputStream(), FIRST_BYTES)

        film.server.stop(0, 300)

        assertTrue("the transfer outlived its engine", film.transfers.single().done.await(END_WAIT_S, TimeUnit.SECONDS))
        // relisten(): the same port, at once, with the old connection still on the wire.
        val again = serve(SHORT_BYTES, port = film.port)
        val next = open(again.port)
        readHead(next.getInputStream())
        assertEquals(SHORT_BYTES, read(next.getInputStream(), SHORT_BYTES))
    }

    // --- The server, shaped as MediaHttpServer shapes it -----------------------------------

    private class Transfer {
        val done = CountDownLatch(1)
        @Volatile var outcome = "running"
    }

    private class Served(val server: EmbeddedServer<*, *>, val port: Int, val transfers: List<Transfer>)

    private class FilmBody(private val total: Long, private val transfer: Transfer) :
        OutgoingContent.WriteChannelContent() {
        override val contentLength: Long get() = total
        override val contentType: ContentType get() = ContentType.Application.OctetStream

        override suspend fun writeTo(channel: ByteWriteChannel) {
            try {
                withContext(Dispatchers.IO) {
                    val buffer = ByteArray(CHUNK_BYTES)
                    var sent = 0L
                    while (sent < total) {
                        val count = minOf(buffer.size.toLong(), total - sent).toInt()
                        fill(buffer, sent, count)
                        channel.writeFully(buffer, 0, count)
                        sent += count
                    }
                    channel.flush()
                }
                transfer.outcome = "completed"
            } catch (error: Throwable) {
                transfer.outcome = error.javaClass.simpleName
                throw error
            } finally {
                transfer.done.countDown()
            }
        }
    }

    private fun serve(bytes: Long, port: Int = 0): Served {
        val transfers = CopyOnWriteArrayList<Transfer>()
        val server = embeddedServer(
            CIO,
            environment = applicationEnvironment { },
            configure = {
                connector {
                    host = LOOPBACK
                    this.port = port
                }
                connectionIdleTimeoutSeconds = 30
                reuseAddress = true
            },
        ) {
            routing {
                get("/film") {
                    val transfer = Transfer().also(transfers::add)
                    call.respond(FilmBody(bytes, transfer))
                }
            }
        }
        server.start(false)
        servers.add(server)
        val bound = runBlocking { server.engine.resolvedConnectors().first().port }
        return Served(server, bound, transfers)
    }

    // --- The player: a plain socket that reads as much as it is told to and no more --------

    private fun open(port: Int): Socket {
        val socket = Socket()
        // Small on purpose, so a few megabytes are enough to fill the path.
        socket.receiveBufferSize = 64 * 1024
        socket.soTimeout = 20_000
        socket.connect(InetSocketAddress(LOOPBACK, port), 5_000)
        sockets.add(socket)
        socket.getOutputStream().apply {
            write("GET /film HTTP/1.1\r\nHost: $LOOPBACK:$port\r\n\r\n".toByteArray())
            flush()
        }
        return socket
    }

    private fun readHead(input: InputStream) {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            check(byte >= 0) { "connection closed inside the response head" }
            head.append(byte.toChar())
        }
        assertTrue(head.toString(), head.startsWith("HTTP/1.1 200"))
    }

    private fun read(input: InputStream, limit: Long, crc: CRC32? = null): Long {
        val buffer = ByteArray(64 * 1024)
        var got = 0L
        while (got < limit) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - got).toInt())
            if (count < 0) break
            crc?.update(buffer, 0, count)
            got += count
        }
        return got
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val CHUNK_BYTES = 256 * 1024
        const val FILM_BYTES = 48L * 1024 * 1024
        const val SHORT_BYTES = 1L * 1024 * 1024
        const val FIRST_BYTES = 1L * 1024 * 1024
        const val SETTLE_MS = 500L
        const val END_WAIT_S = 10L
        const val STALL_MS = 2_000L

        /** Position-dependent bytes, so a dropped, repeated or reordered chunk changes the sum. */
        fun fill(buffer: ByteArray, offset: Long, count: Int) {
            for (index in 0 until count) buffer[index] = (((offset + index) * 31L + 7L) and 0xFF).toByte()
        }

        fun crcOf(total: Long): Long {
            val crc = CRC32()
            val buffer = ByteArray(CHUNK_BYTES)
            var offset = 0L
            while (offset < total) {
                val count = minOf(buffer.size.toLong(), total - offset).toInt()
                fill(buffer, offset, count)
                crc.update(buffer, 0, count)
                offset += count
            }
            return crc.value
        }

        /**
         * CPU time of this whole process, or null where the JVM cannot say.
         *
         * By reflection because unit tests compile against the Android class library,
         * which has no `java.lang.management`; the JVM that runs them does.
         */
        fun processCpuNanos(): Long? = runCatching {
            val bean = Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getOperatingSystemMXBean").invoke(null)
            Class.forName("com.sun.management.OperatingSystemMXBean")
                .getMethod("getProcessCpuTime").invoke(bean) as Long
        }.getOrNull()?.takeIf { it >= 0L }
    }
}

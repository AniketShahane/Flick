package com.flick.sender.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The bound on what the WebSocket engine may hold, against a TV that sends faster than the
 * phone reads.
 *
 * It runs the real Ktor client against a peer made of plain sockets, because the bound is the
 * library's to keep and it has stopped keeping it once already: from 3.2 its frame queues are
 * unbounded unless asked, and a peer that was once held back by TCP was instead read into
 * memory without limit. A dependency change that brings that back has to fail here.
 */
class FrameQueuesTest {

    private val client = HttpClient(CIO) { install(WebSockets) { boundFrameQueues() } }
    private val listeners = CopyOnWriteArrayList<ServerSocket>()
    private val accepted = CopyOnWriteArrayList<Socket>()

    @After fun tearDown() {
        client.close()
        accepted.forEach { runCatching { it.close() } }
        listeners.forEach { runCatching { it.close() } }
    }

    @Test fun aPeerThatOutrunsTheReaderIsHeldBackAndLosesNothing() = runBlocking {
        val written = AtomicLong()
        val port = flood(written)
        val session = client.webSocketSession("ws://127.0.0.1:$port/")

        val taken = settled(written)

        // What the two sockets' buffers and the engine's bounded queues hold, and no more.
        assertTrue("$taken frames were taken from a peer nobody was reading", taken < SPILL_FRAMES)
        withTimeout(WAIT_MS) {
            repeat(READ_ON_FRAMES) { due ->
                val frame = session.incoming.receive() as Frame.Text
                assertEquals(due.toLong(), frame.readText().substringBefore(':').toLong())
            }
        }
    }

    /**
     * The test above proves the bound on a client of its own. This reads the app's source for
     * the clients it cannot reach, coarse on purpose: it fails when a WebSocket client is
     * written, or left, without the bound.
     */
    @Test fun everyWebSocketClientInTheAppAsksForTheBound() {
        val clients = File(moduleDir, SOURCES).walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it to it.readText() }
            .filter { (_, text) -> INSTALL in text }
            .toList()
        assertTrue("found no WebSocket client under $SOURCES — this test is not reading the app", clients.isNotEmpty())
        clients.forEach { (file, text) ->
            assertEquals(
                "${file.name} installs WebSockets without boundFrameQueues(): Ktor's frame queues are " +
                    "unbounded unless asked, and a peer nobody is reading would be held in memory.",
                Regex(Regex.escape(INSTALL)).findAll(text).count(),
                Regex(Regex.escape(BOUND)).findAll(text).count(),
            )
        }
    }

    private val moduleDir: File by lazy {
        generateSequence(File("").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(it, File(it, MODULE)) }
            .firstOrNull { File(it, SOURCES).isDirectory }
            ?: throw AssertionError("cannot locate $MODULE/$SOURCES from ${File("").absolutePath}")
    }

    /** The count once it has stopped moving, or once the peer has sent everything it had. */
    private fun settled(written: AtomicLong): Long {
        var last = -1L
        var still = 0
        val deadline = System.nanoTime() + WAIT_MS * 1_000_000
        while (still < STILL_SAMPLES && last < FLOOD_FRAMES && System.nanoTime() < deadline) {
            Thread.sleep(SAMPLE_MS)
            val now = written.get()
            still = if (now == last) still + 1 else 0
            last = now
        }
        return last
    }

    /** A WebSocket peer that numbers its frames and writes them as fast as its socket takes them. */
    private fun flood(written: AtomicLong): Int {
        val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        listeners += listener
        thread(isDaemon = true) {
            runCatching {
                val socket = listener.accept()
                accepted += socket
                val request = StringBuilder()
                val input = socket.getInputStream()
                while (!request.endsWith("\r\n\r\n")) {
                    val next = input.read()
                    if (next < 0) return@runCatching
                    request.append(next.toChar())
                }
                val key = KEY.find(request)?.groupValues?.get(1) ?: return@runCatching
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + HANDSHAKE_GUID).toByteArray(Charsets.US_ASCII)),
                )
                val out = socket.getOutputStream()
                out.write(
                    (
                        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: $accept\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII),
                )
                while (written.get() < FLOOD_FRAMES) {
                    out.write(textFrame("${written.get()}:$FILLER"))
                    written.incrementAndGet()
                }
            }
        }
        return listener.localPort
    }

    /** One unmasked, final text frame with a 16-bit length. */
    private fun textFrame(text: String): ByteArray {
        val payload = text.toByteArray(Charsets.US_ASCII)
        return ByteArrayOutputStream(payload.size + 4).apply {
            write(0x81)
            write(126)
            write(payload.size shr 8)
            write(payload.size and 0xFF)
            write(payload)
        }.toByteArray()
    }

    private companion object {
        /** About 100 MB: enough that taking all of it cannot be mistaken for buffering. */
        const val FLOOD_FRAMES = 100_000L

        /** About 32 MB: far above any pair of loopback socket buffers, far below the flood. */
        const val SPILL_FRAMES = 32_000L
        const val READ_ON_FRAMES = 20_000
        const val WAIT_MS = 20_000L
        const val SAMPLE_MS = 250L
        const val STILL_SAMPLES = 4
        const val MODULE = "sender"
        const val SOURCES = "src/main/java/com/flick/sender"
        const val INSTALL = "install(WebSockets)"
        const val BOUND = "boundFrameQueues()"
        const val HANDSHAKE_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val KEY = Regex("(?i)sec-websocket-key: *(\\S+)")
        val FILLER = "x".repeat(1000)
    }
}

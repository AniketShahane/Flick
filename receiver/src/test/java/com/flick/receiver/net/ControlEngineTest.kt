package com.flick.receiver.net

import com.flick.receiver.library.verifyByPing
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.routing.Routing
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The engine both of the TV's sockets run on, `/control` and `/library`, built by
 * [controlEngine] exactly as it ships, against phones made of plain sockets.
 *
 * These run the real Ktor artifact because every behaviour pinned here belongs to the library
 * and has changed under this app before: Ktor 3.1.3's socket writer spun a core on a peer that
 * stopped reading (KTOR-9959), 3.2 made the frame queues unbounded and made a stop wait out its
 * whole grace period behind any open socket. A plain-socket peer, never a Ktor client, so a
 * fault on one side cannot be hidden by the same fault on the other.
 */
class ControlEngineTest {

    private val servers = CopyOnWriteArrayList<EmbeddedServer<*, *>>()
    private val sockets = CopyOnWriteArrayList<Socket>()

    @After fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        servers.forEach { server -> runCatching { runBlocking { server.stopControlEngine() } } }
    }

    @Test fun aPhoneThatStopsReadingCostsNoCpuAndHoldsBackTheSender() {
        assumeTrue("this JVM has no process CPU clock", processCpuNanos() != null)
        val sent = AtomicLong()
        val port = serve {
            webSocket("/feed") {
                while (true) {
                    send(Frame.Text(FILLER_8K))
                    sent.incrementAndGet()
                }
            }
        }
        val phone = open(port, "/feed")
        // Long enough for every buffer between the two ends to fill.
        Thread.sleep(SETTLE_MS)

        val sentBefore = sent.get()
        val start = processCpuNanos()!!
        Thread.sleep(STALL_MS)
        val burnedMs = (processCpuNanos()!! - start) / 1_000_000L

        // A spinning writer burns the whole window; a parked one a few milliseconds.
        assertTrue("a stalled phone cost $burnedMs ms of CPU in $STALL_MS ms", burnedMs < STALL_MS / 2)
        // The bounded queue makes `send` wait: nothing more is taken once the path is full.
        assertEquals("send kept accepting frames for a phone that stopped reading", sentBefore, sent.get())
        assertTrue("$sentBefore frames were queued for a phone that stopped reading", sentBefore * FILLER_8K.length < SPILL_BYTES)
        phone.close()
    }

    @Test fun aPhoneThatOutrunsTheReaderIsHeldBack() {
        val port = serve { webSocket("/control") { awaitCancellation() } }
        val phone = open(port, "/control")
        val written = AtomicLong()
        val frame = maskedFrame(OP_TEXT, ByteArray(1_000) { 'y'.code.toByte() })
        thread(isDaemon = true) {
            runCatching {
                val out = phone.getOutputStream()
                while (written.get() < FLOOD_FRAMES) {
                    out.write(frame)
                    written.incrementAndGet()
                }
            }
        }
        val taken = settled(written)
        assertTrue("$taken frames were taken from a phone nobody was reading", taken * 1_000L < SPILL_BYTES)
    }

    /**
     * A taken port fails the start and nothing else, so ControlServer can go on to the next port
     * of its ladder. Ktor's CIO engine runs its listener in a root coroutine that rethrows a failed
     * bind, which on Android ends the whole process unless the engine's context handles it.
     */
    @Test fun aTakenPortFailsTheStartWithoutCrashingTheApp() {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught.add(error) }
        val taken = ServerSocket(0, 50, InetAddress.getByName(LOOPBACK))
        try {
            val refused = controlEngine(LOOPBACK, taken.localPort) { routing { } }
            servers.add(refused)
            val failure = runCatching { runBlocking { refused.startSuspend(false) } }.exceptionOrNull()
            assertTrue("the start on a taken port did not fail: $failure", generateSequence(failure) { it.cause }.any { it is BindException })
            // The engine's own coroutine ends after the start has already failed.
            Thread.sleep(1_000)
            assertEquals(emptyList<Throwable>(), uncaught.toList())

            val next = serve { webSocket("/control") { } }
            assertTrue(next > 0)
            assertEquals(emptyList<Throwable>(), uncaught.toList())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            taken.close()
        }
    }

    /**
     * The handler that keeps a failed bind from ending the app is also the one CIO gives every
     * connection, so a coroutine that fails inside one socket must stay as harmless as it was
     * under Ktor's own handler: logged, never fatal.
     */
    @Test fun aFailureInsideOneSocketDoesNotCrashTheApp() {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught.add(error) }
        try {
            val failed = CountDownLatch(2)
            // One socket each: the first failure in a socket cancels the rest of it.
            val port = serve {
                webSocket("/control") {
                    launch { failed.countDown(); throw IllegalStateException("a feed failed") }
                    awaitCancellation()
                }
                webSocket("/library") {
                    launch { failed.countDown(); throw java.io.IOException("a write failed") }
                    awaitCancellation()
                }
            }
            open(port, "/control")
            open(port, "/library")
            assertTrue(failed.await(WAIT_S, TimeUnit.SECONDS))
            Thread.sleep(500)
            assertEquals(emptyList<Throwable>(), uncaught.toList())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test fun anOversizeFrameClosesTheSocket() {
        val received = LinkedBlockingQueue<Int>()
        val port = serve { tvSocket("/control") { for (frame in incoming) received.put((frame as Frame.Text).readText().length) } }
        val phone = open(port, "/control")
        val out = phone.getOutputStream()

        out.write(maskedFrame(OP_TEXT, ByteArray(CONTROL_MAX_FRAME_BYTES) { 'a'.code.toByte() }))
        assertEquals(CONTROL_MAX_FRAME_BYTES, received.poll(WAIT_S, TimeUnit.SECONDS))

        out.write(maskedFrame(OP_TEXT, ByteArray(CONTROL_MAX_FRAME_BYTES + 1) { 'b'.code.toByte() }))
        val input = phone.getInputStream()
        val close = readFrame(input)
        assertEquals(OP_CLOSE, close?.opcode)
        assertEquals(CloseReason.Codes.TOO_BIG.code.toInt(), close?.closeCode())
        assertNull("the socket outlived its oversize frame", readFrame(input))
        assertNull("an oversize frame reached the handler", received.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun anOversizeFramesCloseWaitsBehindAWriteInFlight() {
        val phone = refusedMidWrite(maskedFrame(OP_TEXT, ByteArray(CONTROL_MAX_FRAME_BYTES + 1) { 'b'.code.toByte() })).first
        assertAnsweredBehindTheWrite(phone, CloseReason.Codes.TOO_BIG)
    }

    @Test fun aProtocolViolationsCloseWaitsBehindAWriteInFlight() {
        val phone = refusedMidWrite(maskedFrame(OP_RESERVED, ByteArray(0))).first
        assertAnsweredBehindTheWrite(phone, CloseReason.Codes.PROTOCOL_ERROR)
    }

    @Test fun aRefusedFrameIsNotWaitedOnPastItsBound() {
        val sentAt = System.nanoTime()
        val (phone, ended) = refusedMidWrite(maskedFrame(OP_TEXT, ByteArray(CONTROL_MAX_FRAME_BYTES + 1) { 'b'.code.toByte() }))
        // The phone never reads, so the close can never be written.
        assertTrue("the session outlived its bound", ended.await(WAIT_S, TimeUnit.SECONDS))
        val heldMs = (System.nanoTime() - sentAt) / 1_000_000L
        assertTrue("the session ended after $heldMs ms, before its bound", heldMs >= REFUSAL_CLOSE_MS)
        assertNull("a cancelled socket still delivered a whole frame", runCatching { readFrame(phone.getInputStream()) }.getOrNull())
    }

    @Test fun theEngineAnswersPings() {
        val port = serve { webSocket("/control") { for (frame in incoming) Unit } }
        val phone = open(port, "/control")
        phone.getOutputStream().write(maskedFrame(OP_PING, "beat".toByteArray()))
        val pong = readFrame(phone.getInputStream())
        assertEquals(OP_PONG, pong?.opcode)
        assertEquals("beat", pong?.payload?.toString(Charsets.US_ASCII))
    }

    @Test fun aSessionPingerClosesOnAPhoneThatNeverAnswers() {
        val ended = CountDownLatch(1)
        val port = serve {
            webSocket("/library") {
                // As LibraryServer arms it once a phone is proven, with test-sized values.
                timeoutMillis = 400
                pingIntervalMillis = 300
                try {
                    for (frame in incoming) Unit
                } finally {
                    ended.countDown()
                }
            }
        }
        val phone = open(port, "/library")
        val input = phone.getInputStream()
        assertEquals(OP_PING, readFrame(input)?.opcode)
        // Never answered: the session ends by itself.
        assertTrue("an unanswered pinger never ended the session", ended.await(WAIT_S, TimeUnit.SECONDS))
    }

    @Test fun aPingTightenedOnALiveSessionClosesAPhoneThatNeverAnswers() {
        val ended = CountDownLatch(1)
        val verdict = AtomicReference<Boolean?>()
        val port = serve {
            tvSocket("/library") {
                // As LibraryServer arms a proven phone: nothing would be sent for a minute.
                timeoutMillis = 20_000
                pingIntervalMillis = 60_000
                launch { verdict.set(verifyByPing(300, 400, 60_000, 20_000)) }
                // Ended as LibraryServer ends a lost session. A handler that lets the timeout's
                // exception escape has its socket cancelled, and that cancel can beat Ktor's
                // writer to the 1011 it has queued.
                try {
                    while (incoming.receiveCatching().isSuccess) Unit
                } finally {
                    ended.countDown()
                    cancel()
                }
            }
        }
        val phone = open(port, "/library")
        val input = phone.getInputStream()
        val sentAt = System.nanoTime()
        assertEquals(OP_PING, readFrame(input)?.opcode)
        assertTrue("the tightened ping took the old interval", (System.nanoTime() - sentAt) / 1_000_000L < 5_000L)
        // Never answered: the session ends by itself, with the close LibraryClose reads as a ping timeout.
        assertTrue("an unanswered probe never ended the session", ended.await(WAIT_S, TimeUnit.SECONDS))
        var close: Received? = null
        while (true) {
            val frame = runCatching { readFrame(input) }.getOrNull() ?: break
            if (frame.opcode == OP_CLOSE) close = frame
        }
        assertEquals(CloseReason.Codes.INTERNAL_ERROR.code.toInt(), close?.closeCode())
        // Past the probe's own end: it never calls the closed session alive.
        Thread.sleep(1_000)
        assertTrue(verdict.get() != true)
    }

    @Test fun aSessionThePhoneClosesInsideTheProbeIsNotReportedAlive() {
        val verdict = AtomicReference<Boolean?>()
        val done = CountDownLatch(1)
        val port = serve {
            webSocket("/library") {
                timeoutMillis = 20_000
                pingIntervalMillis = 60_000
                launch {
                    try {
                        verdict.set(verifyByPing(300, 400, 60_000, 20_000))
                    } finally {
                        done.countDown()
                    }
                }
                for (frame in incoming) Unit
            }
        }
        val phone = open(port, "/library")
        assertEquals(OP_PING, readFrame(phone.getInputStream())?.opcode)
        // A normal close (1000) instead of the pong.
        phone.getOutputStream().write(maskedFrame(OP_CLOSE, byteArrayOf(0x03, 0xE8.toByte())))
        assertTrue("the probe outlived its session", done.await(WAIT_S, TimeUnit.SECONDS))
        assertTrue(verdict.get() != true)
    }

    @Test fun aPhoneThatAnswersOutlivesTheProbeAndThePingerGoesBackToItsMinute() {
        val probed = CountDownLatch(1)
        val live = AtomicReference<DefaultWebSocketServerSession?>()
        val port = serve {
            webSocket("/library") {
                live.set(this)
                timeoutMillis = 20_000
                pingIntervalMillis = 60_000
                launch {
                    assertTrue(verifyByPing(300, 400, 60_000, 20_000))
                    probed.countDown()
                }
                for (frame in incoming) Unit
            }
        }
        val phone = open(port, "/library")
        val pings = AtomicLong()
        val lastPingAt = AtomicLong()
        thread(isDaemon = true) {
            val input = phone.getInputStream()
            runCatching {
                while (true) {
                    val frame = readFrame(input) ?: break
                    if (frame.opcode == OP_PING) {
                        pings.incrementAndGet()
                        lastPingAt.set(System.nanoTime())
                        phone.getOutputStream().write(maskedFrame(OP_PONG, frame.payload))
                    }
                }
            }
        }
        assertTrue("the probe never finished", probed.await(WAIT_S, TimeUnit.SECONDS))
        assertTrue("the probe sent no ping", pings.get() >= 1)
        assertTrue("an answering phone was closed", live.get()!!.isActive)
        val afterProbe = pings.get()
        // At the probe's 300 ms four more would come; restored, the next is a minute away. One
        // sent as the values were put back may still be read after the count was taken.
        Thread.sleep(1_500)
        assertTrue("pings went on after the probe", pings.get() - afterProbe <= 1)
        assertTrue(live.get()!!.isActive)
        assertEquals(60_000L, live.get()!!.pingIntervalMillis)
        assertEquals(20_000L, live.get()!!.timeoutMillis)
    }

    @Test fun stoppingEndsALiveSessionPromptlyAndThePortListensAgain() {
        val session = AtomicReference<DefaultWebSocketServerSession?>()
        val ended = Job()
        val ticks = AtomicLong()
        val port = serve {
            webSocket("/control") {
                session.set(this)
                // A child of the session, as the state feed and heartbeat are.
                launch {
                    while (isActive) {
                        ticks.incrementAndGet()
                        delay(20)
                    }
                }
                try {
                    for (frame in incoming) Unit
                } finally {
                    ended.complete()
                }
            }
        }
        val phone = open(port, "/control")
        // A real phone answers a close with its own, as Ktor's client does.
        val frames = answeringReader(phone)
        val live = waitFor { session.get() }

        val tookMs = runBlocking {
            val startNs = System.nanoTime()
            handOffAndStop(live, ended)
            (System.nanoTime() - startNs) / 1_000_000L
        }

        assertTrue("a stop waited $tookMs ms behind a live session", tookMs < PROMPT_STOP_MS)
        assertTrue("the session outlived its engine", runBlocking { withTimeoutOrNull(WAIT_S * 1_000) { ended.join() } } != null)
        val close = frames.poll(WAIT_S, TimeUnit.SECONDS)
        assertEquals(OP_CLOSE, close?.opcode)
        assertEquals(CloseReason.Codes.GOING_AWAY.code.toInt(), close?.closeCode())
        assertEquals(END_OF_STREAM, frames.poll(WAIT_S, TimeUnit.SECONDS)?.opcode)
        val after = ticks.get()
        Thread.sleep(150)
        assertEquals("a session child outlived its engine", after, ticks.get())

        // relisten(): the same port, at once, with the old connection barely gone.
        servers.clear()
        val again = serve(port) { webSocket("/control") { for (frame in incoming) Unit } }
        assertEquals(port, again)
        val next = open(again, "/control")
        next.getOutputStream().write(maskedFrame(OP_PING, "again".toByteArray()))
        assertEquals(OP_PONG, readFrame(next.getInputStream())?.opcode)
    }

    /**
     * The race the answer closes: a `close()` that has returned has only reached the engine's
     * own buffers, so a stop right behind it could cut the frame off. A stop that waits for
     * the phone's answer cannot, however late the engine's writer gets a thread.
     */
    @Test fun aStopBehindAnAnsweredCloseAlwaysDeliversIt() {
        repeat(REPEAT_STOPS) { round ->
            servers.clear()
            val session = AtomicReference<DefaultWebSocketServerSession?>()
            val ended = Job()
            val port = serve {
                webSocket("/control") {
                    session.set(this)
                    try {
                        for (frame in incoming) Unit
                    } finally {
                        ended.complete()
                    }
                }
            }
            val frames = answeringReader(open(port, "/control"))
            val live = waitFor { session.get() }
            runBlocking { handOffAndStop(live, ended) }
            val close = frames.poll(WAIT_S, TimeUnit.SECONDS)
            assertEquals("round $round lost the close", OP_CLOSE, close?.opcode)
            assertEquals(CloseReason.Codes.GOING_AWAY.code.toInt(), close?.closeCode())
        }
    }

    @Test fun aPhoneThatNeverAnswersHoldsAStopForTheHandoffAtMost() {
        val session = AtomicReference<DefaultWebSocketServerSession?>()
        val ended = Job()
        val port = serve {
            webSocket("/control") {
                session.set(this)
                try {
                    for (frame in incoming) Unit
                } finally {
                    ended.complete()
                }
            }
        }
        // Reads, but never answers.
        val frames = LinkedBlockingQueue<Int>()
        val phone = open(port, "/control")
        thread(isDaemon = true) { runCatching { while (true) frames.put(readFrame(phone.getInputStream())?.opcode ?: break) } }
        val live = waitFor { session.get() }

        val tookMs = runBlocking {
            val startNs = System.nanoTime()
            handOffAndStop(live, ended)
            (System.nanoTime() - startNs) / 1_000_000L
        }
        assertTrue("a stop took $tookMs ms behind a phone that never answered", tookMs < CLOSE_HANDOFF_MS + PROMPT_STOP_MS)
    }

    @Test fun stoppingWithAPhoneThatStoppedReadingIsStillPrompt() {
        val session = AtomicReference<DefaultWebSocketServerSession?>()
        val port = serve {
            webSocket("/control") {
                session.set(this)
                while (true) send(Frame.Text(FILLER_8K))
            }
        }
        open(port, "/control")
        val live = waitFor { session.get() }
        Thread.sleep(SETTLE_MS)

        val tookMs = runBlocking {
            val startNs = System.nanoTime()
            // Never answered: the session cannot end while its phone reads nothing.
            handOffAndStop(live, Job())
            (System.nanoTime() - startNs) / 1_000_000L
        }
        assertTrue("a stop took $tookMs ms behind a phone that stopped reading", tookMs < CLOSE_HANDOFF_MS + PROMPT_STOP_MS)
    }

    @Test fun thePeerIdentityIsTheAddressLiteral() {
        val seen = LinkedBlockingQueue<String>()
        val port = serve { webSocket("/control") { seen.put(peerIdentity(call.request.local)) } }
        open(port, "/control")
        assertEquals(LOOPBACK, seen.poll(WAIT_S, TimeUnit.SECONDS))
    }

    /**
     * The tests above prove the engine [controlEngine] builds. This reads the app's source for
     * any engine or WebSockets install that bypasses it, coarse on purpose.
     */
    @Test fun everyEngineInTheAppIsTheControlEngine() {
        val files = File(moduleDir, SOURCES).walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it to it.readText() }
            .toList()
        assertTrue("found no sources under $SOURCES — this test is not reading the app", files.size > 10)
        val engineFile = files.filter { (_, text) -> "fun controlEngine(" in text }
        assertEquals(1, engineFile.size)
        files.forEach { (file, text) ->
            for (marker in listOf("install(WebSockets)", "embeddedServer(")) {
                val count = Regex(Regex.escape(marker)).findAll(text).count()
                val expected = if (file == engineFile.single().first) 1 else 0
                assertEquals("${file.name} has $count × $marker; only controlEngine() may build the engine", expected, count)
            }
        }
        assertTrue("controlEngine() no longer bounds its frame queues", "boundFrameQueues()" in engineFile.single().second)
    }

    // --- The engine, as ControlServer builds it ----------------------------------------------

    private fun serve(port: Int = 0, routes: Routing.() -> Unit): Int {
        val server = controlEngine(LOOPBACK, port) { routing(routes) }
        server.start(false)
        servers.add(server)
        return runBlocking { server.engine.resolvedConnectors().first().port }
    }

    // --- The phone: a plain socket, a hand-rolled handshake, hand-rolled frames ---------------

    private class Received(val opcode: Int, val payload: ByteArray) {
        fun closeCode(): Int? =
            if (payload.size >= 2) ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF) else null
    }

    private fun open(port: Int, path: String): Socket {
        val socket = Socket()
        // Small on purpose, so a few hundred kilobytes are enough to fill the path.
        socket.receiveBufferSize = 64 * 1024
        socket.soTimeout = (WAIT_S * 1_000).toInt()
        socket.connect(InetSocketAddress(LOOPBACK, port), 5_000)
        sockets.add(socket)
        val key = Base64.getEncoder().encodeToString(ByteArray(16) { (it * 7).toByte() })
        socket.getOutputStream().write(
            (
                "GET $path HTTP/1.1\r\nHost: $LOOPBACK:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII),
        )
        val head = StringBuilder()
        val input = socket.getInputStream()
        while (!head.endsWith("\r\n\r\n")) {
            val next = input.read()
            check(next >= 0) { "connection closed inside the handshake" }
            head.append(next.toChar())
        }
        assertTrue(head.toString(), head.startsWith("HTTP/1.1 101"))
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + HANDSHAKE_GUID).toByteArray(Charsets.US_ASCII)),
        )
        assertTrue(head.toString(), head.contains(accept))
        return socket
    }

    /** One final frame, masked as every client frame must be. */
    private fun maskedFrame(opcode: Int, payload: ByteArray): ByteArray {
        val mask = byteArrayOf(0x1F, 0x2E, 0x3D, 0x4C)
        return ByteArrayOutputStream(payload.size + 14).apply {
            write(0x80 or opcode)
            when {
                payload.size < 126 -> write(0x80 or payload.size)
                payload.size < 65_536 -> {
                    write(0x80 or 126)
                    write(payload.size shr 8)
                    write(payload.size and 0xFF)
                }
                else -> {
                    write(0x80 or 127)
                    for (shift in 56 downTo 0 step 8) write(((payload.size.toLong() shr shift) and 0xFF).toInt())
                }
            }
            write(mask)
            write(ByteArray(payload.size) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() })
        }.toByteArray()
    }

    /** The next frame, or null at the end of the stream. */
    private fun readFrame(input: InputStream): Received? {
        val first = input.read()
        if (first < 0) return null
        val second = input.read()
        if (second < 0) return null
        var length = (second and 0x7F).toLong()
        if (length == 126L) {
            length = ((readByte(input) shl 8) or readByte(input)).toLong()
        } else if (length == 127L) {
            length = 0L
            repeat(8) { length = (length shl 8) or readByte(input).toLong() }
        }
        val payload = ByteArray(length.toInt())
        var got = 0
        while (got < payload.size) {
            val count = input.read(payload, got, payload.size - got)
            if (count < 0) throw EOFException("frame cut short")
            got += count
        }
        return Received(first and 0x0F, payload)
    }

    private fun readByte(input: InputStream): Int = input.read().also { if (it < 0) throw EOFException("frame cut short") }

    /** The count once it has stopped moving, or once the peer has sent everything it had. */
    private fun settled(written: AtomicLong): Long {
        var last = -1L
        var still = 0
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (still < STILL_SAMPLES && last < FLOOD_FRAMES && System.nanoTime() < deadline) {
            Thread.sleep(SAMPLE_MS)
            val now = written.get()
            still = if (now == last) still + 1 else 0
            last = now
        }
        return last
    }

    private fun <T : Any> waitFor(read: () -> T?): T {
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (System.nanoTime() < deadline) {
            read()?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("timed out waiting for the server")
    }

    /**
     * A phone that sent [refused] while the TV's writer was parked inside one frame for it, and
     * the latch its session releases on ending. Ktor's close for [refused] is then queued behind
     * a write that cannot finish until the phone reads, which is the order a failed handler's
     * cancel used to win.
     */
    private fun refusedMidWrite(refused: ByteArray): Pair<Socket, CountDownLatch> {
        val ended = CountDownLatch(1)
        val port = serve {
            tvSocket("/control") {
                coroutineContext.job.invokeOnCompletion { ended.countDown() }
                launch { send(Frame.Binary(true, ByteArray(PARKING_FRAME_BYTES))) }
                for (frame in incoming) Unit
            }
        }
        val phone = open(port, "/control")
        // The frame's first bytes: the writer has taken it and nothing is queued behind it.
        waitFor { phone.getInputStream().available().takeIf { it > 0 } }
        phone.getOutputStream().write(refused)
        return phone to ended
    }

    private fun assertAnsweredBehindTheWrite(phone: Socket, code: CloseReason.Codes) {
        // Long enough for a cancel to have landed on the parked writer, were one coming.
        Thread.sleep(SAMPLE_MS)
        val input = phone.getInputStream()
        val parked = readFrame(input)
        assertEquals(OP_BINARY, parked?.opcode)
        assertEquals(PARKING_FRAME_BYTES, parked?.payload?.size)
        val close = readFrame(input)
        assertEquals(OP_CLOSE, close?.opcode)
        assertEquals(code.code.toInt(), close?.closeCode())
        assertNull("the socket outlived its refused frame", readFrame(input))
    }

    /** What ControlServer.stopLocked does: hand the lease its close, wait for the answer, then stop. */
    private suspend fun handOffAndStop(live: DefaultWebSocketServerSession, ended: Job) {
        val closing = live.launch { runCatching { live.close(CloseReason(CloseReason.Codes.GOING_AWAY, "closed")) } }
        withTimeoutOrNull(CLOSE_HANDOFF_MS) { closeAnswered(closing, ended).join() }
        servers.single().stopControlEngine()
    }

    /** Every frame the phone reads, answering a close with its own; [END_OF_STREAM] last. */
    private fun answeringReader(phone: Socket): LinkedBlockingQueue<Received> {
        val frames = LinkedBlockingQueue<Received>()
        thread(isDaemon = true) {
            val input = phone.getInputStream()
            try {
                while (true) {
                    val frame = readFrame(input) ?: break
                    frames.put(frame)
                    if (frame.opcode == OP_CLOSE) phone.getOutputStream().write(maskedFrame(OP_CLOSE, frame.payload))
                }
            } catch (_: Exception) {
            }
            frames.put(Received(END_OF_STREAM, ByteArray(0)))
        }
        return frames
    }

    private val moduleDir: File by lazy {
        generateSequence(File("").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(it, File(it, MODULE)) }
            .firstOrNull { File(it, SOURCES).isDirectory }
            ?: throw AssertionError("cannot locate $MODULE/$SOURCES from ${File("").absolutePath}")
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2

        /** Reserved by RFC 6455 for a data frame no extension here defines. */
        const val OP_RESERVED = 0x3
        const val OP_CLOSE = 0x8
        const val OP_PING = 0x9
        const val OP_PONG = 0xA

        /** Not an opcode: the reader's marker for the end of the stream. */
        const val END_OF_STREAM = -1

        /** Enough stops that a close lost to the race would show up. */
        const val REPEAT_STOPS = 20
        const val SETTLE_MS = 1_000L
        const val STALL_MS = 2_000L
        const val WAIT_S = 10L
        const val SAMPLE_MS = 250L
        const val STILL_SAMPLES = 4

        /** About 100 MB of 1 KB frames: taking all of it cannot be mistaken for buffering. */
        const val FLOOD_FRAMES = 100_000L

        /** One frame far above any pair of loopback socket buffers, so its writer parks inside it. */
        const val PARKING_FRAME_BYTES = 16 * 1024 * 1024

        /** Far above any pair of loopback socket buffers plus two queues of eight, far below the flood. */
        const val SPILL_BYTES = 32L * 1024 * 1024

        /**
         * A stop that waited out any grace period, or Ktor's own 5 s application dispose, would
         * blow through this; a cancelling stop takes a few milliseconds.
         */
        const val PROMPT_STOP_MS = 250L
        const val MODULE = "receiver"
        const val SOURCES = "src/main/java/com/flick/receiver"
        const val HANDSHAKE_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val FILLER_8K = "x".repeat(8_000)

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

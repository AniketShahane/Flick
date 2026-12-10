package com.flick.receiver.logs

import com.flick.receiver.net.controlEngine
import com.flick.receiver.net.stopControlEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.InternalAPI
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import kotlin.coroutines.CoroutineContext

/**
 * [LogsServer] end to end on the engine the TV ships ([controlEngine]), against a phone made
 * of a plain socket and hand-rolled frames.
 */
class LogsServerTest {

    private class Host : LogsHost {
        override val versionCode = 1244L
        override val versionName = "1.0.1244"

        @Volatile var text: String = noise()
        @Volatile var gate: CountDownLatch? = null
        @Volatile var fail = false
        @Volatile var onBuilt: () -> Unit = {}
        val built = AtomicInteger(0)

        override fun report(): String {
            gate?.await(WAIT_S, TimeUnit.SECONDS)
            if (fail) throw IllegalStateException("no report")
            built.incrementAndGet()
            onBuilt()
            return text
        }
    }

    private val host = Host()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val boundPort = AtomicInteger(-1)
    private val wall = AtomicLong(NOW_MS - 5_000)
    private lateinit var logs: LogsServer
    private lateinit var engine: EmbeddedServer<*, *>

    @Before fun setUp() {
        host.onBuilt = { wall.set(NOW_MS) }
        logs = LogsServer(
            tvId = { TV_ID },
            findKey = { tvId, keyId -> KEYS[keyId]?.takeIf { tvId == TV_ID } },
            host = host,
            clock = System::currentTimeMillis,
            wallClock = { wall.get() },
            slot = LogsSlot(),
        )
        engine = controlEngine(LOOPBACK, 0) {
            routing {
                webSocket("/logs") { logs.serve(this, LOOPBACK, LOOPBACK, boundPort.get()) }
            }
        }
        engine.start(false)
        boundPort.set(runBlocking { engine.engine.resolvedConnectors().first().port })
    }

    @After fun tearDown() {
        host.gate?.countDown()
        sockets.forEach { runCatching { it.close() } }
        runCatching { runBlocking { engine.stopControlEngine() } }
    }

    @Test fun aRequestIsAnsweredWithTheGzippedReportInBoundedFramesThenANormalClose() {
        val phone = authenticated(KEY_A)
        phone.request()
        val raw = host.text.toByteArray(Charsets.UTF_8)
        val received = phone.receiveTransfer()
        assertEquals("1244", received.field("versionCode"))
        assertEquals("1.0.1244", received.field("versionName"))
        assertEquals("the wall clock as logBegin leaves, not as the build starts", NOW_MS.toString(), received.field("nowMs"))
        assertEquals(raw.size.toString(), received.field("rawSize"))
        assertEquals(received.gzip.size.toString(), received.field("size"))
        assertEquals(sha256(received.gzip), received.field("sha256"))
        assertTrue("several frames", received.frames > 1)
        assertArrayEquals(raw, GZIPInputStream(ByteArrayInputStream(received.gzip)).readBytes())
        assertEquals(CloseReason.Codes.NORMAL.code.toInt(), phone.nextClose())
    }

    @Test fun anUnknownTypeAfterAuthenticationIsIgnored() {
        val phone = authenticated(KEY_A)
        phone.sendText("""{"t":"logLater","v":1}""")
        phone.request()
        phone.receiveTransfer()
        assertEquals(CloseReason.Codes.NORMAL.code.toInt(), phone.nextClose())
    }

    @Test fun aSecondRequestClosesWithPolicy() {
        host.gate = CountDownLatch(1)
        val phone = authenticated(KEY_A)
        phone.request()
        phone.request()
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code.toInt(), phone.nextClose())
    }

    @Test fun aBinaryFrameFromThePhoneClosesWithPolicy() {
        val phone = authenticated(KEY_A)
        phone.sendBinary(byteArrayOf(1, 2, 3))
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code.toInt(), phone.nextClose())
        assertEquals(0, host.built.get())
    }

    @Test fun aRequestBeforeAuthenticationClosesWithPolicy() {
        val phone = open()
        phone.request()
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code.toInt(), phone.nextClose())
    }

    @Test fun aWrongProofIsDeniedThenClosedWithPolicy() {
        val phone = open()
        phone.sendText("""{"t":"logHello","v":1,"tvId":"$TV_ID","keyId":"${KEY_A.first}","clientNonce":"$CLIENT_NONCE"}""")
        val challenge = phone.nextText()
        assertEquals("logChallenge", typeOf(challenge))
        val serverNonce = Regex("\"serverNonce\":\"([^\"]+)\"").find(challenge)!!.groupValues[1]
        phone.sendText("""{"t":"logProof","v":1,"clientNonce":"$CLIENT_NONCE","serverNonce":"$serverNonce","proof":"${"A".repeat(43)}"}""")
        assertEquals("logDenied", phone.nextType())
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code.toInt(), phone.nextClose())
    }

    @Test fun anUnknownPairingIsDenied() {
        val phone = open()
        phone.sendText("""{"t":"logHello","v":1,"tvId":"$TV_ID","keyId":"a2V5LWlkLXp6enp6enp6eg","clientNonce":"$CLIENT_NONCE"}""")
        assertEquals("logDenied", phone.nextType())
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code.toInt(), phone.nextClose())
    }

    @Test fun aThirdAuthenticatedSessionIsAnsweredLogFailed() {
        val first = authenticated(KEY_A)
        val second = authenticated(KEY_B)
        val third = authenticated(KEY_A)
        third.request()
        assertEquals("logFailed", third.nextType())
        assertEquals(CloseReason.Codes.NORMAL.code.toInt(), third.nextClose())

        first.request()
        first.receiveTransfer()
        assertEquals(CloseReason.Codes.NORMAL.code.toInt(), first.nextClose())
        second.request()
        second.receiveTransfer()
    }

    @Test fun aReportThatCannotBeBuiltIsAnsweredLogFailed() {
        host.fail = true
        val phone = authenticated(KEY_A)
        phone.request()
        assertEquals("logFailed", phone.nextType())
        assertEquals(CloseReason.Codes.NORMAL.code.toInt(), phone.nextClose())
    }

    @Test fun aForgetClosesThatPhonesSocket() {
        val phone = authenticated(KEY_A)
        val other = authenticated(KEY_B)
        logs.forget(KEY_A.first)
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code.toInt(), phone.nextClose())
        other.request()
        other.receiveTransfer()
    }

    @Test fun aPhoneThatStopsReadingMidTransferFreesItsSessionWithinTheBudgetAndCloseBound() {
        host.text = noise().repeat(4)
        val stalled = stalledTransfer()
        assertTrue("released after ${stalled.heldMs} ms, before the budget ran out", stalled.heldMs >= STALLED_BUDGET_MS)
        assertEquals("logBegin", typeOf((stalled.queued.first() as Frame.Text).readText()))
        assertEquals(listOf("logBegin") + List(OUTGOING_QUEUE - 1) { "binary" }, stalled.queued.map(::describe))
    }

    @Test fun aCloseThatCannotFlushAfterLogEndFreesTheSession() {
        host.text = "== snapshot\napp: 1.0.1244\n"
        val stalled = stalledTransfer()
        assertEquals(listOf("logBegin", "binary", "logEnd", "close"), stalled.queued.map(::describe))
    }

    private class Stalled(val heldMs: Long, val queued: List<Frame>)

    /**
     * A phone gone without a reset, at the session seam: loopback buffers swallow a whole 4 MiB
     * report, so a socket phone never blocks the TV. After `logReady` nothing drains the 8-frame
     * outgoing queue Ktor has, and a flush never completes.
     */
    private fun stalledTransfer(): Stalled = runBlocking {
        val stalledSlot = LogsSlot()
        val server = LogsServer(
            tvId = { TV_ID },
            findKey = { tvId, keyId -> KEYS[keyId]?.takeIf { tvId == TV_ID } },
            host = host,
            clock = System::currentTimeMillis,
            wallClock = { wall.get() },
            slot = stalledSlot,
            transferBudgetMs = STALLED_BUDGET_MS,
            closeHandoffMs = STALLED_CLOSE_MS,
        )
        val session = StalledSession()
        val served = launch(Dispatchers.Default) { server.serve(session, LOOPBACK, LOOPBACK, STALLED_PORT) }
        val (keyId, secret) = KEY_A
        session.toTv.send(Frame.Text("""{"t":"logHello","v":1,"tvId":"$TV_ID","keyId":"$keyId","clientNonce":"$CLIENT_NONCE"}"""))
        val challenge = (session.fromTv.receive() as Frame.Text).readText()
        val serverNonce = Regex("\"serverNonce\":\"([^\"]+)\"").find(challenge)!!.groupValues[1]
        val proof = LogsAuth.proof(secret, "client", TV_ID, keyId, CLIENT_NONCE, serverNonce, LOOPBACK, LOOPBACK, STALLED_PORT)
        session.toTv.send(Frame.Text("""{"t":"logProof","v":1,"clientNonce":"$CLIENT_NONCE","serverNonce":"$serverNonce","proof":"$proof"}"""))
        assertEquals("logReady", typeOf((session.fromTv.receive() as Frame.Text).readText()))
        assertEquals(1, stalledSlot.sessions.get())

        val requestedAt = System.nanoTime()
        session.toTv.send(Frame.Text("""{"t":"logRequest","v":1}"""))
        val ended = withTimeoutOrNull(STALLED_BUDGET_MS + STALLED_CLOSE_MS + 3_000) { served.join() }
        val heldMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestedAt)
        assertTrue("serve still running after $heldMs ms", ended != null)
        assertEquals("session slot still held", 0, stalledSlot.sessions.get())
        val queued = generateSequence { session.fromTv.tryReceive().getOrNull() }.toList()
        served.cancel()
        session.coroutineContext[Job]?.cancel()
        Stalled(heldMs, queued)
    }

    private class StalledSession : DefaultWebSocketSession {
        val toTv = Channel<Frame>(Channel.UNLIMITED)
        val fromTv = Channel<Frame>(OUTGOING_QUEUE)
        override val coroutineContext: CoroutineContext = Job()
        override var masking = false
        override var maxFrameSize = Long.MAX_VALUE
        override val incoming: ReceiveChannel<Frame> get() = toTv
        override val outgoing: SendChannel<Frame> get() = fromTv
        override val extensions: List<WebSocketExtension<*>> get() = emptyList()
        override var pingIntervalMillis = 0L
        override var timeoutMillis = 0L
        override val closeReason: Deferred<CloseReason> = CompletableDeferred()

        override suspend fun flush(): Unit = awaitCancellation()

        @Deprecated("Use cancel() instead.", ReplaceWith("cancel()"))
        override fun terminate() = Unit

        @OptIn(InternalAPI::class)
        override fun start(negotiatedExtensions: List<WebSocketExtension<*>>) = Unit
    }

    @Test fun aFrameOver16KiBIsRefusedWith1009() {
        val phone = authenticated(KEY_A)
        phone.sendText("""{"t":"logLater","v":1,"pad":"${"x".repeat(16_400)}"}""")
        assertEquals(CloseReason.Codes.TOO_BIG.code.toInt(), phone.nextClose())
    }

    // --- The phone ------------------------------------------------------------------------

    private class Transfer(val begin: String, val gzip: ByteArray, val frames: Int) {
        fun field(name: String): String? =
            Regex("\"$name\":(\"([^\"]*)\"|(-?\\d+))").find(begin)?.let { it.groupValues[2].ifEmpty { it.groupValues[3] } }
    }

    private fun authenticated(key: Pair<String, String>): Phone = open().also { it.authenticate(key) }

    private fun open(): Phone {
        val port = boundPort.get()
        val socket = Socket()
        socket.soTimeout = (WAIT_S * 1_000).toInt()
        socket.connect(InetSocketAddress(LOOPBACK, port), 5_000)
        sockets.add(socket)
        val key = Base64.getEncoder().encodeToString(ByteArray(16) { (it * 5).toByte() })
        socket.getOutputStream().write(
            (
                "GET /logs HTTP/1.1\r\nHost: $LOOPBACK:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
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
        return Phone(socket, port)
    }

    private inner class Phone(private val socket: Socket, private val port: Int) {
        private val input: InputStream = socket.getInputStream()

        fun authenticate(key: Pair<String, String>) {
            val (keyId, secret) = key
            sendText("""{"t":"logHello","v":1,"tvId":"$TV_ID","keyId":"$keyId","clientNonce":"$CLIENT_NONCE"}""")
            val challenge = nextText()
            assertEquals("logChallenge", typeOf(challenge))
            val serverNonce = Regex("\"serverNonce\":\"([^\"]+)\"").find(challenge)!!.groupValues[1]
            val proof = LogsAuth.proof(secret, "client", TV_ID, keyId, CLIENT_NONCE, serverNonce, LOOPBACK, LOOPBACK, port)
            sendText("""{"t":"logProof","v":1,"clientNonce":"$CLIENT_NONCE","serverNonce":"$serverNonce","proof":"$proof"}""")
            val ready = nextText()
            assertEquals("logReady", typeOf(ready))
            val serverProof = LogsAuth.proof(secret, "server", TV_ID, keyId, CLIENT_NONCE, serverNonce, LOOPBACK, LOOPBACK, port)
            assertTrue(ready, ready.contains("\"proof\":\"$serverProof\""))
        }

        fun request() = sendText("""{"t":"logRequest","v":1}""")

        fun receiveTransfer(): Transfer {
            val begin = nextText()
            assertEquals("logBegin", typeOf(begin))
            val gzip = ByteArrayOutputStream()
            var frames = 0
            while (true) {
                val frame = readFrame(input) ?: throw EOFException("socket ended mid-transfer")
                if (frame.opcode == OP_TEXT) {
                    assertEquals("logEnd", typeOf(frame.payload.toString(Charsets.UTF_8)))
                    break
                }
                assertEquals(OP_BINARY, frame.opcode)
                assertTrue("frame of ${frame.payload.size}", frame.payload.size in 1..16_384)
                gzip.write(frame.payload)
                frames++
            }
            return Transfer(begin, gzip.toByteArray(), frames)
        }

        fun sendText(text: String) = socket.getOutputStream().write(maskedFrame(OP_TEXT, text.toByteArray(Charsets.UTF_8)))

        fun sendBinary(bytes: ByteArray) = socket.getOutputStream().write(maskedFrame(OP_BINARY, bytes))

        fun nextText(): String {
            val frame = readFrame(input) ?: throw EOFException("socket ended")
            assertEquals("expected a text frame, got opcode ${frame.opcode}", OP_TEXT, frame.opcode)
            return frame.payload.toString(Charsets.UTF_8)
        }

        fun nextType(): String = typeOf(nextText())

        fun nextClose(): Int? {
            val frame = try {
                readFrame(input)
            } catch (_: SocketTimeoutException) {
                null
            } ?: return null
            assertEquals("expected Close, got ${frame.payload.toString(Charsets.UTF_8)}", OP_CLOSE, frame.opcode)
            return if (frame.payload.size >= 2) {
                ((frame.payload[0].toInt() and 0xFF) shl 8) or (frame.payload[1].toInt() and 0xFF)
            } else {
                null
            }
        }
    }

    private class Received(val opcode: Int, val payload: ByteArray)

    private fun maskedFrame(opcode: Int, payload: ByteArray): ByteArray {
        val mask = byteArrayOf(0x21, 0x43, 0x65, 0x07)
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

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val WAIT_S = 10L
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val NOW_MS = 1_765_246_503_120L
        const val STALLED_BUDGET_MS = 1_000L
        const val STALLED_CLOSE_MS = 300L
        const val STALLED_PORT = 8_081
        const val OUTGOING_QUEUE = 8
        const val TV_ID = "dHYtaWQtMDAwMDAwMDAwMA"
        const val CLIENT_NONCE = "Y2xpZW50LW5vbmNlLTAwMA"

        val KEY_A = "a2V5LWlkLWFhYWFhYWFhYQ" to "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        val KEY_B = "a2V5LWlkLWJiYmJiYmJiYg" to "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8"
        val KEYS = mapOf(KEY_A, KEY_B)

        /** Hex noise, so the gzip spans several 16 KiB frames. */
        fun noise(): String {
            val random = Random(7)
            return buildString {
                append("== snapshot\napp: 1.0.1244\n== log\n")
                repeat(6_000) { append("2026-12-09T02:15:03.120Z I [ws] ").append(java.lang.Long.toHexString(random.nextLong())).append('\n') }
            }
        }

        fun describe(frame: Frame): String = when (frame) {
            is Frame.Text -> typeOf(frame.readText())
            is Frame.Binary -> "binary"
            is Frame.Close -> "close"
            else -> frame.frameType.name
        }

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun typeOf(text: String): String = Regex("\"t\":\"([^\"]+)\"").find(text)?.groupValues?.get(1) ?: text
    }
}

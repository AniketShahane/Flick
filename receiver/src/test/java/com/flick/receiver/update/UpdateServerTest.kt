package com.flick.receiver.update

import com.flick.receiver.net.controlEngine
import com.flick.receiver.net.stopControlEngine
import com.flick.receiver.net.tvSocket
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.routing.routing
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * [UpdateServer] end to end on the engine the TV ships ([controlEngine]), against a phone made
 * of a plain socket and hand-rolled frames, with fakes for everything Android does.
 */
class UpdateServerTest {

    private class Host : UpdateHost {
        override val versionCode = RUNNING_CODE
        override val versionName = "1.0.$RUNNING_CODE"

        @Volatile var busy = false
        val files = CopyOnWriteArrayList<File>()
        val released = CopyOnWriteArrayList<File>()
        lateinit var dir: File

        override suspend fun castBusy() = busy
        override suspend fun bringToFront(timeoutMs: Long) = true
        override fun installAllowed() = true
        override fun freeCacheBytes() = Long.MAX_VALUE
        override fun newTransferFile(): File = File(dir, "offer-${files.size}.apk").also(files::add)
        override fun releaseTransferFile(file: File) {
            released += file
        }
    }

    private class Installer : SelfInstaller {
        val staged = CopyOnWriteArrayList<Int>()
        val committed = CopyOnWriteArrayList<Pair<Int, Long>>()
        val abandoned = CopyOnWriteArrayList<Int>()
        private val next = AtomicInteger(500)

        /** When set, [stage] waits on it: the transfer is over and Android has the copy in hand. */
        @Volatile var stageGate: CountDownLatch? = null
        val stageEntered = CountDownLatch(1)

        override fun stage(file: File, size: Long): Int {
            stageEntered.countDown()
            stageGate?.await(WAIT_S, TimeUnit.SECONDS)
            return next.getAndIncrement().also(staged::add)
        }

        override fun commit(sessionId: Int, offeredVersionCode: Long) {
            committed += sessionId to offeredVersionCode
        }

        override fun abandon(sessionId: Int) {
            abandoned += sessionId
        }
    }

    private class Marker : InstallMarkerWriter {
        val written = CopyOnWriteArrayList<InstallMarker>()

        @Volatile var cleared = 0

        override fun write(marker: InstallMarker): Boolean = written.add(marker)
        override fun clear() {
            cleared++
        }
    }

    private val host = Host()
    private val installer = Installer()
    private val marker = Marker()
    private val events = MutableSharedFlow<InstallEvent>(extraBufferCapacity = 8)
    private val clock = AtomicLong(1_000L)
    private val journal = CopyOnWriteArrayList<Pair<Long, String>>()
    private val results = CopyOnWriteArrayList<Map<String, Any?>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val boundPort = AtomicInteger(-1)
    private lateinit var dir: File
    private lateinit var update: UpdateServer
    private lateinit var engine: EmbeddedServer<*, *>

    @Before fun setUp() {
        dir = Files.createTempDirectory("update-server").toFile()
        host.dir = dir
        update = UpdateServer(
            tvId = { TV_ID },
            findKey = { tvId, keyId -> KEYS[keyId]?.takeIf { tvId == TV_ID } },
            host = host,
            inspector = { ArchiveFacts(PACKAGE, OFFERED_CODE, CERTS) },
            running = { RunningFacts(PACKAGE, RUNNING_CODE, CERTS) },
            installer = installer,
            marker = marker,
            scope = scope,
            installEvents = events,
            clock = clock::get,
            wallClock = { 1_700_000_000_000L },
            journal = { code, outcome -> journal += code to outcome },
            result = { results += it.toMap() },
            slot = UpdateSlot(),
        )
        engine = controlEngine(LOOPBACK, 0) {
            routing {
                tvSocket("/update") { update.serve(this, LOOPBACK, LOOPBACK, boundPort.get()) }
            }
        }
        engine.start(false)
        boundPort.set(runBlocking { engine.engine.resolvedConnectors().first().port })
    }

    @After fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        runCatching { runBlocking { engine.stopControlEngine() } }
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test fun aWholeOfferEndsInACommitAndAndroidsConfirmationReachesThePhone() {
        val apk = apk(40_000)
        val phone = authenticated(KEY_A)
        phone.offer(apk)
        assertEquals("updAccept", phone.nextType())
        phone.sendBytes(apk, chunk = 16_384)
        assertEquals("updInstalling", phone.nextType())

        assertEquals(listOf(installer.staged.single() to OFFERED_CODE), installer.committed.toList())
        assertEquals(OFFERED_CODE, marker.written.single().versionCode)
        assertEquals(UpdateUi.Installing, update.ui.value)
        assertTrue(installer.abandoned.isEmpty())
        assertEquals(OFFERED_CODE to UpdateOutcome.INSTALLING, journal.single())
        assertEquals(
            mapOf("kind" to "tv_install", "step" to "commit", "result" to "ok", "from_code" to RUNNING_CODE, "to_code" to OFFERED_CODE, "cause" to "none"),
            results.single(),
        )

        events.tryEmit(InstallEvent.Confirming(installer.staged.single()))
        assertEquals("updConfirm", phone.nextType())
    }

    @Test fun aCancelMidTransferDeletesTheFileAndEndsWithCancelled() {
        val apk = apk(50_000)
        val phone = authenticated(KEY_A)
        phone.offer(apk)
        assertEquals("updAccept", phone.nextType())
        phone.sendBinary(apk.copyOfRange(0, 16_384))
        phone.sendText("""{"t":"updCancel","v":1}""")

        val failed = phone.nextText()
        assertEquals("updFailed", typeOf(failed))
        assertTrue(failed, failed.contains("\"reason\":\"cancelled\""))
        assertEquals(CloseReason.Codes.NORMAL.code.toInt(), phone.nextClose())
        assertTrue(installer.staged.isEmpty())
        assertTrue(installer.committed.isEmpty())
        assertEquals(UpdateUi.Failed(UpdateFailure.CANCELLED), update.ui.value)
        waitUntil { host.released.size == 1 }
        assertFalse("the partial file outlived the cancel", host.files.single().exists())
        assertEquals(OFFERED_CODE to UpdateOutcome.failed(UpdateFailure.CANCELLED), journal.single())
        assertEquals(
            mapOf("kind" to "tv_install", "step" to "transfer", "result" to "fail", "from_code" to RUNNING_CODE, "to_code" to OFFERED_CODE, "cause" to "CANCELLED"),
            results.single(),
        )
    }

    @Test fun aSecondPhoneIsBusyWhileTheFirstOnesInstallIsPending() {
        val apk = apk(20_000)
        val first = authenticated(KEY_A)
        first.offer(apk)
        assertEquals("updAccept", first.nextType())
        first.sendBytes(apk, chunk = 10_000)
        assertEquals("updInstalling", first.nextType())

        val second = open()
        second.authenticate(KEY_B)
        val status = second.nextText()
        assertEquals("updStatus", typeOf(status))
        assertTrue(status, status.contains("\"busy\":true"))
        second.offer(apk)
        val refused = second.nextText()
        assertEquals("updRefused", typeOf(refused))
        assertTrue(refused, refused.contains("\"reason\":\"busy\""))
        assertEquals(CloseReason.Codes.NORMAL.code.toInt(), second.nextClose())
        assertEquals("one install only", 1, installer.committed.size)
        assertEquals(1, host.files.size)
    }

    @Test fun aSecondPhoneIsBusyWhileTheFirstHoldsAnOffer() {
        val apk = apk(40_000)
        val first = authenticated(KEY_A)
        first.offer(apk)
        assertEquals("updAccept", first.nextType())
        first.sendBinary(apk.copyOfRange(0, 1_000))

        val second = open()
        second.authenticate(KEY_B)
        assertTrue(second.nextText().contains("\"busy\":true"))
        second.offer(apk)
        assertTrue(second.nextText().contains("\"reason\":\"busy\""))

        first.sendBytes(apk.copyOfRange(1_000, apk.size), chunk = 16_384)
        assertEquals("the first transfer went on", "updInstalling", first.nextType())
    }

    @Test fun aForgetWhileAndroidHasTheStagedCopyCommitsNothing() {
        val gate = CountDownLatch(1)
        installer.stageGate = gate
        val apk = apk(30_000)
        val phone = authenticated(KEY_A)
        phone.offer(apk)
        assertEquals("updAccept", phone.nextType())
        phone.sendBytes(apk, chunk = 16_384)
        assertTrue("staging never began", installer.stageEntered.await(WAIT_S, TimeUnit.SECONDS))

        update.forget(KEY_A.first)
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code.toInt(), phone.nextClose())
        gate.countDown()

        waitUntil { installer.abandoned.isNotEmpty() }
        assertEquals(installer.staged.toList(), installer.abandoned.toList())
        assertTrue("a forgotten phone's build was committed", installer.committed.isEmpty())
        assertEquals(1, marker.written.size)
        waitUntil { marker.cleared >= 1 }
        waitUntil { update.ui.value !is UpdateUi.Installing }
        assertFalse(update.ui.value is UpdateUi.Receiving)
    }

    @Test fun aTransferPastItsWindowTimesOut() {
        val apk = apk(40_000)
        val frame = 1_000
        val phone = authenticated(KEY_A)
        phone.offer(apk)
        assertEquals("updAccept", phone.nextType())
        phone.sendBinary(apk.copyOfRange(0, frame))
        waitUntil { update.ui.value == UpdateUi.Receiving(frame.toLong(), apk.size.toLong()) }

        // Never a gap the 15 s rule would stop: only the 180 s window can end this transfer.
        var elapsed = 1_000L
        clock.addAndGet(elapsed)
        var sent = frame
        while (elapsed <= UpdateTransfer.TOTAL_MS) {
            phone.sendBinary(apk.copyOfRange(sent, sent + frame))
            sent += frame
            waitUntil { update.ui.value == UpdateUi.Receiving(sent.toLong(), apk.size.toLong()) }
            // The server sizes its real-time wait from this clock right after the frame; moving
            // the clock first would leave it a 1 ms wait that times out by itself.
            Thread.sleep(50)
            clock.addAndGet(UpdateTransfer.GAP_MS - 1)
            elapsed += UpdateTransfer.GAP_MS - 1
        }
        assertTrue(elapsed - (UpdateTransfer.GAP_MS - 1) < UpdateTransfer.TOTAL_MS)
        phone.sendBinary(apk.copyOfRange(sent, sent + frame))

        val failed = phone.nextText()
        assertEquals("updFailed", typeOf(failed))
        assertTrue(failed, failed.contains("\"reason\":\"timeout\""))
        assertEquals(CloseReason.Codes.NORMAL.code.toInt(), phone.nextClose())
        assertTrue(installer.staged.isEmpty())
        assertEquals(UpdateUi.Failed(UpdateFailure.TIMEOUT), update.ui.value)
    }

    @Test fun aGapLongerThanFifteenSecondsTimesOut() {
        val apk = apk(40_000)
        val phone = authenticated(KEY_A)
        phone.offer(apk)
        assertEquals("updAccept", phone.nextType())
        phone.sendBinary(apk.copyOfRange(0, 16_384))
        waitUntil { update.ui.value == UpdateUi.Receiving(16_384, apk.size.toLong()) }
        clock.addAndGet(UpdateTransfer.GAP_MS + 1)
        phone.sendBinary(apk.copyOfRange(16_384, 32_768))
        assertTrue(phone.nextText().contains("\"reason\":\"timeout\""))
    }

    // §1 and §6: frames of up to 16384 bytes, through the engine's own maxFrameSize.

    @Test fun aBinaryFrameOfExactly16KiBIsAccepted() {
        val apk = apk(16_384)
        val phone = authenticated(KEY_A)
        phone.offer(apk)
        assertEquals("updAccept", phone.nextType())
        phone.sendBinary(apk)
        assertEquals("updInstalling", phone.nextType())
        assertEquals(1, installer.committed.size)
    }

    @Test fun aBinaryFrameOneByteOver16KiBEndsTheSocket() {
        val apk = apk(40_000)
        val phone = authenticated(KEY_A)
        phone.offer(apk)
        assertEquals("updAccept", phone.nextType())
        phone.sendBinary(apk.copyOfRange(0, 16_385))
        // The engine refuses it before the update server reads it, with its own 1009, which is
        // the code contract §10 names for an oversize frame.
        assertEquals(CloseReason.Codes.TOO_BIG.code.toInt(), phone.nextClose())
        assertTrue(installer.staged.isEmpty())
        waitUntil { update.ui.value is UpdateUi.Failed }
        assertEquals(UpdateUi.Failed(null), update.ui.value)
    }

    // --- The phone ------------------------------------------------------------------------

    private fun authenticated(key: Pair<String, String>): Phone {
        val phone = open()
        phone.authenticate(key)
        val status = phone.nextText()
        assertEquals("updStatus", typeOf(status))
        assertTrue(status, status.contains("\"busy\":false"))
        return phone
    }

    private fun open(): Phone {
        val port = boundPort.get()
        val socket = Socket()
        socket.soTimeout = (WAIT_S * 1_000).toInt()
        socket.connect(InetSocketAddress(LOOPBACK, port), 5_000)
        sockets.add(socket)
        val key = Base64.getEncoder().encodeToString(ByteArray(16) { (it * 5).toByte() })
        socket.getOutputStream().write(
            (
                "GET /update HTTP/1.1\r\nHost: $LOOPBACK:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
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
            sendText("""{"t":"updHello","v":1,"tvId":"$TV_ID","keyId":"$keyId","clientNonce":"$CLIENT_NONCE"}""")
            val challenge = nextText()
            assertEquals("updChallenge", typeOf(challenge))
            val serverNonce = Regex("\"serverNonce\":\"([^\"]+)\"").find(challenge)!!.groupValues[1]
            val proof = UpdateAuth.proof(secret, "client", TV_ID, keyId, CLIENT_NONCE, serverNonce, LOOPBACK, LOOPBACK, port)
            sendText("""{"t":"updProof","v":1,"clientNonce":"$CLIENT_NONCE","serverNonce":"$serverNonce","proof":"$proof"}""")
            assertEquals("updReady", nextType())
        }

        fun offer(apk: ByteArray) = sendText(
            """{"t":"updOffer","v":1,"versionCode":$OFFERED_CODE,"versionName":"1.0.$OFFERED_CODE",""" +
                """"size":${apk.size},"sha256":"${sha256(apk)}"}""",
        )

        fun sendText(text: String) = socket.getOutputStream().write(maskedFrame(OP_TEXT, text.toByteArray(Charsets.UTF_8)))

        fun sendBinary(bytes: ByteArray) = socket.getOutputStream().write(maskedFrame(OP_BINARY, bytes))

        fun sendBytes(bytes: ByteArray, chunk: Int) {
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(bytes.size, offset + chunk)
                sendBinary(bytes.copyOfRange(offset, end))
                offset = end
            }
        }

        fun nextText(): String {
            val frame = readFrame(input) ?: throw EOFException("socket ended")
            assertEquals("expected a text frame, got opcode ${frame.opcode}", OP_TEXT, frame.opcode)
            return frame.payload.toString(Charsets.UTF_8)
        }

        fun nextType(): String = typeOf(nextText())

        /** The Close frame's code; a text frame first fails the test. */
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

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition never held" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val WAIT_S = 10L
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val PACKAGE = "com.flick.receiver"
        const val RUNNING_CODE = 1240L
        const val OFFERED_CODE = 1244L
        const val TV_ID = "dHYtaWQtMDAwMDAwMDAwMA"
        const val CLIENT_NONCE = "Y2xpZW50LW5vbmNlLTAwMA"
        val CERTS = setOf("ab".repeat(32))

        /** keyId to key, as the pairing store holds them. */
        val KEY_A = "a2V5LWlkLWFhYWFhYWFhYQ" to "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        val KEY_B = "a2V5LWlkLWJiYmJiYmJiYg" to "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8"
        val KEYS = mapOf(KEY_A, KEY_B)

        fun apk(size: Int) = ByteArray(size) { (it * 31 + 7).toByte() }

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun typeOf(text: String): String = Regex("\"t\":\"([^\"]+)\"").find(text)?.groupValues?.get(1) ?: text
    }
}

package com.flick.sender.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.prepareGet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The size cap on what a subtitle host may send, against a host that sends too much.
 *
 * These run the real Ktor client over real sockets, because what defeated the cap was in the
 * library and invisible from this app's code: its plain `get` downloads the whole body into
 * memory before returning, so a cap read from that response is asked only after everything
 * has arrived. A change that brings that back has to fail here.
 */
class CappedExchangeTest {

    private val client = HttpClient(CIO) { followRedirects = false }
    private val listeners = CopyOnWriteArrayList<ServerSocket>()
    private val accepted = CopyOnWriteArrayList<Socket>()
    private val hold = CountDownLatch(1)

    @After fun tearDown() {
        hold.countDown()
        client.close()
        accepted.forEach { runCatching { it.close() } }
        listeners.forEach { runCatching { it.close() } }
    }

    @Test fun aBodyPastItsCapIsNeverDownloaded() {
        val sent = AtomicLong()
        val port = serve { out ->
            out.write(head("200 OK", "Content-Length: $ENDLESS_BYTES"))
            sendWithoutEnd(out, sent)
        }

        val started = System.nanoTime()
        val answer = exchange(port, limit = CAP_BYTES)
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertEquals(200, answer?.status)
        assertNotNull("the transfer itself did not fail", answer?.body)
        assertNull("a body past its cap is refused", answer?.body?.bytes)
        assertTrue("refusing the body took $tookMs ms", tookMs < PROMPT_MS)
        // Give a client that is still downloading the time to show it.
        Thread.sleep(SHORT_MS)
        // What the two sockets' buffers swallowed once nothing was reading, and no more.
        assertTrue("${sent.get()} bytes were taken past a $CAP_BYTES cap", sent.get() < SPILL_BYTES)
    }

    @Test fun aBodyExactlyAtItsCapArrivesWhole() {
        val body = ByteArray(CAP_BYTES.toInt()) { (it * 31).toByte() }
        val port = serve { out ->
            out.write(head("200 OK", "Content-Length: ${body.size}"))
            out.write(body)
        }

        val answer = exchange(port, limit = CAP_BYTES)

        assertEquals(200, answer?.status)
        assertArrayEquals(body, answer?.body?.bytes)
    }

    @Test fun onlyA200IsRead() {
        val sent = AtomicLong()
        val port = serve { out ->
            out.write(head("302 Found", "Location: $ELSEWHERE", "Content-Length: $ENDLESS_BYTES"))
            sendWithoutEnd(out, sent)
        }

        val started = System.nanoTime()
        val answer = exchange(port, limit = CAP_BYTES)
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertEquals(302, answer?.status)
        assertEquals(ELSEWHERE, answer?.location)
        assertNull(answer?.body)
        assertTrue("leaving the body unread took $tookMs ms", tookMs < PROMPT_MS)
        Thread.sleep(SHORT_MS)
        assertTrue("${sent.get()} bytes of an unwanted body were taken", sent.get() < SPILL_BYTES)
    }

    @Test fun aHostThatNeverAnswersIsGivenUpOn() {
        val port = serve { hold.await() }

        val started = System.nanoTime()
        val answer = exchange(port, limit = CAP_BYTES, timeoutMs = SHORT_MS)

        assertNull(answer)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < WAIT_MS)
    }

    @Test fun aBodyThatStallsIsATransferThatFailed() {
        val port = serve { out ->
            out.write(head("200 OK", "Content-Length: 100"))
            out.write(ByteArray(10))
            out.flush()
            hold.await()
        }

        val answer = exchange(port, limit = CAP_BYTES, timeoutMs = SHORT_MS)

        assertEquals(200, answer?.status)
        assertNull(answer?.body)
    }

    @Test fun theAnswerAndItsBodyAreTimedApart() {
        val body = "late, twice".toByteArray()
        val port = serve { out ->
            // Each wait is inside the limit; together they are past it.
            Thread.sleep(PATIENT_MS * 3 / 5)
            out.write(head("200 OK", "Content-Length: ${body.size}"))
            out.flush()
            Thread.sleep(PATIENT_MS * 3 / 5)
            out.write(body)
        }

        val answer = exchange(port, limit = CAP_BYTES, timeoutMs = PATIENT_MS)

        assertArrayEquals(body, answer?.body?.bytes)
    }

    @Test fun aRefusedConnectionIsNoAnswer() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

        assertNull(exchange(port, limit = CAP_BYTES))
    }

    @Test fun aRequestThatCannotBeBuiltIsNoAnswer() {
        val answer = runBlocking {
            cappedExchange(CAP_BYTES, WAIT_MS) { throw IllegalArgumentException("unparseable address") }
        }

        assertNull(answer)
    }

    @Test fun aCallerThatLeavesIsNotHandedAnAnswer() {
        val port = serve { hold.await() }
        val returned = AtomicBoolean(false)

        runBlocking {
            val call = launch(Dispatchers.IO) {
                cappedExchange(CAP_BYTES, WAIT_MS) { client.prepareGet(url(port)) }
                returned.set(true)
            }
            delay(SHORT_MS)
            call.cancelAndJoin()
        }

        assertFalse("cancellation was swallowed into an answer", returned.get())
    }

    private fun exchange(port: Int, limit: Long, timeoutMs: Long = WAIT_MS): CappedAnswer? = runBlocking {
        cappedExchange(limit, timeoutMs) { client.prepareGet(url(port)) }
    }

    private fun url(port: Int) = "http://127.0.0.1:$port/"

    /** A host that hands every connection to [script] once its request has arrived. */
    private fun serve(script: (OutputStream) -> Unit): Int {
        val listener = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        listeners += listener
        thread(isDaemon = true) {
            while (true) {
                val socket = try {
                    listener.accept()
                } catch (_: IOException) {
                    return@thread
                }
                accepted += socket
                thread(isDaemon = true) {
                    runCatching {
                        readRequest(socket.getInputStream())
                        script(socket.getOutputStream())
                    }
                    runCatching { socket.close() }
                }
            }
        }
        return listener.localPort
    }

    /** Returns only when the client hangs up, which the end of the test does if nothing else has. */
    private fun sendWithoutEnd(out: OutputStream, sent: AtomicLong) {
        val block = ByteArray(64 * 1024)
        while (sent.get() < ENDLESS_BYTES) {
            out.write(block)
            sent.addAndGet(block.size.toLong())
        }
    }

    private fun readRequest(input: InputStream) {
        var matched = 0
        while (matched < REQUEST_END.size) {
            val next = input.read()
            if (next < 0) throw IOException("the request never finished")
            matched = if (next.toByte() == REQUEST_END[matched]) matched + 1 else if (next == '\r'.code) 1 else 0
        }
    }

    private fun head(status: String, vararg headers: String): ByteArray = buildString {
        append("HTTP/1.1 ").append(status).append("\r\n")
        headers.forEach { append(it).append("\r\n") }
        append("Connection: close\r\n\r\n")
    }.toByteArray(Charsets.US_ASCII)

    private companion object {
        const val CAP_BYTES = 64L * 1024L
        const val ENDLESS_BYTES = 1024L * 1024L * 1024L

        /** Far above any pair of loopback socket buffers, far below [ENDLESS_BYTES]. */
        const val SPILL_BYTES = 64L * 1024L * 1024L
        const val WAIT_MS = 10_000L

        /** Well inside the 15 s the engine waits on a body it was left holding. */
        const val PROMPT_MS = 5_000L
        const val SHORT_MS = 400L
        const val PATIENT_MS = 3_000L
        const val ELSEWHERE = "https://elsewhere.invalid/file"
        val REQUEST_END = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
    }
}

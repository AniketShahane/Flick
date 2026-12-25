package com.flick.receiver.net

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** The real HttpURLConnection exchange against a raw local server. */
class PhoneSubtitleHttpTest {
    private val server = ServerSocket(0)
    private val requests = CopyOnWriteArrayList<List<String>>()

    @After fun close() = server.close()

    private fun serve(handler: (Socket) -> Unit) {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use {
                        val reader = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.ISO_8859_1))
                        val head = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                        requests += head
                        runCatching { handler(it) }
                    }
                }
            }
        }
    }

    private fun respond(socket: Socket, status: String, body: ByteArray, extra: String = "") {
        socket.getOutputStream().apply {
            write("HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\n${extra}Connection: close\r\n\r\n".toByteArray())
            write(body)
            flush()
        }
    }

    private val url get() = "http://127.0.0.1:${server.localPort}/o/token/search?lang=en"

    @Test
    fun a200BodyIsReturnedWhole() = runBlocking {
        val body = """{"v":1,"status":"ok","lang":"en","results":[]}""".toByteArray()
        serve { respond(it, "200 OK", body) }
        val outcome = PhoneSubtitleHttp.exchange(url, post = false) as PhoneHttpOutcome.Answered
        assertEquals(200, outcome.status)
        assertEquals(String(body), String(outcome.body!!))
        assertTrue(requests.single().first().startsWith("GET /o/token/search?lang=en "))
    }

    @Test
    fun aFetchIsAnEmptyPost() = runBlocking {
        serve { respond(it, "200 OK", """{"v":1,"status":"attached"}""".toByteArray()) }
        val outcome = PhoneSubtitleHttp.exchange("http://127.0.0.1:${server.localPort}/o/t/fetch?id=1", post = true)
        assertTrue(PhoneSubtitleReplies.fetch(outcome) is PhoneFetchReply.Attached)
        val head = requests.single()
        assertTrue(head.first().startsWith("POST /o/t/fetch?id=1 "))
        assertTrue(head.any { it.equals("Content-Length: 0", ignoreCase = true) })
    }

    @Test
    fun a404IsAnOldPhone() = runBlocking {
        serve { respond(it, "404 Not Found", ByteArray(0)) }
        assertEquals(
            PhoneSearchReply.Failed(OnlineSubtitleFailure.PhoneTooOld),
            PhoneSubtitleReplies.search(PhoneSubtitleHttp.exchange(url, post = false)),
        )
    }

    @Test
    fun aRedirectIsNeverFollowed() = runBlocking {
        serve { respond(it, "302 Found", ByteArray(0), "Location: http://127.0.0.1:1/elsewhere\r\n") }
        assertEquals(PhoneHttpOutcome.Answered(302, null), PhoneSubtitleHttp.exchange(url, post = false))
        assertEquals(1, requests.size)
    }

    @Test
    fun aRefusedConnectionIsUnreachable() = runBlocking {
        val port = server.localPort
        server.close()
        assertEquals(
            PhoneHttpOutcome.Unreachable,
            PhoneSubtitleHttp.exchange("http://127.0.0.1:$port/o/t/search", post = false),
        )
    }

    @Test
    fun aStalledAnswerIsCutAtTheDeadline() = runBlocking {
        serve { Thread.sleep(10_000) }
        val started = System.nanoTime()
        val outcome = PhoneSubtitleHttp.exchange(url, post = false, totalDeadlineMs = 500)
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(PhoneHttpOutcome.Unreachable, outcome)
        assertTrue("took $tookMs ms", tookMs < 5_000)
    }

    @Test
    fun aStalledReadEndsAtTheReadTimeout() = runBlocking {
        serve { Thread.sleep(10_000) }
        assertEquals(PhoneHttpOutcome.Unreachable, PhoneSubtitleHttp.exchange(url, post = false, readTimeoutMs = 300))
    }

    @Test
    fun anOversizeBodyIsRefusedWithoutReadingItAll() = runBlocking {
        serve { respond(it, "200 OK", ByteArray(PhoneSubtitleReplies.MAX_BODY_BYTES + 10) { ' '.code.toByte() }) }
        assertEquals(
            PhoneSearchReply.Failed(OnlineSubtitleFailure.Unavailable),
            PhoneSubtitleReplies.search(PhoneSubtitleHttp.exchange(url, post = false)),
        )
    }

    @Test
    fun anUndeclaredEndlessBodyIsReadOnlyToTheCap() = runBlocking {
        serve { socket ->
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n".toByteArray())
            val chunk = ByteArray(4096) { ' '.code.toByte() }
            repeat(10_000) { out.write(chunk) }
        }
        val outcome = PhoneSubtitleHttp.exchange(url, post = false) as PhoneHttpOutcome.Answered
        assertEquals(PhoneSubtitleReplies.MAX_BODY_BYTES + 1, outcome.body!!.size)
        assertEquals(PhoneSearchReply.Failed(OnlineSubtitleFailure.Unavailable), PhoneSubtitleReplies.search(outcome))
    }
}

package com.flick.sender.net

import android.content.Context
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flick.sender.FlickApplication
import com.flick.sender.MediaHttpServer
import com.flick.sender.OnlineSubtitleRoutes
import com.flick.sender.SERVER_PORT
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.Socket

/**
 * The `/o/{token}/…` routes on a real Ktor CIO server (tv-subtitle-search.md §2): the Host
 * pin, the byte-identical 404, and a JSON 200 carrying exactly what the broker answered.
 */
@RunWith(AndroidJUnit4::class)
class TvSubtitleRoutesDeviceTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val served = Uri.parse("content://com.flick.sender.test/video/1")
    private var server: MediaHttpServer? = null

    private class Recording : OnlineSubtitleRoutes {
        val calls = mutableListOf<String>()
        override suspend fun search(videoToken: String, servedUri: Uri, lang: String?): String {
            calls += "search $videoToken $servedUri $lang"
            return """{"v":1,"status":"ok","lang":"en","languages":[],"results":[]}"""
        }
        override suspend fun fetch(videoToken: String, servedUri: Uri, id: String?): String {
            calls += "fetch $videoToken $servedUri $id"
            return """{"v":1,"status":"attached","label":"Français"}"""
        }
    }

    @After fun stop() {
        server?.stop()
    }

    private fun start(routes: OnlineSubtitleRoutes?): MediaHttpServer =
        MediaHttpServer(context, routes).also {
            it.start(served, TOKEN, null, HOST)
            server = it
        }

    @Test fun searchAndFetchAnswerTheBrokersJsonUnderTheVideoToken() {
        val routes = Recording()
        start(routes)

        val search = request("GET", "/o/$TOKEN/search?lang=fr-CA&id=9")
        assertEquals(200, search.status)
        assertTrue(search.header("content-type")!!.startsWith("application/json"))
        assertTrue(search.header("content-type")!!.contains("charset=utf-8", ignoreCase = true))
        assertEquals("ok", JSONObject(search.text).getString("status"))

        val fetch = request("POST", "/o/$TOKEN/fetch?id=7483920")
        assertEquals(200, fetch.status)
        assertEquals("Français", JSONObject(fetch.text).getString("label"))

        assertEquals(
            listOf("search $TOKEN $served fr-CA", "fetch $TOKEN $served 7483920"),
            routes.calls,
        )
    }

    @Test fun aForeignHostIsRefusedBeforeTheToken() {
        val routes = Recording()
        start(routes)
        assertEquals(403, request("GET", "/o/$TOKEN/search", host = "flick.example:$SERVER_PORT").status)
        assertEquals(403, request("POST", "/o/$TOKEN/fetch?id=1", host = "localhost:$SERVER_PORT").status)
        assertTrue(routes.calls.isEmpty())
    }

    @Test fun everyMissIsTheVideoRoutesByteIdentical404() {
        val routes = Recording()
        start(routes)
        val reference = request("GET", "/v/not-the-token")
        assertEquals(404, reference.status)
        for (miss in listOf(
            request("GET", "/o/not-the-token/search"),
            request("POST", "/o/not-the-token/fetch?id=1"),
            request("GET", "/o/${TOKEN}x/search"),
        )) {
            assertEquals(404, miss.status)
            assertArrayEquals(reference.body, miss.body)
            assertEquals(reference.header("content-type"), miss.header("content-type"))
        }
        assertTrue(routes.calls.isEmpty())
    }

    @Test fun aServerWithNoBrokerAnswersTheSame404() {
        start(null)
        val reference = request("GET", "/v/not-the-token")
        val miss = request("GET", "/o/$TOKEN/search")
        assertEquals(404, miss.status)
        assertArrayEquals(reference.body, miss.body)
    }

    @Test fun theAppsOwnBrokerAnswersStaleWhenItsCoordinatorIsNotCasting() {
        val coordinator = (context.applicationContext as FlickApplication).coordinator
        start(coordinator.tvSubtitleRoutes)
        val search = request("GET", "/o/$TOKEN/search?lang=en")
        assertEquals(200, search.status)
        assertEquals("""{"v":1,"status":"stale"}""", search.text)
        val fetch = request("POST", "/o/$TOKEN/fetch?id=1")
        assertEquals(200, fetch.status)
        assertEquals("""{"v":1,"status":"stale"}""", fetch.text)
    }

    private class Response(val status: Int, val headers: List<Pair<String, String>>, val body: ByteArray) {
        val text get() = body.toString(Charsets.UTF_8)
        fun header(name: String) = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
    }

    /** A raw HTTP/1.1 exchange, so the Host header is exactly the one written here. */
    private fun request(method: String, path: String, host: String = "$HOST:$SERVER_PORT"): Response =
        Socket(HOST, SERVER_PORT).use { socket ->
            socket.soTimeout = 10_000
            val head = "$method $path HTTP/1.1\r\nHost: $host\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val raw = ByteArrayOutputStream().also { socket.getInputStream().copyTo(it) }.toByteArray()
            val split = raw.indexOfHeaderEnd()
            val lines = String(raw, 0, split, Charsets.ISO_8859_1).split("\r\n")
            val status = lines.first().split(' ')[1].toInt()
            val headers = lines.drop(1).filter { ':' in it }
                .map { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
            Response(status, headers, decodeBody(raw.copyOfRange(split + 4, raw.size), headers))
        }

    private fun ByteArray.indexOfHeaderEnd(): Int {
        for (i in 0..size - 4) {
            if (this[i] == '\r'.code.toByte() && this[i + 1] == '\n'.code.toByte() &&
                this[i + 2] == '\r'.code.toByte() && this[i + 3] == '\n'.code.toByte()
            ) return i
        }
        error("no header end")
    }

    private fun decodeBody(bytes: ByteArray, headers: List<Pair<String, String>>): ByteArray {
        val chunked = headers.any { it.first.equals("transfer-encoding", true) && it.second.contains("chunked", true) }
        if (!chunked) return bytes
        val out = ByteArrayOutputStream()
        var at = 0
        while (true) {
            var end = at
            while (bytes[end] != '\r'.code.toByte()) end++
            val size = String(bytes, at, end - at, Charsets.US_ASCII).substringBefore(';').trim().toInt(16)
            if (size == 0) return out.toByteArray()
            out.write(bytes, end + 2, size)
            at = end + 2 + size + 2
        }
    }

    private companion object {
        const val HOST = "127.0.0.1"
        const val TOKEN = "AAAAAAAAAAAAAAAAAAAAAA"
    }
}

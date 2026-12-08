package com.flick.sender.selfupdate

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The two GitHub requests against a raw socket server that does what a real one may: send
 * headers and then stall, close early, or send too much. Every early exit must end promptly
 * rather than waiting out the call's timeout (Ktor 3.4.4 can block on an unread body).
 */
class SelfUpdateHttpTest {

    private val servers = CopyOnWriteArrayList<ServerSocket>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val clients = CopyOnWriteArrayList<HttpClient>()
    private val temp = File.createTempFile("selfupdate", ".part").also { it.deleteOnExit() }

    @After fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        servers.forEach { runCatching { it.close() } }
        clients.forEach { runCatching { it.close() } }
        temp.delete()
    }

    /** Answers every request on its own thread with [respond], then holds the socket open until teardown. */
    private fun serve(respond: (OutputStream) -> Unit): String {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        servers += server
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets += socket
                thread(isDaemon = true) {
                    runCatching {
                        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        while (input.readLine()?.isNotEmpty() == true) Unit
                        respond(socket.getOutputStream())
                        socket.getOutputStream().flush()
                    }
                }
            }
        }
        return "http://127.0.0.1:${server.localPort}/x"
    }

    private fun http(): SelfUpdateHttp {
        val client = HttpClient(CIO) {
            install(HttpTimeout) {
                connectTimeoutMillis = SLOW_MS
                socketTimeoutMillis = SLOW_MS
            }
        }
        clients += client
        return SelfUpdateHttp(client, log = {}, requireHttps = false, manifestTimeoutMs = SLOW_MS, downloadTimeoutMs = SLOW_MS)
    }

    private fun head(status: String, contentLength: Long?): ByteArray =
        // Without a length the body runs to the connection's close.
        ("HTTP/1.1 $status\r\n" + (contentLength?.let { "Content-Length: $it\r\n" } ?: "Connection: close\r\n") + "\r\n")
            .toByteArray(Charsets.ISO_8859_1)

    private fun <T> prompt(block: suspend () -> T): T = runBlocking {
        val started = System.nanoTime()
        val result = withContext(Dispatchers.IO) { block() }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $ms ms, against a $SLOW_MS ms timeout", ms < PROMPT_MS)
        result
    }

    private val body = ByteArray(300_000) { (it * 31).toByte() }
    private val manifest = ReleaseManifest(
        versionCode = 1250,
        versionName = "1.0.1250",
        commit = "a".repeat(40),
        size = body.size.toLong(),
        sha256 = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) },
        signer = "c".repeat(64),
    )

    // --- Manifest ----------------------------------------------------------------

    @Test fun aNotFoundWithAStalledBodyEndsPromptlyAsNotPublished() {
        val url = serve { it.write(head("404 Not Found", 1_000_000)); it.write(ByteArray(10)); it.flush(); Thread.sleep(STALL_MS) }
        assertEquals(ManifestFetch.NotPublished, prompt { http().fetchManifest(url) })
    }

    @Test fun aServerErrorWithAStalledBodyEndsPromptlyAsUnreachable() {
        val url = serve { it.write(head("503 Service Unavailable", 1_000_000)); it.flush(); Thread.sleep(STALL_MS) }
        assertEquals(ManifestFetch.Unreachable, prompt { http().fetchManifest(url) })
    }

    @Test fun anAnnouncedOversizedManifestEndsPromptlyAsMalformed() {
        val url = serve { it.write(head("200 OK", 5_000)); it.flush(); Thread.sleep(STALL_MS) }
        assertEquals(ManifestFetch.Malformed, prompt { http().fetchManifest(url) })
    }

    @Test fun aManifestGrowingPastTheCapMidStreamEndsPromptlyAsMalformed() {
        val url = serve { it.write(head("200 OK", null)); it.write(ByteArray(5_000) { ' '.code.toByte() }); it.flush(); Thread.sleep(STALL_MS) }
        assertEquals(ManifestFetch.Malformed, prompt { http().fetchManifest(url) })
    }

    @Test fun aValidManifestIsFound() {
        val json = """{"schema":1,"versionCode":1250,"versionName":"1.0.1250","commit":"${"a".repeat(40)}","apk":"flick-phone.apk","size":1,"sha256":"${"b".repeat(64)}","signer":"${"c".repeat(64)}"}"""
            .toByteArray()
        val url = serve { it.write(head("200 OK", json.size.toLong())); it.write(json) }
        val found = prompt { http().fetchManifest(url) }
        assertTrue(found.toString(), found is ManifestFetch.Found)
    }

    // --- APK ---------------------------------------------------------------------

    @Test fun theWholeApkDownloads() {
        val url = serve { it.write(head("200 OK", body.size.toLong())); it.write(body) }
        assertNull(prompt { http().download(url, manifest, temp) {} })
        assertEquals(body.size.toLong(), temp.length())
    }

    @Test fun aNonOkApkResponseWithAStalledBodyEndsPromptly() {
        val url = serve { it.write(head("404 Not Found", 1_000_000)); it.flush(); Thread.sleep(STALL_MS) }
        assertEquals(SelfUpdateProblem.DOWNLOAD, prompt { http().download(url, manifest, temp) {} })
    }

    @Test fun anAnnouncedOversizedApkEndsPromptly() {
        val url = serve { it.write(head("200 OK", body.size + 1L)); it.flush(); Thread.sleep(STALL_MS) }
        assertEquals(SelfUpdateProblem.TOO_LARGE, prompt { http().download(url, manifest, temp) {} })
    }

    @Test fun anApkGrowingPastItsSizeMidStreamEndsPromptly() {
        val url = serve { it.write(head("200 OK", null)); it.write(body); it.write(ByteArray(70_000)); it.flush(); Thread.sleep(STALL_MS) }
        assertEquals(SelfUpdateProblem.TOO_LARGE, prompt { http().download(url, manifest, temp) {} })
    }

    @Test fun aBodyCutShortIsNeverASuccess() {
        val url = serve { out ->
            out.write(head("200 OK", body.size.toLong()))
            out.write(body, 0, body.size / 2)
            out.flush()
            out.close()
        }
        val problem = prompt { http().download(url, manifest, temp) {} }
        assertTrue("$problem", problem == SelfUpdateProblem.DOWNLOAD || problem == SelfUpdateProblem.HASH)
    }

    @Test fun wrongBytesOfTheRightLengthFailTheHash() {
        val url = serve { it.write(head("200 OK", body.size.toLong())); it.write(ByteArray(body.size)) }
        assertEquals(SelfUpdateProblem.HASH, prompt { http().download(url, manifest, temp) {} })
    }

    // --- Cancellation ----------------------------------------------------------------

    @Test fun aCancelledCallInALiveCallerIsItsOutcome() = runBlocking {
        assertEquals(SelfUpdateProblem.DOWNLOAD, afterCancelledCall(SelfUpdateProblem.DOWNLOAD))
    }

    @Test fun aCancelledCallerStillStops() = runBlocking {
        val run = async {
            kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.cancel()
            afterCancelledCall(SelfUpdateProblem.DOWNLOAD)
        }
        try {
            run.await()
            fail("a cancelled caller went on")
        } catch (_: CancellationException) {
        }
    }

    private companion object {
        const val SLOW_MS = 20_000L
        const val PROMPT_MS = 8_000L
        const val STALL_MS = 25_000L
    }
}

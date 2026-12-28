package com.flick.sender.logs.upload

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * [HttpTransport] over Ktor CIO: no redirects followed, 30 s per request, HTTPS only unless a
 * test hands it a loopback stand-in. Answers are read to at most [MAX_BODY] bytes.
 */
internal class KtorTransport(
    private val requireHttps: Boolean = true,
    private val timeoutMs: Long = TIMEOUT_MS,
) : HttpTransport {

    private val client: HttpClient by lazy {
        HttpClient(CIO) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = timeoutMs
                connectTimeoutMillis = timeoutMs
                socketTimeoutMillis = timeoutMs
            }
        }
    }

    override suspend fun send(request: HttpRequest): HttpReply {
        if (requireHttps && !request.url.startsWith("https://")) throw IOException("not https")
        var reply: HttpReply? = null
        try {
            client.prepareRequest(request.url) {
                method = HttpMethod.parse(request.method)
                for ((name, value) in request.headers) header(name, value)
                request.body?.let { setBody(TextContent(it, ContentType.Application.Json)) }
            }.execute { response ->
                val body = response.bodyAsChannel().readCapped(MAX_BODY)
                val headers = HashMap<String, String>()
                for (name in response.headers.names()) response.headers[name]?.let { headers[name.lowercase()] = it }
                reply = HttpReply(response.status.value, headers, body)
                runCatching { response.bodyAsChannel().cancel(null) }
            }
        } catch (e: CancellationException) {
            // CIO can end a call it cancelled itself with this in a caller nobody cancelled.
            currentCoroutineContext().ensureActive()
            reply?.let { return it }
            throw IOException("cancelled")
        } catch (e: IOException) {
            reply?.let { return it }
            throw e
        } catch (e: Exception) {
            reply?.let { return it }
            throw IOException(e.javaClass.simpleName)
        }
        return reply ?: throw IOException("no answer")
    }

    fun close() {
        runCatching { client.close() }
    }

    private suspend fun ByteReadChannel.readCapped(limit: Int): String {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(4_096)
        while (out.size() < limit) {
            val read = readAvailable(chunk, 0, minOf(chunk.size, limit - out.size()))
            if (read < 0) break
            if (read == 0) {
                if (isClosedForRead) break else continue
            }
            out.write(chunk, 0, read)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    companion object {
        const val TIMEOUT_MS = 30_000L
        const val MAX_BODY = 64 * 1024
    }
}

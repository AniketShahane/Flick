package com.flick.sender.net

import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

/**
 * What one request came back with. [body] is read for a 200 alone; null there means the
 * transfer failed or ran out of time.
 */
internal class CappedAnswer(val status: Int, val location: String?, val body: CappedBody?)

/**
 * A body that was read. [bytes] is null when it proved larger than its cap — kept distinct
 * from a null [CappedBody], which means the transfer itself failed.
 */
internal class CappedBody(val bytes: ByteArray?)

/**
 * One request, its body read under [limit] as it arrives.
 *
 * The request must be a statement run through its streaming `execute`. `HttpClient.get` and
 * `post` return only once the whole body is in memory, so a cap applied to their response
 * bounds nothing: the oversized body was downloaded and held before the cap was asked.
 *
 * The answer has [timeoutMs] to begin and its body has the same again, each on its own
 * clock. Null on every transport fault or timeout, so no raw exception text can reach the
 * UI. Cancellation is re-thrown: it is the caller leaving, not a failure.
 *
 * [prepare] runs inside the same guard because building the request can itself throw, on an
 * address Ktor cannot parse.
 *
 * A host refused for size is not hung up on at once. Ktor closes the socket at its
 * selector's next pass, which an idle client makes only on its next request or its close;
 * until then the connection stands unread, the host able to send nothing more.
 */
internal suspend fun cappedExchange(
    limit: Long,
    timeoutMs: Long,
    prepare: suspend () -> HttpStatement,
): CappedAnswer? = try {
    coroutineScope {
        val unanswered = launch {
            delay(timeoutMs)
            throw Unanswered()
        }
        prepare().execute { response ->
            unanswered.cancel()
            val status = response.status.value
            CappedAnswer(
                status = status,
                location = response.headers[HttpHeaders.Location],
                body = if (status == 200) response.bodyAsChannel().readBody(limit, timeoutMs) else null,
            )
        }
    }
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (_: Exception) {
    null
}

/** Fails the exchange from outside it, which a timeout wrapped around `execute` could not stop doing once answered. */
private class Unanswered : Exception()

private suspend fun ByteReadChannel.readBody(limit: Long, timeoutMs: Long): CappedBody? = try {
    withTimeoutOrNull(timeoutMs) { CappedBody(readCapped(limit)) }
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (_: Exception) {
    null
} finally {
    // Ktor fills this channel from a pump of its own and `execute` does not return until
    // that pump has ended. Abandoned with bytes still to come, the pump can wait on a reader
    // that has left, and then the wait lasts the engine's whole request timeout (15 s).
    cancel()
}

/** Reads at most [limit] bytes; null once the body proves larger than that. */
private suspend fun ByteReadChannel.readCapped(limit: Long): ByteArray? {
    val out = ByteArrayOutputStream()
    val chunk = ByteArray(READ_CHUNK_BYTES)
    while (true) {
        val read = readAvailable(chunk, 0, chunk.size)
        if (read < 0) break
        if (read == 0) {
            if (isClosedForRead) break else continue
        }
        if (out.size().toLong() + read > limit) return null
        out.write(chunk, 0, read)
    }
    return out.toByteArray()
}

private const val READ_CHUNK_BYTES = 16 * 1024

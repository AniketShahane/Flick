package com.flick.sender.selfupdate

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.contentLength
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Ktor CIO can end a call it cancelled itself with a CancellationException in a caller nobody
 * cancelled. Rethrows only when this coroutine really was cancelled; otherwise [outcome].
 */
internal suspend fun <T> afterCancelledCall(outcome: T): T {
    currentCoroutineContext().ensureActive()
    return outcome
}

/**
 * The two GitHub requests (phone-updates.md §4), apart from Android. Blocking: callers run it
 * on an IO dispatcher. Measured on Ktor 3.4.4: leaving `execute` with the body unread can
 * block until a timeout, so every early exit cancels the response and its body; and a body cut
 * short can arrive as a normal end, so length and hash are always checked.
 */
internal class SelfUpdateHttp(
    private val client: HttpClient,
    private val log: (String) -> Unit,
    private val requireHttps: Boolean = true,
    private val manifestTimeoutMs: Long = MANIFEST_TIMEOUT_MS,
    private val downloadTimeoutMs: Long = DOWNLOAD_TIMEOUT_MS,
) {
    suspend fun fetchManifest(url: String): ManifestFetch {
        var outcome: ManifestFetch? = null
        try {
            client.prepareGet(url) {
                header(HttpHeaders.UserAgent, USER_AGENT)
                timeout { requestTimeoutMillis = manifestTimeoutMs }
            }.execute { response ->
                val found = when {
                    !landedSafely(response) -> ManifestFetch.Unreachable
                    response.status == HttpStatusCode.NotFound -> ManifestFetch.NotPublished
                    response.status != HttpStatusCode.OK -> ManifestFetch.Unreachable
                    (response.contentLength() ?: 0L) > ReleaseManifestFormat.MAX_MANIFEST_BYTES -> ManifestFetch.Malformed
                    else -> {
                        val bytes = response.bodyAsChannel().readCapped(ReleaseManifestFormat.MAX_MANIFEST_BYTES)
                        bytes?.let(ReleaseManifestFormat::parse)?.let(ManifestFetch::Found) ?: ManifestFetch.Malformed
                    }
                }
                outcome = found
                if (found !is ManifestFetch.Found) response.abandon()
            }
        } catch (e: CancellationException) {
            if (outcome == null) log("manifest fetch cancelled")
            return afterCancelledCall(outcome ?: ManifestFetch.Unreachable)
        } catch (e: Exception) {
            if (outcome == null) log("manifest fetch failed error=${e.javaClass.simpleName}")
        }
        return outcome ?: ManifestFetch.Unreachable
    }

    /** Streams at most [ReleaseManifest.size] bytes into [part], hashing as it goes; null when the file is whole and matches. */
    suspend fun download(
        url: String,
        manifest: ReleaseManifest,
        part: File,
        onProgress: suspend (bytes: Long) -> Unit,
    ): SelfUpdateProblem? {
        var decided = false
        var outcome: SelfUpdateProblem? = null
        try {
            client.prepareGet(url) {
                header(HttpHeaders.UserAgent, USER_AGENT)
                timeout { requestTimeoutMillis = downloadTimeoutMs }
            }.execute { response ->
                val problem = when {
                    !landedSafely(response) || response.status != HttpStatusCode.OK -> SelfUpdateProblem.DOWNLOAD
                    (response.contentLength() ?: manifest.size) > manifest.size -> SelfUpdateProblem.TOO_LARGE
                    else -> receive(response.bodyAsChannel(), part, manifest, onProgress)
                }
                outcome = problem
                decided = true
                if (problem != null) response.abandon()
            }
        } catch (e: CancellationException) {
            if (!decided) log("download cancelled")
            return afterCancelledCall(if (decided) outcome else SelfUpdateProblem.DOWNLOAD)
        } catch (e: Exception) {
            if (!decided) log("download failed error=${e.javaClass.simpleName}")
            if (!decided) return SelfUpdateProblem.DOWNLOAD
        }
        return if (decided) outcome else SelfUpdateProblem.DOWNLOAD
    }

    private suspend fun receive(
        channel: ByteReadChannel,
        part: File,
        manifest: ReleaseManifest,
        onProgress: suspend (Long) -> Unit,
    ): SelfUpdateProblem? {
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var reported = -1L
        FileOutputStream(part).use { out ->
            val buffer = ByteArray(COPY_BUFFER)
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read < 0) break
                if (read == 0) {
                    if (channel.isClosedForRead) break else continue
                }
                if (written + read > manifest.size) return SelfUpdateProblem.TOO_LARGE
                out.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                written += read
                if (written - reported >= PROGRESS_STEP || written == manifest.size) {
                    reported = written
                    onProgress(written)
                }
            }
            out.fd.sync()
        }
        if (written != manifest.size) return SelfUpdateProblem.DOWNLOAD
        if (hexOf(digest.digest()) != manifest.sha256) return SelfUpdateProblem.HASH
        return null
    }

    private fun landedSafely(response: HttpResponse): Boolean =
        !requireHttps || response.call.request.url.protocol == URLProtocol.HTTPS

    private suspend fun HttpResponse.abandon() {
        runCatching { bodyAsChannel().cancel(null) }
        cancel()
    }

    private suspend fun ByteReadChannel.readCapped(limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(1_024)
        while (true) {
            val read = readAvailable(chunk, 0, chunk.size)
            if (read < 0) break
            if (read == 0) {
                if (isClosedForRead) break else continue
            }
            if (out.size() + read > limit) return null
            out.write(chunk, 0, read)
        }
        return out.toByteArray()
    }

    companion object {
        const val USER_AGENT = "Flick-Android"
        const val COPY_BUFFER = 64 * 1024
        const val PROGRESS_STEP = 256L * 1024
        const val MANIFEST_TIMEOUT_MS = 30_000L
        const val DOWNLOAD_TIMEOUT_MS = 20L * 60 * 1000
    }
}

internal fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

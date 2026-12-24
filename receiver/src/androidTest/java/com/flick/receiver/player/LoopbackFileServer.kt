package com.flick.receiver.player

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Stands in for the phone's HTTP server: whole files by path, single byte ranges, 404
 * for anything else, one request per connection.
 */
internal class LoopbackFileServer(private val routes: Map<String, ByteArray>) : Closeable {

    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val pool: ExecutorService = Executors.newCachedThreadPool()

    /** Every request path in arrival order. */
    val requests = CopyOnWriteArrayList<String>()

    val origin: String get() = "http://127.0.0.1:${socket.localPort}"

    init {
        pool.execute {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: IOException) { return@execute }
                pool.execute { serve(client) }
            }
        }
    }

    private fun serve(client: Socket) = client.use { connection ->
        try {
            val input = BufferedInputStream(connection.getInputStream())
            val requestLine = readLine(input) ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            val path = requestLine.split(' ').getOrNull(1) ?: return
            requests += path
            val out = connection.getOutputStream()
            val body = routes[path]
            if (body == null) {
                out.write(head("404 Not Found", 0, emptyList()))
                out.flush()
                return
            }
            val range = headers["range"]?.let { parseRange(it, body.size.toLong()) }
            if (range == null) {
                out.write(head("200 OK", body.size.toLong(), listOf("Accept-Ranges: bytes")))
                out.write(body)
            } else if (range.first >= body.size) {
                out.write(head("416 Range Not Satisfiable", 0, listOf("Content-Range: bytes */${body.size}")))
            } else {
                val length = range.last - range.first + 1
                out.write(
                    head(
                        "206 Partial Content",
                        length,
                        listOf("Accept-Ranges: bytes", "Content-Range: bytes ${range.first}-${range.last}/${body.size}"),
                    ),
                )
                out.write(body, range.first.toInt(), length.toInt())
            }
            out.flush()
        } catch (_: IOException) {
            // The player closes a range it no longer wants mid-body; that is not a failure.
        }
    }

    private fun head(status: String, length: Long, extra: List<String>): ByteArray =
        (listOf("HTTP/1.1 $status", "Content-Length: $length", "Connection: close") + extra)
            .joinToString(separator = "\r\n", postfix = "\r\n\r\n")
            .toByteArray(Charsets.US_ASCII)

    /** `bytes=a-` or `bytes=a-b`, clamped to the file; null for anything else. */
    private fun parseRange(value: String, size: Long): LongRange? {
        val match = Regex("""bytes=(\d+)-(\d*)""").matchEntire(value.trim()) ?: return null
        val start = match.groupValues[1].toLong()
        val end = match.groupValues[2].toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
        return start..maxOf(start, end)
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (line.isEmpty()) null else line.toString()
            if (byte == '\n'.code) return line.toString().trimEnd('\r')
            line.append(byte.toChar())
        }
    }

    override fun close() {
        socket.close()
        pool.shutdownNow()
    }
}

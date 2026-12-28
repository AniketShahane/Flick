package com.flick.sender.logs.upload

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Cuts a batch's body into parts whose gzip, header included, is at most [limit] bytes
 * (log-upload contract §6.2). Lines go in whole; a part that continues a device or section
 * repeats its `#### ` and `== ` lines. Each body is compressed as it fills, with sync
 * flushes measuring the exact size so far, so only compressed bytes stay in memory.
 */
internal class BatchParts(private val limit: Int = LIMIT, private val reserve: Int = HEADER_RESERVE) {

    private val bodies = ArrayList<ByteArray>()
    private var device: String? = null
    private var section: String? = null

    private var buffer = ByteArrayOutputStream()
    private var gzip = GZIPOutputStream(buffer, BUFFER, true)
    private var exact = 0L
    private var pending = 0L
    private var lines = 0

    /** Starts a device block: a blank line, then `#### <label>`. */
    fun device(label: String) {
        device = label
        section = null
        write("\n#### $label\n".toByteArray(StandardCharsets.UTF_8), context = true)
    }

    fun section(name: String) {
        section = name
        write("== $name\n".toByteArray(StandardCharsets.UTF_8), context = true)
    }

    fun line(text: String) {
        val cut = if (text.length > MAX_LINE_CHARS) text.substring(0, MAX_LINE_CHARS) + " (cut)" else text
        write((cut + "\n").toByteArray(StandardCharsets.UTF_8), context = false)
    }

    /** Every part's body, compressed, in order. */
    fun finish(): List<ByteArray> {
        if (lines > 0 || bodies.isEmpty()) close()
        return bodies.toList()
    }

    /** A part is only ever cut before a content line; headers are small enough for the reserve. */
    private fun write(bytes: ByteArray, context: Boolean) {
        if (!context && bound(pending + bytes.size) > room()) {
            gzip.flush()
            exact = buffer.size().toLong()
            pending = 0L
            if (lines > 0 && bound(bytes.size.toLong()) > room()) {
                close()
                open()
            }
        }
        gzip.write(bytes)
        pending += bytes.size
        if (!context) lines++
    }

    private fun room(): Long = limit.toLong() - reserve - exact

    /** Deflate's worst case for [raw] new bytes, sync flush and stored-block headers included. */
    private fun bound(raw: Long): Long = raw + raw / 1_000L + 64L

    private fun close() {
        gzip.close()
        bodies += buffer.toByteArray()
    }

    /** A new part, carrying on the device and section the last one was in. */
    private fun open() {
        buffer = ByteArrayOutputStream()
        gzip = GZIPOutputStream(buffer, BUFFER, true)
        exact = 0L
        pending = 0L
        lines = 0
        val carried = StringBuilder()
        device?.let { carried.append("\n#### ").append(it).append('\n') }
        section?.let { carried.append("== ").append(it).append('\n') }
        if (carried.isNotEmpty()) {
            val bytes = carried.toString().toByteArray(StandardCharsets.UTF_8)
            gzip.write(bytes)
            pending += bytes.size
        }
    }

    companion object {
        const val LIMIT = 700 * 1024
        /** Room left in each part for its header and for compressing header and body as one stream. */
        const val HEADER_RESERVE = 16 * 1024
        const val MAX_LINE_CHARS = 16 * 1024
        private const val BUFFER = 64 * 1024

        /**
         * One part file: [header] and the body as one gzip stream. Should that ever come out
         * larger than [limit], the header goes in a gzip member of its own ahead of the body's
         * (RFC 1952 allows several), which the reserve always leaves room for.
         */
        fun file(header: String, body: ByteArray, limit: Int = LIMIT): ByteArray {
            val out = ByteArrayOutputStream(body.size + 1024)
            GZIPOutputStream(out, BUFFER).use { gz ->
                gz.write(header.toByteArray(StandardCharsets.UTF_8))
                GZIPInputStream(ByteArrayInputStream(body), BUFFER).use { it.copyTo(gz, BUFFER) }
            }
            if (out.size() <= limit) return out.toByteArray()
            val joined = ByteArrayOutputStream(body.size + 1024)
            GZIPOutputStream(joined, BUFFER).use { it.write(header.toByteArray(StandardCharsets.UTF_8)) }
            joined.write(body)
            return joined.toByteArray()
        }
    }
}

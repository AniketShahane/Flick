package com.flick.sender.logs

import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The detailed log on disk (log-upload contract §2): `current.log`, rotated past [maxBytes]
 * into `old-<UTC stamp>.log`; the oldest of those go while the folder is over [capBytes] or
 * older than [maxAgeMs]. Every write runs on one daemon thread; a write failure loses lines,
 * never the caller.
 */
internal class DiskLog(
    private val dir: File,
    private val maxBytes: Long = MAX_BYTES,
    private val flushDelayMs: Long = FLUSH_DELAY_MS,
    private val capBytes: Long = CAP_BYTES,
    private val maxAgeMs: Long = MAX_AGE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "flick-disklog").apply { isDaemon = true }
    }

    // Writer thread only.
    private var out: BufferedWriter? = null
    private var size = 0L
    private var pendingFlush: ScheduledFuture<*>? = null
    private var broken = false
    private var tidied = false

    val current: File get() = File(dir, CURRENT)

    /** [urgent] lines (W and E) are flushed at once; the rest within [flushDelayMs]. */
    fun append(line: String, urgent: Boolean) = appendAll(listOf(line), urgent)

    fun appendAll(lines: List<String>, urgent: Boolean) {
        submit {
            for (line in lines) {
                // Rotation closes the writer mid-batch, so each line asks for the open one.
                val writer = open() ?: return@submit
                val text = line + "\n"
                writer.write(text)
                size += text.toByteArray(StandardCharsets.UTF_8).size
                if (size > maxBytes) rotate()
            }
            if (urgent) flushNow() else scheduleFlush()
        }
    }

    /** Waits at most [timeoutMs] for every queued line to reach the file. */
    fun flushSync(timeoutMs: Long): Boolean {
        val done = CountDownLatch(1)
        submit {
            try {
                flushNow()
            } finally {
                done.countDown()
            }
        }
        return runCatching { done.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    /**
     * Every segment, oldest first, opened on the writer thread right after a flush, so a
     * rotation or a prune after this returns cannot take lines from under the reader. The
     * caller closes it. Null when the writer did not answer in time.
     */
    fun segments(timeoutMs: Long): Segments? {
        val result = AtomicReference<Segments?>(null)
        val done = CountDownLatch(1)
        submit {
            try {
                flushNow()
                tidy()
                val opened = ArrayList<Segment>()
                for (file in segmentFiles()) {
                    runCatching { opened += Segment(file.name, FileInputStream(file), file.length()) }
                }
                result.set(Segments(opened))
            } finally {
                done.countDown()
            }
        }
        runCatching { done.await(timeoutMs, TimeUnit.MILLISECONDS) }
        val segments = result.get()
        // Answered after the wait gave up: nobody will close it.
        if (segments == null) submit { result.get()?.close() }
        return segments
    }

    /** Every kept line, oldest first, after a flush; null when the writer did not answer in time. */
    fun readLines(timeoutMs: Long): List<String>? = segments(timeoutMs)?.use { segments ->
        segments.files.flatMap { it.readLines() }
    }

    /**
     * The newest lines, oldest first: segments are read newest first until about [budgetBytes]
     * of UTF-8 is on hand, so a report never holds the whole folder.
     */
    fun readNewest(budgetBytes: Long, timeoutMs: Long): List<String>? = segments(timeoutMs)?.use { segments ->
        newest(segments.files, budgetBytes)
    }

    private fun open(): BufferedWriter? {
        out?.let { return it }
        if (broken) return null
        return runCatching {
            dir.mkdirs()
            tidy()
            val file = current
            size = if (file.exists()) file.length() else 0L
            BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), StandardCharsets.UTF_8), BUFFER_CHARS)
        }.onFailure { broken = true }.getOrNull()?.also { out = it }
    }

    /** Once per process: an older build's `previous.log` becomes a segment, then the old ones are pruned. */
    private fun tidy() {
        if (tidied) return
        tidied = true
        runCatching {
            val previous = File(dir, PREVIOUS)
            if (previous.isFile) {
                val target = freeSegment(previous.lastModified())
                if (!previous.renameTo(target)) previous.delete()
            }
            prune()
        }
    }

    private fun rotate() {
        runCatching { out?.close() }
        out = null
        runCatching {
            if (!current.renameTo(freeSegment(clock()))) current.delete()
        }
        size = 0L
        runCatching { prune() }
    }

    /**
     * `old-<stamp>.log` at [atMs], but never before the newest segment: after the clock steps
     * back, names must still sort oldest first, or pruning would take the newest lines.
     */
    private fun freeSegment(atMs: Long): File {
        val newest = oldSegments().lastOrNull()?.let { stampOf(it.name) }
        var stamp = if (newest != null && newest >= atMs) newest + 1 else atMs
        while (true) {
            val file = File(dir, segmentName(stamp))
            if (!file.exists()) return file
            stamp++
        }
    }

    private fun prune() {
        val olds = oldSegments()
        var total = dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
        val now = clock()
        for (file in olds) {
            if (total <= capBytes && now - file.lastModified() <= maxAgeMs) break
            val length = file.length()
            if (file.delete()) total -= length
        }
    }

    private fun oldSegments(): List<File> =
        dir.listFiles { file -> file.isFile && SEGMENT.matches(file.name) }.orEmpty().sortedBy { it.name }

    private fun segmentFiles(): List<File> = oldSegments() + listOf(current).filter { it.isFile }

    private fun flushNow() {
        pendingFlush?.cancel(false)
        pendingFlush = null
        runCatching { out?.flush() }.onFailure {
            runCatching { out?.close() }
            out = null
        }
    }

    private fun scheduleFlush() {
        if (pendingFlush != null) return
        pendingFlush = runCatching {
            executor.schedule({ runCatching { pendingFlush = null; flushNow() } }, flushDelayMs, TimeUnit.MILLISECONDS)
        }.getOrNull()
    }

    private fun submit(task: () -> Unit) {
        runCatching { executor.execute { runCatching(task) } }
    }

    /** One segment as it was when [segments] opened it: at most [length] bytes, so only whole lines. */
    class Segment(val name: String, private val stream: InputStream, val length: Long) : Closeable {
        fun lineSequence(): Sequence<String> = Limited(stream, length).bufferedReader(StandardCharsets.UTF_8).lineSequence()

        fun readLines(): List<String> = runCatching { lineSequence().toList() }.getOrDefault(emptyList())

        override fun close() {
            runCatching { stream.close() }
        }
    }

    class Segments(val files: List<Segment>) : Closeable {
        /** Every line of every segment, oldest first, read as the sequence is walked. */
        fun lines(): Sequence<String> = files.asSequence().flatMap { segment ->
            runCatching { segment.lineSequence() }.getOrDefault(emptySequence())
        }

        override fun close() = files.forEach { it.close() }
    }

    private class Limited(input: InputStream, private var left: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (left <= 0L) return -1
            val read = super.read()
            if (read >= 0) left--
            return read
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0L) return -1
            val read = super.read(b, off, minOf(len.toLong(), left).toInt())
            if (read > 0) left -= read
            return read
        }
    }

    companion object {
        const val CURRENT = "current.log"
        const val PREVIOUS = "previous.log"
        const val MAX_BYTES = 1024L * 1024L
        const val CAP_BYTES = 24L * 1024L * 1024L
        const val MAX_AGE_MS = 9L * 24L * 60L * 60L * 1000L
        const val FLUSH_DELAY_MS = 2_000L
        private const val BUFFER_CHARS = 8 * 1024

        private val SEGMENT = Regex("""old-\d{8}T\d{9}\.log""")

        private val TIMESTAMP: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

        private val SEGMENT_STAMP: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS", Locale.US).withZone(ZoneOffset.UTC)

        fun iso(epochMs: Long): String = TIMESTAMP.format(Instant.ofEpochMilli(epochMs))

        fun stampOf(name: String): Long? = runCatching {
            Instant.from(SEGMENT_STAMP.parse(name.removePrefix("old-").removeSuffix(".log"))).toEpochMilli()
        }.getOrNull()

        fun segmentName(epochMs: Long): String = "old-" + SEGMENT_STAMP.format(Instant.ofEpochMilli(epochMs)) + ".log"

        /** `<UTC ISO-8601 millis> <level letter> [<area>] <message>`. */
        fun line(epochMs: Long, level: Char, area: String, message: String): String =
            "${iso(epochMs)} $level [$area] $message"

        /** Newest segments first until [budgetBytes] is reached, returned oldest first. */
        internal fun newest(segments: List<Segment>, budgetBytes: Long): List<String> {
            val chunks = ArrayList<List<String>>()
            var used = 0L
            for (segment in segments.asReversed()) {
                if (used >= budgetBytes) break
                val lines = segment.readLines()
                chunks += lines
                used += lines.sumOf { it.toByteArray(StandardCharsets.UTF_8).size + 1L }
            }
            return chunks.asReversed().flatten()
        }
    }
}

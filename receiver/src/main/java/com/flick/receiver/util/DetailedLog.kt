package com.flick.receiver.util

import com.flick.receiver.logs.DeviceReport
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object LogStamp {
    private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    fun utc(atEpochMs: Long): String = STAMP.format(Instant.ofEpochMilli(atEpochMs))
}

/**
 * `flick-log/current.log` and its rotated `old-<UTC stamp>.log` segments (log-upload §2). Not
 * thread-safe: [DetailedLog] calls it from its one writer thread. An I/O failure drops the
 * stream, and the next append opens it again.
 */
internal class DetailedLogFiles(
    private val dir: File,
    private val rotateAboveBytes: Long = ROTATE_ABOVE_BYTES,
    private val capBytes: Long = CAP_BYTES,
    private val maxAgeMs: Long = MAX_AGE_MS,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val current = File(dir, CURRENT)
    private var out: OutputStream? = null
    private var size = 0L
    private var tidied = false

    fun append(line: String) {
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        try {
            val stream = out ?: open()
            stream.write(bytes)
            size += bytes.size
            if (size > rotateAboveBytes) rotate()
        } catch (_: Exception) {
            drop()
        }
    }

    fun flush() {
        try {
            out?.flush()
        } catch (_: Exception) {
            drop()
        }
    }

    /** The newest lines, at most [maxBytes] of them, oldest first. */
    fun lines(maxBytes: Long = REPORT_READ_BYTES): List<String> = read(maxBytes).lines

    /**
     * The newest lines, at most [maxBytes] of them, oldest first. Segments are read newest first
     * and reading stops once [maxBytes] is reached, so a report never loads the whole cap; what
     * was left is in [LogRead], for the caller to count off this thread.
     */
    fun read(maxBytes: Long): LogRead {
        flush()
        if (!tidied) tidy()
        val newestFirst = ArrayList<List<String>>()
        var used = 0L
        var dropped = 0
        val files = listOf(current) + segments().asReversed()
        var index = 0
        while (index < files.size && used < maxBytes) {
            val lines = read(files[index])
            index++
            var kept = lines.size
            var cost = 0L
            while (kept > 0) {
                val next = DeviceReport.utf8Bytes(lines[kept - 1]) + 1L
                if (used + cost + next > maxBytes) break
                cost += next
                kept--
            }
            newestFirst += lines.subList(kept, lines.size)
            used += cost
            if (kept > 0) {
                dropped = kept
                break
            }
        }
        val out = ArrayList<String>()
        for (at in newestFirst.indices.reversed()) out += newestFirst[at]
        return LogRead(out, dropped, files.subList(index, files.size).toList())
    }

    /** `old-*.log`, oldest first: the stamp in each name sorts in time order. */
    fun segments(): List<File> =
        (dir.listFiles { file -> file.isFile && SEGMENT.matches(file.name) } ?: emptyArray()).sortedBy { it.name }

    private fun open(): OutputStream {
        dir.mkdirs()
        if (!tidied) tidy()
        size = if (current.exists()) current.length() else 0L
        return BufferedOutputStream(FileOutputStream(current, true), BUFFER_BYTES).also { out = it }
    }

    /** Once per process: an older build's `previous.log` becomes a segment, then the caps apply. */
    private fun tidy() {
        tidied = true
        runCatching {
            val previous = File(dir, PREVIOUS)
            if (previous.exists() && !previous.renameTo(freeSegment(previous.lastModified()))) previous.delete()
        }
        prune()
    }

    private fun rotate() {
        out?.close()
        out = null
        // Never stamped before the newest segment, even if the clock stepped back: names are the read
        // and pruning order.
        val newest = segments().lastOrNull()?.let { stampOf(it.name) }
        val atMs = if (newest != null) maxOf(now(), newest + 1) else now()
        if (!current.renameTo(freeSegment(atMs))) current.delete()
        size = 0L
        prune()
    }

    /** Oldest segments go while the directory is over [capBytes]; any segment past [maxAgeMs] goes too. */
    private fun prune() {
        runCatching {
            val kept = ArrayList<File>()
            val nowMs = now()
            for (segment in segments()) {
                if (nowMs - segment.lastModified() > maxAgeMs) segment.delete() else kept += segment
            }
            var total = (dir.listFiles() ?: emptyArray()).sumOf { if (it.isFile) it.length() else 0L }
            for (segment in kept) {
                if (total <= capBytes) break
                val length = segment.length()
                if (segment.delete()) total -= length
            }
        }
    }

    private fun freeSegment(atMs: Long): File {
        var at = atMs.coerceAtLeast(0L)
        while (true) {
            val candidate = File(dir, segmentName(at))
            if (!candidate.exists()) return candidate
            at++
        }
    }

    private fun drop() {
        runCatching { out?.close() }
        out = null
    }

    private fun read(file: File): List<String> =
        runCatching { if (file.exists()) file.readLines(Charsets.UTF_8).filter { it.isNotEmpty() } else emptyList() }
            .getOrElse { emptyList() }

    companion object {
        const val DIR = "flick-log"
        const val CURRENT = "current.log"

        /** What builds before log-upload §2 rotated into; migrated on first open. */
        const val PREVIOUS = "previous.log"
        const val ROTATE_ABOVE_BYTES = 1024L * 1024
        const val CAP_BYTES = 12L * 1024 * 1024
        const val MAX_AGE_MS = 9L * 24 * 60 * 60 * 1000

        /** The device report's own limit (logs-channel §3). */
        const val REPORT_READ_BYTES = 4L * 1024 * 1024
        private const val BUFFER_BYTES = 8 * 1024
        private val SEGMENT = Regex("""old-\d{8}T\d{9}\.log""")
        private val SEGMENT_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS").withZone(ZoneOffset.UTC)

        fun segmentName(atEpochMs: Long): String = "old-${SEGMENT_STAMP.format(Instant.ofEpochMilli(atEpochMs))}.log"

        /** The epoch millis a segment's name stands for; null for any other name. */
        fun stampOf(name: String): Long? {
            if (!SEGMENT.matches(name)) return null
            return runCatching {
                java.time.LocalDateTime.parse(name.substring(4, 22), SEGMENT_STAMP).toInstant(ZoneOffset.UTC).toEpochMilli()
            }.getOrNull()
        }

        /** `<UTC ISO-8601 millis> <level letter> [<area>] <message>`. */
        fun line(atEpochMs: Long, level: Char, area: String, message: String): String =
            "${LogStamp.utc(atEpochMs)} $level [$area] $message"
    }
}

/**
 * A bounded read of the detailed log: [lines] oldest first, the [droppedLines] of the one file read
 * only in part, and the [unread] segments older than that.
 */
internal class LogRead(val lines: List<String>, val droppedLines: Int, val unread: List<File>) {
    /**
     * Every line left out. The unread segments are counted by their newlines, without decoding,
     * and a segment pruned meanwhile counts as nothing: it is no longer kept either.
     */
    fun olderLines(): Int {
        var count = droppedLines.toLong()
        val buffer = ByteArray(64 * 1024)
        for (file in unread) {
            runCatching {
                file.inputStream().use { input ->
                    while (true) {
                        val got = input.read(buffer)
                        if (got < 0) break
                        for (at in 0 until got) if (buffer[at] == NEWLINE) count++
                    }
                }
            }
        }
        return count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** [lines] behind the logs-channel §3 cut marker when anything was left out. */
    fun section(): List<String> {
        val older = olderLines()
        return if (older > 0) listOf(DeviceReport.cutMarker(older)) + lines else lines
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
    }
}

/**
 * [FlickLog]'s disk sink (logs-channel §2.2). One daemon writer; a line logged before
 * [install] is held in memory, up to [PENDING_LIMIT], until the directory is known.
 */
internal object DetailedLog {
    private const val FLUSH_DELAY_MS = 2_000L
    private const val PENDING_LIMIT = 500

    @Volatile private var writerThread: Thread? = null
    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "flick-log").apply { isDaemon = true }.also { writerThread = it }
    }
    private val installed = AtomicBoolean(false)

    // Touched only on the writer.
    private var files: DetailedLogFiles? = null
    private val pending = ArrayDeque<String>()
    private var flushScheduled = false

    fun install(noBackupDir: File?) {
        if (noBackupDir == null || !installed.compareAndSet(false, true)) return
        submit {
            val opened = DetailedLogFiles(File(noBackupDir, DetailedLogFiles.DIR))
            files = opened
            while (pending.isNotEmpty()) opened.append(pending.removeFirst())
            opened.flush()
        }
    }

    /** Never blocks and never throws. W and E are flushed at once, the rest within 2 s. */
    fun write(atEpochMs: Long, level: Char, area: String, message: String) {
        runCatching {
            val line = DetailedLogFiles.line(atEpochMs, level, area, message)
            val urgent = level == 'W' || level == 'E'
            submit {
                append(line)
                if (urgent) flushNow() else scheduleFlush()
            }
        }
    }

    /** Appends and flushes [lines], waiting at most [timeoutMs]; true once they are on disk. */
    fun writeNow(lines: List<String>, timeoutMs: Long): Boolean = onWriter(timeoutMs) {
        lines.forEach(::append)
        flushNow()
        files != null
    } ?: false

    /**
     * At most [maxBytes] of the newest lines, and what was left unread; null before [install] or
     * when the writer is busy past [timeoutMs].
     */
    fun read(timeoutMs: Long, maxBytes: Long): LogRead? = onWriter(timeoutMs) { files?.read(maxBytes) }

    private fun append(line: String) {
        val target = files
        if (target != null) {
            target.append(line)
            return
        }
        pending.addLast(line)
        while (pending.size > PENDING_LIMIT) pending.removeFirst()
    }

    private fun flushNow() {
        files?.flush()
    }

    private fun scheduleFlush() {
        if (flushScheduled) return
        flushScheduled = true
        runCatching {
            executor.schedule({
                flushScheduled = false
                runCatching { flushNow() }
            }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
        }.onFailure { flushScheduled = false }
    }

    private fun <T> onWriter(timeoutMs: Long, work: () -> T): T? {
        if (Thread.currentThread() === writerThread) return runCatching(work).getOrNull()
        return runCatching { executor.submit(Callable { runCatching(work).getOrNull() }).get(timeoutMs, TimeUnit.MILLISECONDS) }
            .getOrNull()
    }

    private fun submit(work: () -> Unit) {
        runCatching { executor.execute { runCatching(work) } }
    }
}

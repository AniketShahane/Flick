package com.flick.receiver.util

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
 * `flick-log/current.log` and `previous.log` (logs-channel §2.2). Not thread-safe: [DetailedLog]
 * calls it from its one writer thread. An I/O failure drops the stream, and the next append
 * opens it again.
 */
internal class DetailedLogFiles(private val dir: File, private val rotateAboveBytes: Long = ROTATE_ABOVE_BYTES) {
    private val current = File(dir, CURRENT)
    private val previous = File(dir, PREVIOUS)
    private var out: OutputStream? = null
    private var size = 0L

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

    /** `previous.log` then `current.log`, oldest first. */
    fun lines(): List<String> {
        flush()
        return read(previous) + read(current)
    }

    private fun open(): OutputStream {
        dir.mkdirs()
        size = if (current.exists()) current.length() else 0L
        return BufferedOutputStream(FileOutputStream(current, true), BUFFER_BYTES).also { out = it }
    }

    private fun rotate() {
        out?.close()
        out = null
        previous.delete()
        if (!current.renameTo(previous)) current.delete()
        size = 0L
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
        const val PREVIOUS = "previous.log"
        const val ROTATE_ABOVE_BYTES = 512L * 1024
        private const val BUFFER_BYTES = 8 * 1024

        /** `<UTC ISO-8601 millis> <level letter> [<area>] <message>`. */
        fun line(atEpochMs: Long, level: Char, area: String, message: String): String =
            "${LogStamp.utc(atEpochMs)} $level [$area] $message"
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

    /** Both files, oldest first; null before [install] or when the writer is busy past [timeoutMs]. */
    fun readAll(timeoutMs: Long): List<String>? = onWriter(timeoutMs) { files?.lines() }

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

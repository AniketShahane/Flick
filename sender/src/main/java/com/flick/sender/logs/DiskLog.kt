package com.flick.sender.logs

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The detailed log on disk (contract §2.2): `current.log`, rotated to `previous.log` once it
 * passes [maxBytes]. Every write runs on one daemon thread; a write failure loses lines, never
 * the caller.
 */
internal class DiskLog(
    private val dir: File,
    private val maxBytes: Long = MAX_BYTES,
    private val flushDelayMs: Long = FLUSH_DELAY_MS,
) {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "flick-disklog").apply { isDaemon = true }
    }

    // Writer thread only.
    private var out: BufferedWriter? = null
    private var size = 0L
    private var pendingFlush: ScheduledFuture<*>? = null
    private var broken = false

    val current: File get() = File(dir, CURRENT)
    val previous: File get() = File(dir, PREVIOUS)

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

    /** `previous.log` then `current.log`, oldest first, after a flush; null when the writer did not answer in time. */
    fun readLines(timeoutMs: Long): List<String>? {
        val result = AtomicReference<List<String>?>(null)
        val done = CountDownLatch(1)
        submit {
            try {
                flushNow()
                val lines = ArrayList<String>()
                for (file in listOf(previous, current)) {
                    runCatching { if (file.exists()) lines.addAll(file.readLines(StandardCharsets.UTF_8)) }
                }
                result.set(lines)
            } finally {
                done.countDown()
            }
        }
        runCatching { done.await(timeoutMs, TimeUnit.MILLISECONDS) }
        return result.get()
    }

    private fun open(): BufferedWriter? {
        out?.let { return it }
        if (broken) return null
        return runCatching {
            dir.mkdirs()
            val file = current
            size = if (file.exists()) file.length() else 0L
            BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), StandardCharsets.UTF_8), BUFFER_CHARS)
        }.onFailure { broken = true }.getOrNull()?.also { out = it }
    }

    private fun rotate() {
        runCatching { out?.close() }
        out = null
        runCatching {
            previous.delete()
            if (!current.renameTo(previous)) current.delete()
        }
        size = 0L
    }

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

    companion object {
        const val CURRENT = "current.log"
        const val PREVIOUS = "previous.log"
        const val MAX_BYTES = 512L * 1024L
        const val FLUSH_DELAY_MS = 2_000L
        private const val BUFFER_CHARS = 8 * 1024

        private val TIMESTAMP: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

        fun iso(epochMs: Long): String = TIMESTAMP.format(Instant.ofEpochMilli(epochMs))

        /** `<UTC ISO-8601 millis> <level letter> [<area>] <message>`. */
        fun line(epochMs: Long, level: Char, area: String, message: String): String =
            "${iso(epochMs)} $level [$area] $message"
    }
}

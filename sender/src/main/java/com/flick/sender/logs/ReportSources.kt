package com.flick.sender.logs

import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/** Contract §4: `key: value` lines; a value that is missing, too long or not plain ASCII is `unknown`. */
internal object Snapshot {
    const val MAX_VALUE = 80

    fun lines(values: List<Pair<String, Any?>>): List<String> = values.map { (key, value) -> "$key: ${value(value)}" }

    private fun value(raw: Any?): String {
        val text = raw?.toString() ?: return UNKNOWN
        return text.takeIf { it.length in 1..MAX_VALUE && it.all { c -> c in ' '..'~' } } ?: UNKNOWN
    }

    const val UNKNOWN = "unknown"
}

/** Contract §3's `exits` line, and §2.4's ANR trace lines. */
internal object ExitLines {
    const val MAX_RECORDS = 10
    const val TRACE_LINES = 150
    const val TRACE_BYTES = 128 * 1024

    private val REASONS = mapOf(
        0 to "UNKNOWN", 1 to "EXIT_SELF", 2 to "SIGNALED", 3 to "LOW_MEMORY", 4 to "CRASH", 5 to "CRASH_NATIVE",
        6 to "ANR", 7 to "INITIALIZATION_FAILURE", 8 to "PERMISSION_CHANGE", 9 to "EXCESSIVE_RESOURCE_USAGE",
        10 to "USER_REQUESTED", 11 to "USER_STOPPED", 12 to "DEPENDENCY_DIED", 13 to "OTHER", 14 to "FREEZER",
        15 to "PACKAGE_STATE_CHANGE", 16 to "PACKAGE_UPDATED",
    )

    fun reasonName(reason: Int): String = REASONS[reason] ?: "R$reason"

    fun format(
        timestampMs: Long, reason: Int, status: Int, importance: Int, pssKb: Long, rssKb: Long, description: String?,
    ): String {
        val text = description?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() } ?: "none"
        return "${DiskLog.iso(timestampMs)} reason=${reasonName(reason)} status=$status importance=$importance " +
            "pss_kb=$pssKb rss_kb=$rssKb description=$text"
    }

    /** The first [TRACE_LINES] lines of at most [TRACE_BYTES], each indented by two spaces. */
    fun trace(input: InputStream): List<String> {
        val bytes = input.use { readAtMost(it, TRACE_BYTES) }
        return String(bytes, StandardCharsets.UTF_8).lineSequence().take(TRACE_LINES).map { "  $it" }.toList()
    }

    private fun readAtMost(input: InputStream, limit: Int): ByteArray {
        val buffer = ByteArray(limit)
        var filled = 0
        while (filled < limit) {
            val read = input.read(buffer, filled, limit - filled)
            if (read < 0) break
            filled += read
        }
        return buffer.copyOf(filled)
    }
}

/** Contract §2.5: this app's own lines from Android's log. */
internal object SystemLog {
    const val TIMEOUT_MS = 3_000L
    const val MAX_BYTES = 512 * 1024

    private val FORMAT = listOf("logcat", "-d", "-v", "threadtime", "-v", "UTC", "-v", "year", "-t", "3000")
    private val FILTER = listOf("FlickPhone:S", "FlickTV:S", "FlickJournal:S", "*:W")
    private val BUFFERS = listOf("-b", "main", "-b", "system", "-b", "crash")

    val PRIMARY = FORMAT + BUFFERS + FILTER
    val FALLBACK = FORMAT + FILTER

    sealed interface Result {
        class Lines(val lines: List<String>) : Result
        data class Unavailable(val why: String) : Result
    }

    /** [PRIMARY], then [FALLBACK] if that fails, both within one [TIMEOUT_MS]. */
    fun read(
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        run: (command: List<String>, timeoutMs: Long) -> Result = { command, timeoutMs -> SystemLog.run(command, timeoutMs) },
    ): Result {
        val deadline = nowMs() + TIMEOUT_MS
        val first = run(PRIMARY, TIMEOUT_MS)
        if (first is Result.Lines) return first
        val left = deadline - nowMs()
        if (left <= 0L) return first
        return run(FALLBACK, left)
    }

    /** One `logcat` run, bounded to [timeoutMs] and the newest [maxBytes]. */
    fun run(command: List<String>, timeoutMs: Long = TIMEOUT_MS, maxBytes: Int = MAX_BYTES): Result {
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return Result.Unavailable(e.javaClass.simpleName.ifEmpty { "start" })
        }
        return try {
            var lines: List<String>? = null
            val reader = Thread({ lines = runCatching { newest(process.inputStream, maxBytes) }.getOrNull() }, "flick-logcat")
                .apply { isDaemon = true; start() }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) process.destroy()
            reader.join(if (finished) timeoutMs else READER_GRACE_MS)
            val read = lines
            when {
                read == null -> Result.Unavailable(if (finished) "read" else "timeout")
                finished && process.exitValue() != 0 -> Result.Unavailable("exit ${process.exitValue()}")
                else -> Result.Lines(read)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Result.Unavailable("interrupted")
        } finally {
            runCatching { process.destroy() }
        }
    }

    /** Every line of [input], keeping only the newest that fit in [maxBytes]. */
    fun newest(input: InputStream, maxBytes: Int): List<String> {
        val kept = ArrayDeque<String>()
        var used = 0L
        input.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
            for (line in lines) {
                kept.addLast(line)
                used += line.toByteArray(StandardCharsets.UTF_8).size + 1
                while (used > maxBytes && kept.isNotEmpty()) {
                    used -= kept.removeFirst().toByteArray(StandardCharsets.UTF_8).size + 1
                }
            }
        }
        return kept.toList()
    }

    private const val READER_GRACE_MS = 500L
}

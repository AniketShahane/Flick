package com.flick.receiver.util

import android.content.Context
import android.util.Log
import com.flick.receiver.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A small on-disk record of what happened to casts and the link, one line per
 * event, that outlives the process — [FlickLog]'s ring does not, and a stall is
 * usually investigated after the app that saw it has been killed.
 *
 * Every line is built by [JournalLine], whose grammar rejects addresses, URLs and
 * free text. Even so, never pass an SSID, BSSID, hostname or device name, nor a
 * value derived from one, though some would fit the token grammar: the file is
 * meant to be pasted into a public bug report.
 *
 * Read with `adb shell dumpsys activity top` (MainActivity) or
 * `adb shell dumpsys activity service com.flick.receiver/.summon.CastReadyService`,
 * which works on a release build. Each line is also written to logcat as
 * [TAG], and the newest [REPLAY_LINES] are replayed there at [install].
 *
 * The file lives in `noBackupFilesDir`, so it is never backed up or transferred.
 */
object IncidentJournal {
    const val TAG = "FlickJournal"

    private const val FILE_NAME = "incident-journal.log"
    private const val REPLAY_LINES = 100
    private const val DUMP_WAIT_MS = 500L

    private val writer = Executors.newSingleThreadExecutor { Thread(it, "flick-journal").apply { isDaemon = true } }
    private val installed = AtomicBoolean(false)

    // Touched only on [writer].
    private var file: JournalFile? = null

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val dir = runCatching { context.applicationContext.noBackupFilesDir }.getOrNull()
        submit {
            val opened = JournalFile(File(dir ?: return@submit, FILE_NAME))
            val existing = opened.lines()
            opened.knownCount(existing.size)
            file = opened
            for (line in existing.takeLast(REPLAY_LINES)) Log.i(TAG, "replay $line")
        }
        record("process_start", "version_code" to BuildConfig.VERSION_CODE)
    }

    /** Never blocks and never throws; a line recorded before [install] reaches logcat only. */
    fun record(event: String, vararg fields: Pair<String, Any?>) {
        runCatching {
            val line = JournalLine.format(System.currentTimeMillis(), event, fields.asList())
            Log.i(TAG, line)
            submit { append(line) }
        }
    }

    /**
     * Every stored line, oldest first. `dumpsys` reaches Activity and Service `dump` on
     * the app's main thread, so the wait for the writer is kept short; a writer busy
     * past it dumps nothing rather than stalling the UI.
     */
    fun dump(out: PrintWriter) {
        val lines = runCatching {
            writer.submit(Callable { file?.lines().orEmpty() }).get(DUMP_WAIT_MS, TimeUnit.MILLISECONDS)
        }.getOrElse { emptyList() }
        out.println("$TAG lines=${lines.size}")
        for (line in lines) out.println(line)
        out.flush()
    }

    /** Every stored line, oldest first; null when the writer is busy past [timeoutMs]. */
    fun lines(timeoutMs: Long): List<String>? = runCatching {
        writer.submit(Callable { file?.lines().orEmpty() }).get(timeoutMs, TimeUnit.MILLISECONDS)
    }.getOrNull()

    /** Waits at most [timeoutMs] for the lines already recorded to reach the file. */
    fun awaitWrites(timeoutMs: Long): Boolean = runCatching {
        writer.submit(Callable { true }).get(timeoutMs, TimeUnit.MILLISECONDS)
    }.getOrElse { false }

    private fun submit(work: () -> Unit) {
        runCatching { writer.execute { runCatching(work) } }
    }

    private fun append(line: String) {
        file?.append(line)
    }
}

/**
 * The journal file: keeps [keepLines], trimmed back to that when it reaches [trimAtLines]
 * (log-upload §2). Not thread-safe: [IncidentJournal] calls it from its one writer.
 */
internal class JournalFile(
    private val target: File,
    private val keepLines: Int = KEEP_LINES,
    private val trimAtLines: Int = TRIM_AT_LINES,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var lineCount = -1

    /** After a trim that could not be written, the line count and time before trying again. */
    private var retryAtLines = 0
    private var retryAtMs = Long.MIN_VALUE

    fun knownCount(count: Int) {
        lineCount = count
    }

    fun append(line: String) {
        if (lineCount < 0) lineCount = lines().size
        target.appendText(line + "\n")
        lineCount++
        if (lineCount < trimAtLines) return
        // A full disk fails every trim; each try rewrites thousands of lines on slow flash.
        if (retryAtMs != Long.MIN_VALUE && lineCount < retryAtLines && now() < retryAtMs) return
        if (trim()) {
            retryAtMs = Long.MIN_VALUE
        } else {
            retryAtLines = lineCount + TRIM_RETRY_LINES
            retryAtMs = now() + TRIM_RETRY_MS
        }
    }

    private fun trim(): Boolean {
        val staging = File(target.parentFile, target.name + ".tmp")
        val trimmed = runCatching {
            val kept = lines().takeLast(keepLines)
            staging.writeText(kept.joinToString(separator = "\n", postfix = "\n"))
            if (!staging.renameTo(target)) error("rename")
            kept.size
        }.getOrNull()
        if (trimmed == null) {
            runCatching { staging.delete() }
            return false
        }
        lineCount = trimmed
        return true
    }

    fun lines(): List<String> =
        runCatching { if (target.exists()) target.readLines().filter { it.isNotEmpty() } else emptyList() }
            .getOrElse { emptyList() }

    companion object {
        const val KEEP_LINES = 4_000
        const val TRIM_AT_LINES = 5_000
        const val TRIM_RETRY_LINES = 500
        const val TRIM_RETRY_MS = 10L * 60 * 1000
    }
}

package com.flick.receiver.util

import android.content.Context
import android.os.Looper
import android.os.Process
import androidx.annotation.VisibleForTesting
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * logs-channel §2.3: an uncaught exception leaves one journal line and its stack in the
 * detailed log, then reaches the handler that was there before. The TV has no Application
 * class, so every entry point that installs [IncidentJournal] calls [install] too.
 */
object CrashRecorder {
    private const val FLUSH_BUDGET_MS = 500L
    private val installed = AtomicBoolean(false)

    /** Idempotent. Also gives the detailed log its directory. */
    fun install(context: Context) {
        DetailedLog.install(runCatching { context.applicationContext.noBackupFilesDir }.getOrNull())
        if (!installed.compareAndSet(false, true)) return
        chain()
    }

    /** Puts the recorder in front of the current default handler, without [install]'s once-only guard. */
    @VisibleForTesting
    internal fun chain() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                record(thread === Looper.getMainLooper()?.thread, error)
            } catch (_: Throwable) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }

    private fun record(onMain: Boolean, error: Throwable) {
        val deadline = System.nanoTime() + FLUSH_BUDGET_MS * 1_000_000
        val type = CrashText.typeName(error)
        IncidentJournal.record("crash", "thread" to CrashText.threadName(onMain), "type" to type)
        val now = System.currentTimeMillis()
        val lines = CrashText.lines(onMain, error).map { DetailedLogFiles.line(now, 'E', "crash", it) }
        DetailedLog.writeNow(lines, remainingMs(deadline))
        IncidentJournal.awaitWrites(remainingMs(deadline))
    }

    private fun remainingMs(deadlineNanos: Long): Long = ((deadlineNanos - System.nanoTime()) / 1_000_000).coerceAtLeast(1L)
}

/** The crash's text, kept free of Android types. */
internal object CrashText {
    const val MAX_FRAMES = 60
    private const val MAX_CAUSES = 16
    const val MAX_TYPE_CHARS = 40

    fun threadName(onMain: Boolean): String = if (onMain) "main" else "other"

    /** The journal grammar caps a token at [MAX_TYPE_CHARS]; a longer one would be recorded as `type=invalid`. */
    fun typeName(error: Throwable): String = error.javaClass.simpleName.ifEmpty { "Anonymous" }.take(MAX_TYPE_CHARS)

    /** The header line, then each throwable in the cause chain with at most [MAX_FRAMES] frames. */
    fun lines(onMain: Boolean, error: Throwable, maxFrames: Int = MAX_FRAMES): List<String> {
        val out = ArrayList<String>()
        out += "thread=${threadName(onMain)} type=${typeName(error)}"
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        var depth = 0
        while (current != null && seen.add(current) && depth < MAX_CAUSES) {
            val described = runCatching { current.toString() }.getOrElse { current.javaClass.name }
            out += (if (depth == 0) "" else "Caused by: ") + oneLine(described)
            val frames = current.stackTrace
            frames.take(maxFrames).forEach { out += "  at $it" }
            if (frames.size > maxFrames) out += "  ... ${frames.size - maxFrames} more frames"
            current = current.cause
            depth++
        }
        return out
    }

    private fun oneLine(text: String): String = text.replace(Regex("[\\r\\n]+"), " | ")
}

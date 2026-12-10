package com.flick.sender.logs

import java.util.Collections
import java.util.IdentityHashMap

/**
 * Contract §2.3: an uncaught-exception handler chained in front of the previous one. It writes
 * the journal line and the stack trace, waits for both to reach storage, then hands the crash
 * on. It never throws and never swallows the crash.
 */
internal object CrashRecorder {

    const val MAX_FRAMES = 60
    const val MAX_TYPE = 40
    const val AREA = "crash"

    /** [record] receives whether the crashing thread is the main thread, and the throwable. */
    fun install(record: (main: Boolean, error: Throwable) -> Unit, isMain: (Thread) -> Boolean) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                record(runCatching { isMain(thread) }.getOrDefault(false), error)
            } catch (_: Throwable) {
                // The crash itself must still reach the platform.
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else thread.threadGroup?.uncaughtException(thread, error)
        }
    }

    /** The detailed-log lines for [error]: every cause, each with at most [MAX_FRAMES] frames. */
    fun traceLines(error: Throwable): List<String> {
        val lines = ArrayList<String>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        var first = true
        while (current != null && seen.add(current)) {
            val head = runCatching { current.toString() }.getOrDefault(current.javaClass.name)
            lines += if (first) head else "Caused by: $head"
            val frames = current.stackTrace
            for (frame in frames.take(MAX_FRAMES)) lines += "    at $frame"
            if (frames.size > MAX_FRAMES) lines += "    ... ${frames.size - MAX_FRAMES} more"
            first = false
            current = current.cause
        }
        return lines
    }

    /**
     * The journal's `type`: the simple class name cut to [MAX_TYPE] characters, or `unknown` for
     * an anonymous class. The journal refuses a longer token whole.
     */
    fun typeName(error: Throwable): String = error.javaClass.simpleName.take(MAX_TYPE).ifEmpty { "unknown" }

    /** What the crash writes to the detailed log: a head line, then [traceLines], each in the log's own line shape. */
    fun diskLines(epochMs: Long, main: Boolean, error: Throwable): List<String> {
        val head = "uncaught thread=${if (main) "main" else "other"} type=${typeName(error)}"
        return (listOf(head) + traceLines(error)).map { DiskLog.line(epochMs, 'E', AREA, it) }
    }
}

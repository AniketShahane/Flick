package com.flick.receiver.util

import android.os.Process
import android.os.SystemClock
import com.flick.receiver.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * log-upload §3 `app_start`: one line per process, at MainActivity's first frame.
 *
 * The TV has no Application class, and its process is not always started for the
 * activity: an update's receivers and the "Open when you cast" service can be what
 * brought it up. So each entry point says so in [entered], and a frame drawn in a
 * process some other entry started is `kind=process_reused`, never a cold start.
 */
object AppStart {
    const val ACTIVITY = "activity"
    const val SERVICE = "service"
    const val WAKE_ACTIVITY = "wake_activity"
    const val INSTALL_RECEIVER = "install_receiver"
    const val REPLACED_RECEIVER = "replaced_receiver"

    private val firstEntry = AtomicReference<String?>(null)
    private val reported = AtomicBoolean(false)

    /** The first call in a process wins. */
    fun entered(entry: String) {
        firstEntry.compareAndSet(null, entry)
    }

    /** MainActivity's first frame; [createdUptimeMs] is its onCreate. Once per process. */
    fun onFirstFrame(createdUptimeMs: Long) {
        if (!reported.compareAndSet(false, true)) return
        runCatching {
            val fields = AppStartLine.fields(
                firstEntry = firstEntry.get(),
                processStartUptimeMs = Process.getStartUptimeMillis(),
                createdUptimeMs = createdUptimeMs,
                frameUptimeMs = SystemClock.uptimeMillis(),
                versionCode = BuildConfig.VERSION_CODE,
            )
            FlickLog.i("stage", "app start " + fields.joinToString(" ") { (k, v) -> "$k=$v" })
            IncidentJournal.record("app_start", *fields.toTypedArray())
        }
    }
}

internal object AppStartLine {
    fun fields(
        firstEntry: String?,
        processStartUptimeMs: Long,
        createdUptimeMs: Long,
        frameUptimeMs: Long,
        versionCode: Int,
    ): List<Pair<String, Any?>> {
        val entry = firstEntry ?: AppStart.ACTIVITY
        val cold = entry == AppStart.ACTIVITY
        val out = ArrayList<Pair<String, Any?>>(6)
        out += "kind" to (if (cold) "cold" else "process_reused")
        // A process another entry started may be hours old: its age is no start time.
        if (cold) out += "first_frame_ms" to (frameUptimeMs - processStartUptimeMs).coerceAtLeast(0L)
        out += "create_to_frame_ms" to (frameUptimeMs - createdUptimeMs).coerceAtLeast(0L)
        if (!cold) out += "first" to entry
        out += "version_code" to versionCode
        return out
    }
}

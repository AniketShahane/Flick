package com.flick.sender.util

import android.app.Activity
import android.os.Process
import android.os.SystemClock
import androidx.core.view.OneShotPreDrawListener
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `app_start` (log-upload contract §3): once per process, at the first frame of the first
 * activity. A process that was started for a service, a receiver or an alarm and only later
 * showed the activity is `process_reused`, because process start to first frame would then
 * time the idle gap and not the launch.
 */
object AppStart {

    const val EVENT = "app_start"
    const val COLD = "cold"
    const val PROCESS_REUSED = "process_reused"

    /**
     * A launch whose activity was created this long after the process began was not what
     * started the process. Cold launches on the slowest phones reach onCreate well inside it.
     */
    const val COLD_CREATE_LIMIT_MS = 5_000L

    data class Classified(val kind: String, val firstFrameMs: Long)

    fun classify(processStartUptimeMs: Long, createUptimeMs: Long, frameUptimeMs: Long): Classified {
        val toCreate = createUptimeMs - processStartUptimeMs
        val cold = processStartUptimeMs > 0 && toCreate in 0..COLD_CREATE_LIMIT_MS
        return if (cold) {
            Classified(COLD, (frameUptimeMs - processStartUptimeMs).coerceAtLeast(0))
        } else {
            Classified(PROCESS_REUSED, (frameUptimeMs - createUptimeMs).coerceAtLeast(0))
        }
    }

    private val recorded = AtomicBoolean(false)

    /** Call from the first activity's onCreate; only the first call in a process does anything. */
    fun onActivityCreated(activity: Activity, versionCode: Int) {
        if (!recorded.compareAndSet(false, true)) return
        val processStart = runCatching { Process.getStartUptimeMillis() }.getOrDefault(0L)
        val created = SystemClock.uptimeMillis()
        val decor = runCatching { activity.window.decorView }.getOrNull() ?: return
        // A pre-draw listener runs just before the frame is drawn; the post lands after it.
        OneShotPreDrawListener.add(decor) {
            decor.post {
                val start = classify(processStart, created, SystemClock.uptimeMillis())
                IncidentJournal.record(
                    EVENT,
                    "kind" to start.kind,
                    "first_frame_ms" to start.firstFrameMs,
                    "version_code" to versionCode,
                )
            }
        }
    }
}

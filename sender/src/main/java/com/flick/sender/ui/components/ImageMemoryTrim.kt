package com.flick.sender.ui.components

import android.content.ComponentCallbacks2

/**
 * Trims the image memory cache once the UI has stayed hidden for [delayMs], and not before: a
 * quick switch to another app and back would otherwise decode the whole grid again.
 *
 * The UI counts as hidden when the last started activity stops. A process holding a
 * foreground service is never sent TRIM_MEMORY_UI_HIDDEN, and that is the process this exists
 * for, so the trim callback is only a second way in. A stop for a configuration change is
 * followed at once by the new instance's start, so it does not count.
 *
 * Main-thread only, as both the trim callbacks and the activity callbacks that drive it are.
 * [post] and [cancel] are the main Handler's, injected so the timing can be tested on the JVM.
 */
internal class HiddenUiTrimTimer(
    private val post: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val trim: () -> Unit,
    private val delayMs: Long = DEFAULT_DELAY_MS,
) {
    private var pending = false
    private var startedActivities = 0

    private val task = Runnable {
        pending = false
        trim()
    }

    /** Every level from UI_HIDDEN up means no screen of this app is showing. */
    fun onTrimMemory(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        arm()
    }

    fun onUiStarted() {
        startedActivities++
        if (!pending) return
        pending = false
        cancel(task)
    }

    fun onUiStopped(changingConfigurations: Boolean) {
        if (startedActivities > 0) startedActivities--
        if (startedActivities == 0 && !changingConfigurations) arm()
    }

    private fun arm() {
        if (pending) return
        pending = true
        post(task, delayMs)
    }

    companion object {
        const val DEFAULT_DELAY_MS = 60_000L
    }
}

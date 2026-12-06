package com.flick.sender.ui.components

import android.content.ComponentCallbacks2

/**
 * Trims the image memory cache once the UI has stayed hidden for [delayMs], and not before: a
 * quick switch to another app and back would otherwise decode the whole grid again.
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

    private val task = Runnable {
        pending = false
        trim()
    }

    /** Every level from UI_HIDDEN up means no screen of this app is showing. */
    fun onTrimMemory(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || pending) return
        pending = true
        post(task, delayMs)
    }

    fun onUiStarted() {
        if (!pending) return
        pending = false
        cancel(task)
    }

    companion object {
        const val DEFAULT_DELAY_MS = 60_000L
    }
}

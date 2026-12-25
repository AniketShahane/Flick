package com.flick.sender.library

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Contract §5.2: how long a catalog push waits for more changes before it is built. Changes
 * batch over [BATCH_MS]. A push someone at the TV is waiting on goes after [URGENT_SETTLE_MS]
 * instead: after a cast ends, the TV's Refresh, or a re-read the TV's library screen started.
 * The settle lets a cast's last progress and watched writes land first, and a hurry lasts
 * [URGENT_PUSHES] pushes so one that lands after the first still goes at once.
 */
internal class PushPace {
    private var urgentUntilMs = Long.MIN_VALUE
    private var urgentLeft = 0

    fun hurry(nowMs: Long) {
        urgentUntilMs = nowMs + URGENT_WINDOW_MS
        urgentLeft = URGENT_PUSHES
    }

    fun urgent(nowMs: Long): Boolean = urgentLeft > 0 && nowMs < urgentUntilMs

    fun settleMs(nowMs: Long): Long = if (urgent(nowMs)) URGENT_SETTLE_MS else BATCH_MS

    /** An urgent push ran, whether or not the TV needed anything from it. */
    fun spent() {
        if (urgentLeft > 0) urgentLeft--
    }

    companion object {
        const val BATCH_MS = 2_000L
        const val URGENT_SETTLE_MS = 250L
        const val URGENT_WINDOW_MS = 8_000L
        const val URGENT_PUSHES = 2
    }
}

/**
 * When the catalog push runs: at most one at a time, after the settle [PushPace] gives. A
 * change while one settles is folded into it; a change while one builds asks again once it is
 * done. A hurried push replaces a batch still settling when it would go sooner; one already
 * building is never cut.
 *
 * Confined to [scope]'s thread, like the library channel that owns it.
 */
internal class CatalogPushTimer(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    /** A push is owed: something changed, the TV has asked once on this socket, no cast is live. */
    private val due: () -> Boolean,
    /** Builds and sends one push; true when the same socket is still up, so asking again makes sense. */
    private val push: suspend () -> Boolean,
) {
    private val pace = PushPace()
    private var job: Job? = null

    // When the job still settling will build; null while it builds.
    private var settlesAtMs: Long? = null

    /** Someone at the TV is waiting on the next push. */
    fun hurry() = pace.hurry(nowMs())

    fun schedule() {
        if (!due()) return
        val now = nowMs()
        val urgent = pace.urgent(now)
        val settleMs = pace.settleMs(now)
        if (job?.isActive == true) {
            val settling = settlesAtMs ?: return
            if (now + settleMs >= settling) return
            job?.cancel()
        }
        settlesAtMs = now + settleMs
        job = scope.launch {
            delay(settleMs)
            settlesAtMs = null
            if (urgent) pace.spent()
            val again = push()
            if (job === coroutineContext[Job]) job = null
            if (again) schedule()
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        settlesAtMs = null
    }
}

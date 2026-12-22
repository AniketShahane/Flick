package com.flick.sender.logs

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Contract §6's refresh: 20 s after each control-v2 authentication, fetch that TV's logs if
 * its copy is old enough. Main-confined.
 */
internal class TvLogRefresh(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val host: Host,
) {
    interface Host {
        /** A cast is starting or playing, or an update or setup holds the TV. */
        fun tvBusy(): Boolean

        /** When [tvId]'s copy was taken, or null when there is none. */
        suspend fun copiedAtMs(tvId: String): Long?

        /** One fetch; its outcome is the host's to record. Never retried here. */
        suspend fun fetch(tvId: String)
    }

    // A process start counts as a drop: control v2 cannot have stayed up across it.
    private var lastDropAtMs = clock()
    private var authenticated: String? = null
    private var job: Job? = null
    private var fetching = false

    /** Every change of control v2; [tvId] is the authenticated TV, null when control v2 is not authenticated. */
    fun onControl(tvId: String?) {
        if (tvId == authenticated) return
        job?.cancel()
        job = null
        fetching = false
        if (authenticated != null) lastDropAtMs = clock()
        authenticated = tvId
        if (tvId == null) return
        job = scope.launch {
            delay(AFTER_AUTH_MS)
            var waits = 0
            while (host.tvBusy()) {
                // Skipped until the next authentication: a film's first minutes never share
                // the TV's CPU or the link with a report.
                if (waits == MAX_BUSY_WAITS) return@launch
                delay(AFTER_AUTH_MS)
                waits++
            }
            fetching = true
            try {
                if (due(host.copiedAtMs(tvId), clock(), lastDropAtMs)) host.fetch(tvId)
            } finally {
                fetching = false
            }
        }
    }

    /**
     * A cast is starting. A fetch already past the busy check is dropped, and like a skipped
     * one waits for the next authentication: [AFTER_AUTH_MS] after a connect is about when
     * a film is flicked, and the report would share the link with its first seconds.
     */
    fun onCastStarting() {
        if (!fetching) return
        job?.cancel()
        job = null
        fetching = false
    }

    companion object {
        const val AFTER_AUTH_MS = 20_000L
        const val MAX_BUSY_WAITS = 3
        const val STALE_MS = 15 * 60_000L
        const val STALE_AFTER_DROP_MS = 2 * 60_000L

        fun due(copiedAtMs: Long?, nowMs: Long, lastDropAtMs: Long): Boolean {
            if (copiedAtMs == null) return true
            val age = nowMs - copiedAtMs
            return age >= STALE_MS || (age >= STALE_AFTER_DROP_MS && lastDropAtMs > copiedAtMs)
        }
    }
}

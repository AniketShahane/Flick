package com.flick.sender.net

import com.flick.sender.util.IncidentJournal

/**
 * `cast_summary` (log-upload contract §3): one line per cast id, when it ends for any reason.
 *
 * The first [outcome] named for a cast is the one recorded, because the paths that end a cast
 * name theirs before the shared cleanup runs, and a cleanup reached with none named is `ended`.
 * Main thread only, as the coordinator that drives it.
 */
internal class CastSummaryRecorder(
    private val clockMs: () -> Long,
    private val servedBytes: () -> Long,
    private val sink: (String, Array<out Pair<String, Any?>>) -> Unit = { event, fields ->
        IncidentJournal.record(event, *fields)
    },
) {

    private class Open(val castId: String, val startedAtMs: Long, val bytesAtStart: Long) {
        var startMs = -1L
        var playingSinceMs = -1L
        var watchedMs = 0L
        var reconnects = 0
        var longestDropMs = 0L
        var outcome: String? = null
        var code: String? = null
    }

    private var open: Open? = null
    private val finished = ArrayDeque<String>()

    fun begin(castId: String, startedAtMs: Long) {
        open?.let { previous -> if (previous.castId != castId) finish(previous.castId, tvVersion = -1, fallback = REPLACED) }
        if (castId in finished) return
        open = Open(castId, startedAtMs, servedBytes())
    }

    /** The TV reported its first frame. */
    fun onPlaying(castId: String) {
        val cast = current(castId) ?: return
        if (cast.startMs < 0L) cast.startMs = (clockMs() - cast.startedAtMs).coerceAtLeast(0L)
    }

    /** A playback state the TV confirmed; only time spent playing counts as watched. */
    fun onPhase(castId: String, playing: Boolean) {
        val cast = current(castId) ?: return
        val now = clockMs()
        if (playing) {
            if (cast.playingSinceMs < 0L) cast.playingSinceMs = now
        } else {
            settle(cast, now)
        }
    }

    /**
     * The control link went quiet. Nothing is heard from the TV until it is back, so the
     * playing clock stops here and restarts at the next PLAYING the TV reports.
     */
    fun onControlLost(castId: String) {
        val cast = current(castId) ?: return
        settle(cast, clockMs())
    }

    /** The control link came back after [dropMs] without the cast ending. */
    fun onReconnected(castId: String, dropMs: Long) {
        val cast = current(castId) ?: return
        cast.reconnects += 1
        cast.longestDropMs = maxOf(cast.longestDropMs, dropMs.coerceAtLeast(0L))
    }

    fun outcome(castId: String, outcome: String, code: String? = null) {
        val cast = current(castId) ?: return
        if (cast.outcome != null) return
        cast.outcome = outcome
        cast.code = code
    }

    /** Records the line for [castId] unless it was already recorded. */
    fun finish(castId: String, tvVersion: Int, fallback: String = ENDED) {
        val cast = current(castId) ?: return
        open = null
        finished.addLast(castId)
        while (finished.size > REMEMBERED) finished.removeFirst()
        settle(cast, clockMs())
        val servedMb = ((servedBytes() - cast.bytesAtStart).coerceAtLeast(0L)) / BYTES_PER_MB
        // `start_ms` is left out for a cast that never played: there is no time to give.
        sink(
            EVENT,
            listOfNotNull(
                "outcome" to (cast.outcome ?: fallback),
                "code" to (cast.code ?: "none"),
                ("start_ms" to cast.startMs).takeIf { cast.startMs >= 0L },
                "watched_s" to cast.watchedMs / 1_000L,
                "served_mb" to servedMb,
                "reconnects" to cast.reconnects,
                "longest_drop_ms" to cast.longestDropMs,
                "tv_version" to tvVersion,
            ).toTypedArray(),
        )
    }

    private fun current(castId: String): Open? = open?.takeIf { it.castId == castId }

    private fun settle(cast: Open, now: Long) {
        if (cast.playingSinceMs < 0L) return
        cast.watchedMs += (now - cast.playingSinceMs).coerceAtLeast(0L)
        cast.playingSinceMs = -1L
    }

    companion object {
        const val EVENT = "cast_summary"
        const val ENDED = "ended"
        const val REPLACED = "replaced"
        const val FINISHED = "finished"
        const val STOPPED = "stopped"
        const val TV_STOPPED = "tv_stopped"
        const val CANCELLED = "cancelled"
        const val FAILED = "failed"
        const val RETRIED = "retried"
        const val RECOVERED = "recovered"
        const val SUPERSEDED = "superseded"
        const val ABANDONED = "abandoned"
        private const val REMEMBERED = 16
        private const val BYTES_PER_MB = 1_000_000L
    }
}

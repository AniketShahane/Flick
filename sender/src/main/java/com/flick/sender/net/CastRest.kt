package com.flick.sender.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * When a cast's CPU and Wi-Fi locks may be let go during a long pause, and the TV's own
 * slower `state` rhythm during one.
 *
 * The locks keep the media server serving at full rate with the screen off. A film settled
 * in pause draws nothing from it, so holding them only keeps the phone's CPU awake — for up
 * to six hours after the last byte under [com.flick.sender.WakeLockCeiling]. Paused casts
 * are deliberately never ENDED (only a finished film is, by [FinishedCastTimeout]); this
 * keeps the cast, the server and every socket exactly as they are and lets only the locks go.
 *
 * ENDED never rests: a finished film has its own ten-minute end, and that runs on frames
 * this phone must stay awake to judge.
 */
internal object RestPolicy {

    /** A pause this long, with nothing served and nothing asked, is settled. */
    const val REST_AFTER_MS = 15L * 60L * 1000L

    /**
     * The receiver's resting rule, mirrored because the two apps share no code: once it has
     * reported `paused` or `ended` for this long with no change of its own and no command
     * from the phone other than `ping`, it sends `state` every [TV_RESTING_INTERVAL_MS]
     * instead of every second. Any change or command returns it to its usual rhythm.
     */
    const val TV_RESTING_AFTER_MS = 60_000L
    const val TV_RESTING_INTERVAL_MS = 10_000L

    /**
     * How recent the last `paused` report must be for the pause to count as settled: three
     * resting frames. Anything quieter is a feed in trouble, and a phone that slept through
     * that would notice it late.
     */
    const val PAUSED_REPORT_FRESH_MS = 3L * TV_RESTING_INTERVAL_MS

    /**
     * Whether the locks may go at [nowMs]. [pausedSinceMs] is when the TV's reports entered
     * an unbroken run of `paused` (0: not paused), [lastPausedAtMs] the newest of them, and
     * [lastActivityAtMs] the newest phone command, served video byte, library request or
     * cast start. All on the monotonic clock.
     */
    fun rests(pausedSinceMs: Long, lastPausedAtMs: Long, lastActivityAtMs: Long, nowMs: Long): Boolean =
        pausedSinceMs > 0L &&
            nowMs - lastPausedAtMs <= PAUSED_REPORT_FRESH_MS &&
            nowMs - maxOf(pausedSinceMs, lastActivityAtMs) >= REST_AFTER_MS
}

/** Why the locks were taken back, as the journal names it. */
internal enum class WakeReason(val journalName: String) {
    SERVING("serving"),
    TV_PHASE("tv_phase"),
    COMMAND("command"),
    LIBRARY("library"),

    /** The echo watch missed, or a ping went overdue: the link needs watching awake. */
    LINK("link"),
    CONTROL_LOST("control_lost"),
    CAST_ENDED("cast_ended"),
}

/**
 * One cast's rest state, as plain arithmetic for [RestPolicy]. Not thread-safe: its one
 * owner, [CastRestBridge], serializes every call.
 */
internal class CastRest {
    var active = false
        private set
    var resting = false
        private set
    private var pausedSinceMs = 0L
    private var lastPausedAtMs = 0L
    private var lastActivityAtMs = 0L

    /** A cast took the locks at [nowMs]; the start counts as activity. */
    fun begin(nowMs: Long) {
        active = true
        resting = false
        pausedSinceMs = 0L
        lastPausedAtMs = 0L
        lastActivityAtMs = nowMs
    }

    /** The cast let its locks go. Answers [WakeReason.CAST_ENDED] when it was resting. */
    fun end(): WakeReason? {
        val wasResting = resting
        active = false
        resting = false
        pausedSinceMs = 0L
        lastPausedAtMs = 0L
        return if (wasResting) WakeReason.CAST_ENDED else null
    }

    /** One `state` frame from the TV. A phase other than `paused` ends a rest at once. */
    fun onTvPhase(paused: Boolean, nowMs: Long): WakeReason? {
        if (!active) return null
        if (!paused) {
            pausedSinceMs = 0L
            return wake(WakeReason.TV_PHASE)
        }
        if (pausedSinceMs == 0L) pausedSinceMs = nowMs
        lastPausedAtMs = nowMs
        return null
    }

    /**
     * Something that needs the phone awake happened at [nowMs]. A lost control socket also
     * forgets the pause: the reports before it say nothing about the TV after it.
     */
    fun onActivity(reason: WakeReason, nowMs: Long): WakeReason? {
        if (!active) return null
        if (nowMs > lastActivityAtMs) lastActivityAtMs = nowMs
        if (reason == WakeReason.CONTROL_LOST) pausedSinceMs = 0L
        return wake(reason)
    }

    /**
     * Enter the rest if it is due at [nowMs], answering how long the TV has reported
     * `paused`; null when it is not due or is already entered.
     */
    fun enterIfDue(nowMs: Long): Long? {
        if (!active || resting) return null
        if (!RestPolicy.rests(pausedSinceMs, lastPausedAtMs, lastActivityAtMs, nowMs)) return null
        resting = true
        return nowMs - pausedSinceMs
    }

    private fun wake(reason: WakeReason): WakeReason? {
        if (!resting) return null
        resting = false
        return reason
    }
}

/**
 * The process-wide bridge between what the control socket sees — the TV's phase and this
 * phone's commands — and the service that owns the locks, as [com.flick.sender.CastTransportState]
 * bridges the transport. Both ends live in one process and share no other reference.
 *
 * Inert until the service [begin]s a cast, so nothing seen before a cast holds its locks
 * can put one to rest. The wake listener is called outside this object's lock, on the
 * caller's thread, and only on the transition out of a rest.
 */
internal object CastRestBridge {
    private val rest = CastRest()

    @Volatile
    private var listener: ((WakeReason) -> Unit)? = null

    private val _resting = MutableStateFlow(false)

    /** True while the locks are let go; for anything that should rest with them. */
    val resting: StateFlow<Boolean> = _resting.asStateFlow()

    fun attach(onWake: (WakeReason) -> Unit) {
        listener = onWake
    }

    fun detach(onWake: (WakeReason) -> Unit) {
        if (listener === onWake) listener = null
    }

    fun begin(nowMs: Long) = synchronized(rest) {
        rest.begin(nowMs)
        _resting.value = false
    }

    /** Answers [WakeReason.CAST_ENDED] if the cast was resting; the caller is releasing anyway. */
    fun end(): WakeReason? = synchronized(rest) {
        rest.end().also { _resting.value = false }
    }

    /** One `state` frame's phase, as the wire spells it. */
    fun tvPhase(phase: String, nowMs: Long) =
        dispatch(synchronized(rest) { rest.onTvPhase(phase == PAUSED, nowMs).also(::published) })

    /** A command other than `ping` was handed to the control socket. */
    fun command(nowMs: Long) = activity(WakeReason.COMMAND, nowMs)

    fun activity(reason: WakeReason, nowMs: Long) =
        dispatch(synchronized(rest) { rest.onActivity(reason, nowMs).also(::published) })

    /**
     * The same as [activity] for a caller that re-takes the locks itself, already holding
     * the lock that guards them: answers the reason instead of calling the listener.
     */
    fun activityTaken(reason: WakeReason, nowMs: Long): WakeReason? =
        synchronized(rest) { rest.onActivity(reason, nowMs).also(::published) }

    /**
     * Suspends while the cast rests, answering whether it did. For the link watches, which
     * stand down with the locks: their timers would not run on a sleeping CPU anyway, and a
     * verdict on stamps from before the sleep is a misfire.
     */
    suspend fun awaitAwake(): Boolean {
        if (!_resting.value) return false
        _resting.first { !it }
        return true
    }

    /** See [CastRest.enterIfDue]. The caller lets the locks go when this answers non-null. */
    fun enterIfDue(nowMs: Long): Long? = synchronized(rest) {
        rest.enterIfDue(nowMs).also { if (it != null) _resting.value = true }
    }

    private fun published(woke: WakeReason?) {
        if (woke != null) _resting.value = false
    }

    private fun dispatch(woke: WakeReason?) {
        if (woke != null) listener?.invoke(woke)
    }

    private const val PAUSED = "paused"
}

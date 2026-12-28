package com.flick.receiver.session

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.PlaybackException
import com.flick.receiver.net.CastFailureCode
import com.flick.receiver.net.ControlCastResult
import com.flick.receiver.net.ControlCommands
import com.flick.receiver.net.ControlLossReason
import com.flick.receiver.net.ExternalSubtitle
import com.flick.receiver.net.PreflightProbe
import com.flick.receiver.net.ProbeResult
import com.flick.receiver.player.AudioTrackInfo
import com.flick.receiver.player.AudioTrackJournal
import com.flick.receiver.player.AudioTrackPick
import com.flick.receiver.player.CastStats
import com.flick.receiver.player.CastStatsTokens
import com.flick.receiver.player.PlaybackFailureClassifier
import com.flick.receiver.player.PlaybackPhase
import com.flick.receiver.player.SessionPlayer
import com.flick.receiver.summon.SummonWaitPolicy
import com.flick.receiver.subtitles.OnlineSubtitleCast
import com.flick.receiver.util.FlickLog
import com.flick.receiver.util.IncidentJournal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

sealed interface MediaStage {
    data object None : MediaStage
    data class Checking(val castId: String, val controlLeaseGeneration: Long) : MediaStage
    data class Preparing(val castId: String, val controlLeaseGeneration: Long) : MediaStage
    data class Active(val castId: String, val controlLeaseGeneration: Long) : MediaStage
    data class Error(
        val castId: String?,
        val code: CastFailureCode,
        val controlLeaseGeneration: Long?,
        val detail: ReceiverFaultDetail = ReceiverFaultDetail.None,
        /**
         * Whether the film had reached its first frame. Already computed for the
         * phone's terminal frame; carried here too because it is the only thing
         * separating "never started" from "died mid-film", and a card that gets it
         * wrong says "mid-film" about a pre-flight probe.
         */
        val beforeReady: Boolean = true,
    ) : MediaStage {
        val kind get() = errorKindFor(code)
        val face get() = receiverErrorFace(code, detail)
    }
}

/**
 * The wire-facing summary of what happened: three values, one per party the terminal
 * frame can indict. The SCREEN reads [MediaStage.Error.face] instead — this grain is
 * what let a decoder failure render as "Your phone stopped serving".
 */
enum class ErrorKind {
    /** Reachable, but the bytes stopped arriving: the sender's side of the fault. */
    NotServing,

    /** The phone left the network. */
    Unreachable,

    /** The bytes arrived and this TV cannot play them. Nothing is wrong with the phone. */
    Unplayable,
}

/**
 * A fault in the media or in this TV's ability to decode it — never the sender's.
 *
 * [CastFailureCode.DECODER_INIT] belongs here: whether the decoder failed to configure
 * or the render path would not open, the phone did its job. So do the malformed and
 * unsupported-container verdicts, which are statements about the file.
 */
private val UNPLAYABLE_CODES = setOf(
    CastFailureCode.MALFORMED_MEDIA,
    CastFailureCode.UNSUPPORTED_CONTAINER,
    CastFailureCode.UNSUPPORTED_VIDEO_FORMAT,
    CastFailureCode.UNSUPPORTED_VIDEO_CODEC,
    CastFailureCode.UNSUPPORTED_HDR_PROFILE,
    CastFailureCode.DECODER_INIT,
)

fun errorKindFor(code: CastFailureCode): ErrorKind = when {
    code == CastFailureCode.MEDIA_UNREACHABLE -> ErrorKind.Unreachable
    code in UNPLAYABLE_CODES -> ErrorKind.Unplayable
    else -> ErrorKind.NotServing
}

/**
 * A seek the receiver has issued to the player and has not yet seen it confirm.
 *
 * [originMs] is the position the seek departed from, and it is what gives the
 * reconciliation a direction: ExoPlayer masks `currentPosition` with the requested
 * target the moment `seekTo` returns, so which side of the target a sample falls on
 * is all that separates a landing from a sample taken before the seek was issued.
 */
internal data class PendingSeek(
    val targetMs: Long,
    val originMs: Long,
    val issuedAtElapsedMs: Long,
)

/** Where an issued seek stands against the confirmed-position feed. */
internal enum class SeekPhase {
    /** Not reported yet: the target is the viewer's, not the clock's. */
    InFlight,

    /** Reported, but not yet long enough to have been read. */
    Settling,

    /** Reconciled, or given up on: the target follows the confirmed clock again. */
    Landed,
}

/**
 * When an issued seek has arrived. Pure, because the cases that matter — a sample
 * taken before the seek, an overshoot, a second seek issued over the first, a
 * target the player never reports — are exactly the ones a running TV cannot be
 * asked to reproduce.
 *
 * The confirmed-position feed cannot answer this by itself: it ticks every 100 ms
 * whether or not a seek is outstanding, so resolving on the next tick resolves on
 * an arbitrary boundary — usually one that arrives before the player has moved.
 */
internal object SeekReconciler {
    /**
     * How far past the target still counts as the target. The feed samples every
     * 100 ms and the film keeps running while the seek completes, so a landing is
     * always read slightly late; four samples covers that and stays far inside the
     * ±10 s the D-pad moves.
     */
    const val TOLERANCE_MS = 400L

    /**
     * The floor under the visible state. ExoPlayer masks its position with the
     * requested target as soon as the seek is issued, so a single press is
     * reconciled by the very next sample — and a claim that appears and clears
     * inside 100 ms is a flicker at three metres, not a state.
     */
    const val MIN_VISIBLE_MS = 300L

    /**
     * When to stop waiting. A target the player accepted is reported on the next
     * sample; only a request it clamped, or never received because no player was
     * attached, can miss — and the chrome may not go on claiming a sync that will
     * never land.
     */
    const val DEADLINE_MS = 1_500L

    fun phaseOf(pending: PendingSeek, positionMs: Long, nowElapsedMs: Long): SeekPhase {
        val elapsedMs = nowElapsedMs - pending.issuedAtElapsedMs
        return when {
            elapsedMs >= DEADLINE_MS -> SeekPhase.Landed
            !reported(pending, positionMs) -> SeekPhase.InFlight
            elapsedMs < MIN_VISIBLE_MS -> SeekPhase.Settling
            else -> SeekPhase.Landed
        }
    }

    private fun reported(pending: PendingSeek, positionMs: Long): Boolean = when {
        abs(positionMs - pending.targetMs) <= TOLERANCE_MS -> true
        pending.targetMs >= pending.originMs -> positionMs >= pending.targetMs
        else -> positionMs <= pending.targetMs
    }
}

/** PlayerController stops a seek this far short of the end; a target must agree. */
private const val SEEK_END_GUARD_MS = 1_000L

/**
 * Where the player will actually land, mirroring `PlayerController.seekTo`. The
 * reconciliation measures the reported position against this value, so a target
 * the player will never report — anything past the end guard — would otherwise
 * hold the chrome on "syncing" until the deadline expired.
 */
internal fun clampedSeekTarget(requestedMs: Long, durationMs: Long): Long {
    val floored = requestedMs.coerceAtLeast(0L)
    // PlaybackFrame reports 0 for a duration Media3 has not resolved yet, which is
    // the one case PlayerController leaves unclamped.
    if (durationMs <= 0L) return floored
    return floored.coerceAtMost((durationMs - SEEK_END_GUARD_MS).coerceAtLeast(0L))
}

/**
 * Main-thread owner of the receiver's cast transaction. Every asynchronous path
 * closes over a [CastGenerationGate] value so an A callback cannot affect B.
 */
class SessionController(
    private val controller: SessionPlayer,
    private val scope: CoroutineScope,
    private val lifecycleStarted: () -> Boolean,
    /** Injectable because it is the one step of a load that touches the LAN. */
    private val probe: suspend (String) -> ProbeResult = { url -> PreflightProbe.probe(url) },
    private val foreground: ForegroundRequest = ForegroundRequest.None,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    /** Injectable for the reason [probe] is: it probes the phone and asks the radio to act. */
    private val directLink: DirectLinkGuard = DirectLinkGuard.None,
    /** Where each film's picture last stopped on this TV; in memory only unless given a store. */
    private val resumePoints: ResumePoints = ResumePoints(),
    /** Where each cast's one `cast_summary` goes (log-upload §3). */
    private val castSummary: (List<Pair<String, Any?>>) -> Unit = { IncidentJournal.record("cast_summary", *it.toTypedArray()) },
) : ControlCommands {
    var stage by mutableStateOf<MediaStage>(MediaStage.None)
        private set
    var title by mutableStateOf<String?>(null)
        private set
    var seekTargetMs by mutableStateOf(0L)
        private set

    /**
     * The one seek the chrome is presenting. Compose state, because [seeking] is
     * derived from it and is read from composition — and derived rather than a
     * second flag so the two can never disagree.
     */
    private var pendingSeek by mutableStateOf<PendingSeek?>(null)

    /**
     * The last feed tick that found the player still scrubbing, or [NO_SCRUB_TICK]. Plain
     * rather than Compose state because it is written at the feed rate for a whole drag;
     * the pending seek is re-stamped with it once, when the drag ends.
     */
    private var lastScrubTickMs = NO_SCRUB_TICK

    /** True until the TV's own position feed confirms the seek that was issued. */
    val seeking: Boolean get() = pendingSeek != null

    var chromePoke by mutableStateOf(0)
        private set

    /**
     * Whether the playing film has lost its control socket and is being held for its
     * phone — see [CastReattachPolicy]. The film is still on screen; this only says
     * nobody is driving it.
     */
    var reconnecting by mutableStateOf(false)
        private set

    /** The paired phone [reconnecting] is waiting on, when the loss could name it. */
    var reconnectingKeyId by mutableStateOf<String?>(null)
        private set

    private val gate = CastGenerationGate()
    /** Phone seeks only; a cast change resets it so a new film never inherits a drag. */
    private val scrubCadence = ScrubCadence()
    private val castId get() = gate.castId
    private val generation get() = gate.generation
    /** The control connection that synchronously adopted [castId]. */
    private var controlLeaseGeneration: Long? = null
    private var probeJob: Job? = null
    /** The waiting sentence a dropped socket owes the room — see [onControlLost]. */
    private var controlLossAnnounceJob: Job? = null
    private var startupDeadlineJob: Job? = null
    private var startupRetries = 0
    private var startupDeadlineElapsedMs = 0L
    /** Whether this cast has already spent its one rotation grant — see [StartupDeadlinePolicy]. */
    private var startupDeadlineExtended = false
    private var startupUrl: String? = null
    /**
     * The external subtitle the live session is actually prepared with. A reload
     * frame is measured against this, so it has to be written by every path that
     * re-prepares the media — not only the startup transaction that sets it first.
     */
    private var preparedSubtitle: ExternalSubtitle? = null
    private var startupPositionMs = 0L
    /**
     * The URL the running player is fetching. Unlike [startupUrl] it survives the first
     * frame, because a reattach is measured against it for as long as the film plays.
     */
    private var castUrl: String? = null
    private var orphan: OrphanedCast? = null
    private var orphanJob: Job? = null
    /** The lease the held film's phone came back on, while it has not asked for the film. */
    private var returnedLease: Long? = null
    private var returnedJob: Job? = null
    /** The film [castId] plays, as [resumePoints] names it. */
    private var castFilm: FilmKey? = null
    /**
     * Where the film was when its control link went, for as long as it has not come back
     * — see [ResumePoint.heardMs]. It outlives the hold itself, because every teardown
     * clears the hold before it is done reading where the film stopped.
     */
    private var heardAtLossMs: Long? = null
    private var retainedResult: ControlCastResult? = null
    private var terminal: ((String, CastFailureCode, Boolean, Int?, Boolean) -> Unit)? = null
    private var ready: ((String, Long, Long) -> Unit)? = null
    private var audioSilent: ((String, String) -> Unit)? = null
    /** Whether this cast has already told the phone its film plays silent. */
    private var audioSilentSent = false
    private var audioTracksEmit: ((String, List<AudioTrackInfo>, Boolean) -> Unit)? = null
    /** The current cast's last published audio listing; held until `loadReady` lets it out. */
    private var latestAudioTracks: List<AudioTrackInfo> = emptyList()
    /** The phone's applied pick that no listing has confirmed yet, and its fallback answer. */
    private var owedAudioTrack: Int? = null
    private var owedAudioAnswerJob: Job? = null

    /** The cast the open `cast_summary` is about; null once it has been written. */
    private var summaryCastId: String? = null
    private var summaryAcceptedMs = 0L
    private var summaryFirstFrameMs = NO_FIRST_FRAME
    /** Players started for it; until the first, the player's counters are the last cast's. */
    private var summaryStartups = 0

    /** What the players started before the current one counted: each start resets the player's counters. */
    private var summaryEarlier = CastStats.NONE

    /**
     * The last cast a stop command ended: the phone's Stop or this TV's Back. Set before the
     * stage leaves it, so whoever sees the stage go reads which exit it was.
     */
    var lastStoppedCastId: String? = null
        private set

    /**
     * The playing cast's id and the media URL its player fetches, only while the stage
     * is Active. Read at call time: a reload or reattach may replace the URL.
     */
    fun activeCastMedia(): OnlineSubtitleCast? {
        val active = stage as? MediaStage.Active ?: return null
        val url = castUrl ?: return null
        return OnlineSubtitleCast(active.castId, url)
    }

    init {
        controller.setPlaybackFailureListener(::onPlaybackError)
        controller.setExternalSubtitleDroppedListener(::onExternalSubtitleDropped)
        controller.setSilentAudioListener(::onSilentAudio)
        controller.setAudioTracksListener(::onAudioTracks)
    }

    fun attachTerminal(emit: (String, CastFailureCode, Boolean, Int?, Boolean) -> Unit) { terminal = emit }
    fun attachReady(emit: (String, Long, Long) -> Unit) { ready = emit }
    fun attachAudioSilent(emit: (String, String) -> Unit) { audioSilent = emit }
    /** `(castId, tracks, forced)`; called only once the cast's `loadReady` has gone out. */
    fun attachAudioTracks(emit: (String, List<AudioTrackInfo>, Boolean) -> Unit) { audioTracksEmit = emit }
    fun pokeChrome() { chromePoke++ }
    fun onPlay() { castId?.let(::onPlay) }
    fun onPause() { castId?.let(::onPause) }
    // Absolute, never expressed as a skip: a replay's destination is the start of the
    // film, while a skip's target is derived from wherever the player currently reports
    // itself — and at Ended that position has already been clamped to the duration.
    fun onSeek(posMs: Long) { castId?.let { seek(it, posMs, fromPhone = false) } }
    fun onSkip(deltaMs: Long) { castId?.let { onSkip(it, deltaMs) } }
    fun onSetVolume(level: Float) { castId?.let { onSetVolume(it, level) } }

    /** Synchronous adoption is the commit boundary for ControlServer.loadAccepted. */
    override fun onLoadMedia(
        controlLeaseGeneration: Long,
        castId: String,
        url: String,
        title: String,
        durationMs: Long,
        startMs: Long,
        subtitle: ExternalSubtitle?,
        keyId: String?,
    ): ControlCastResult {
        // Reached while a cast is held only when [onReadoptMedia] refused this frame,
        // so it is someone else's cast, or another film: it supersedes the held one as
        // a new cast. The retained result is the held film's, and replaying it for a
        // frame that did not re-adopt it would hand that film to the sender.
        if (orphan != null) {
            FlickLog.i("cast", "orphan superseded castIdFp=${FlickLog.fp(castId)}")
            clearOrphan()
            retainedResult = null
        }
        replayResult(castId)?.let { retained ->
            if (!CastReattachPolicy.restartsAfterFailure(retained, this.controlLeaseGeneration, controlLeaseGeneration)) {
                return retained
            }
            FlickLog.i("cast", "failed cast restarted for its phone castIdFp=${FlickLog.fp(castId)}")
            retainedResult = null
        }
        // An A/V nudge belongs to the film it was dialled in for, and this is the
        // only path a genuinely new castId reaches: control ownership routes a
        // repeat for the live cast to [onReloadMedia], and a replayable retained
        // result has already returned above. Resetting any lower down would reach
        // the cases that must NOT lose the delay — the subtitle swap that falls
        // back to [beginLoad] before the first frame, a startup retry, and the
        // player rebuild a background/foreground cycle causes.
        controller.setAudioDelay(0)
        // The audio-track choice is the cast's on exactly the delay's terms: kept by a
        // reload, a startup retry and a player rebuild, never carried into another film.
        controller.clearAudioTrackChoice()
        // The same seam, for a reading rather than a setting: the notice is once per
        // CAST, and the player's own latch is cleared by every RELOAD too — so an
        // external subtitle attached mid-watch re-raises the identical reading for
        // the identical film, and without this the phone would be told twice.
        audioSilentSent = false
        return beginLoad(controlLeaseGeneration, castId, url, title, durationMs, startMs, subtitle, keyId)
    }

    /**
     * The phone re-issues `loadMedia` for the SAME castId when the user attaches or
     * removes an external subtitle mid-watch, because the served file, not the cast,
     * is what changed. Control ownership classifies that as a duplicate, so without
     * this the frame would be answered from the retained result and the selection
     * would never reach the player. Only a changed subtitle re-prepares: an ordinary
     * retransmit still replays and costs the user nothing.
     *
     * A cast that has already reached Active reloads in place — see [reloadInPlace].
     * The full load is reserved for a reload that arrives before there is anything
     * to reload, where the startup transaction is the correct one.
     */
    override fun onReloadMedia(
        controlLeaseGeneration: Long,
        castId: String,
        url: String,
        title: String,
        durationMs: Long,
        startMs: Long,
        subtitle: ExternalSubtitle?,
        keyId: String?,
    ): ControlCastResult? {
        if (castId != this.castId || controlLeaseGeneration != this.controlLeaseGeneration) return null
        if (subtitle == preparedSubtitle) return null
        val inPlace = stage is MediaStage.Active
        FlickLog.i(
            "cast",
            "reload reason=subtitle castIdFp=${FlickLog.fp(castId)} extSub=${subtitle != null} inPlace=$inPlace",
        )
        if (inPlace && reloadInPlace(castId, url, startMs, subtitle)) return retainedResult
        return beginLoad(controlLeaseGeneration, castId, url, title, durationMs, startMs, subtitle, keyId)
    }

    /**
     * The reload a cast that is ALREADY PLAYING takes, and deliberately not a load
     * transaction. [beginLoad] drops the stage to Checking, which maps to a covered
     * surface mode and makes the UI rebuild the PlayerView's SurfaceView, while
     * [SessionPlayer.playStartup] releases the very player that is presenting.
     * The replacement then prepared against a surface that never presented, so no
     * first frame was ever signalled and the startup deadline — whose only disarm
     * path is that frame — tore down a healthy cast ~18 s after a subtitle was
     * attached or removed.
     *
     * Staying Active is therefore the fix, not an optimisation: the surface mode
     * never leaves VisiblePlayback, the player and its bindings survive, and no
     * deadline is armed. A reload that genuinely fails is a steady-state playback
     * error, reported through [onPlaybackError] — a cast that has already started
     * can never fail with a startup code.
     *
     * False means there was no live player after all, and the caller falls back to
     * the full load, which is exactly the right transaction when nothing is playing.
     */
    private fun reloadInPlace(
        castId: String,
        url: String,
        startMs: Long,
        subtitle: ExternalSubtitle?,
    ): Boolean {
        if (!controller.reloadInPlace(url, startMs, mediaIdFor(castId, generation), subtitle)) return false
        preparedSubtitle = subtitle
        castUrl = url
        return true
    }

    /**
     * The cold-start transaction: it arms the startup deadline and adopts a new
     * player. A cast arriving over a running film keeps the old player rendering
     * until [startPlayer] replaces it, so the TV never blanks any earlier than the
     * new prepare demands.
     */
    private fun beginLoad(
        controlLeaseGeneration: Long,
        castId: String,
        url: String,
        title: String,
        durationMs: Long,
        startMs: Long,
        subtitle: ExternalSubtitle?,
        keyId: String?,
    ): ControlCastResult {
        this.castId?.takeIf { it != castId }?.let {
            closeSummary(it, "replaced")
            IncidentJournal.record("cast_end", "cast" to journalId(it), "reason" to "replaced")
        }
        openSummary(castId)
        // Before the invalidate, and before the lookup below: the film this load replaces
        // may be the very one it is picking back up.
        rememberStop()
        invalidate(clearRetained = true)
        val accepted = ControlCastResult.Accepted(castId)
        retainedResult = accepted
        val generation = gate.adopt(castId, controlLeaseGeneration)
        this.controlLeaseGeneration = controlLeaseGeneration
        this.title = title
        val film = FilmKey(keyId, title, durationMs)
        castFilm = film
        // The phone's start is the last position it heard; where the picture actually
        // stopped is this TV's to say — see [ResumePointPolicy].
        val resumeMs = resumePoints.startMs(film, startMs)
        seekTargetMs = resumeMs
        stage = MediaStage.Checking(castId, controlLeaseGeneration)
        startupUrl = url
        castUrl = url
        preparedSubtitle = subtitle
        startupPositionMs = resumeMs
        startupRetries = 0
        startupDeadlineExtended = false
        armStartupDeadline(castId, generation, STARTUP_DEADLINE_MS)
        FlickLog.i(
            "cast",
            "stage=checking castIdFp=${FlickLog.fp(castId)} src=${FlickLog.endpoint(url)} " +
                "startMs=$startMs resumeMs=$resumeMs durationMs=$durationMs",
        )
        IncidentJournal.record("cast_start", "cast" to journalId(castId), "subtitle" to (subtitle != null))
        if (resumeMs != startMs) {
            IncidentJournal.record("resume_point", "cast" to journalId(castId), "asked_ms" to startMs, "start_ms" to resumeMs)
        }
        val started = clock()
        probeJob = scope.launch {
            val hold = if (!lifecycleStarted()) foreground.holdAwake() else 0L
            try {
                var probeStarted = clock()
                var result = probe(url)
                // The phone reached this TV to send the cast and this TV cannot reach
                // the phone: the fingerprint of a direct link only this TV still holds.
                // One repair, then up to two more pre-flights — the link can take a
                // couple of seconds to come back — inside the same startup deadline.
                if (result == ProbeResult.Unreachable && gate.isCurrent(castId, generation)) {
                    FlickLog.i("probe", "link repair start latencyMs=${clock() - probeStarted}")
                    val repaired = directLink.repairUnreachablePeer(url)
                    if (!gate.isCurrent(castId, generation)) return@launch
                    IncidentJournal.record("preflight_repair", "cast" to journalId(castId), "torn_down" to repaired)
                    if (repaired) {
                        for ((attempt, waitMs) in PREFLIGHT_RECHECK_DELAYS_MS.withIndex()) {
                            if (result != ProbeResult.Unreachable) break
                            delay(waitMs)
                            if (!gate.isCurrent(castId, generation)) return@launch
                            if (clock() >= startupDeadlineElapsedMs) break
                            probeStarted = clock()
                            result = probe(url)
                            if (!gate.isCurrent(castId, generation)) return@launch
                            IncidentJournal.record(
                                "preflight_retry",
                                "cast" to journalId(castId),
                                "attempt" to attempt + 1,
                                "ok" to (result is ProbeResult.Ok),
                            )
                        }
                    }
                }
                when (result) {
                    is ProbeResult.Ok -> {
                        FlickLog.i("probe", "result=Ok latencyMs=${result.latencyMs}")
                        if (!gate.isCurrent(castId, generation)) return@launch
                        if (!lifecycleStarted()) {
                            val budgetMs = SummonWaitPolicy.budgetMs(clock(), startupDeadlineElapsedMs)
                            if (budgetMs <= 0L || !foreground.request()) {
                                fail(castId, generation, CastFailureCode.TV_BACKGROUNDED, retryable = false, beforeReady = true)
                                return@launch
                            }
                            // Not the verdict: STARTED can land in the same main-thread turn as
                            // the timeout, so only lifecycleStarted() below decides.
                            foreground.awaitStarted(budgetMs)
                            if (!gate.isCurrent(castId, generation)) return@launch
                            if (!lifecycleStarted()) {
                                foreground.missed()
                                fail(
                                    castId,
                                    generation,
                                    CastFailureCode.TV_BACKGROUNDED,
                                    retryable = false,
                                    beforeReady = true,
                                    rendered = false,
                                )
                                return@launch
                            }
                        }
                        controller.recordProbeLatency(result.latencyMs)
                        startPlayer(castId, generation, result.latencyMs, started)
                    }
                    ProbeResult.Unreachable -> {
                        FlickLog.w("probe", "result=Unreachable latencyMs=${clock() - probeStarted}")
                        fail(castId, generation, CastFailureCode.MEDIA_UNREACHABLE, true, beforeReady = true)
                    }
                    ProbeResult.ConnectionRefused -> {
                        FlickLog.w("probe", "result=ConnectionRefused latencyMs=${clock() - probeStarted}")
                        fail(castId, generation, CastFailureCode.SENDER_NOT_SERVING, true, beforeReady = true)
                    }
                    is ProbeResult.HttpError -> {
                        FlickLog.w("probe", "result=HttpError status=${result.status ?: -1} latencyMs=${clock() - probeStarted}")
                        fail(castId, generation, CastFailureCode.HTTP_REJECTED, true, result.status, true)
                    }
                    ProbeResult.BadResponse -> {
                        FlickLog.w("probe", "result=BadResponse latencyMs=${clock() - probeStarted}")
                        fail(castId, generation, CastFailureCode.HTTP_REJECTED, true, beforeReady = true)
                    }
                }
            } finally {
                foreground.release(hold)
            }
        }
        return accepted
    }

    /**
     * The startup budget, both halves at once, because they are one deadline.
     * [startupDeadlineElapsedMs] is the value [startPlayer] and
     * [StartupRetryPolicy] measure against; the job is what actually fails the
     * cast. Moving either alone leaves the transaction disagreeing with its own
     * timer, and the timer is the one that wins.
     */
    private fun armStartupDeadline(castId: String, generation: Long, budgetMs: Long) {
        startupDeadlineElapsedMs = clock() + budgetMs
        startupDeadlineJob?.cancel()
        startupDeadlineJob = scope.launch {
            delay(budgetMs)
            if (gate.isCurrent(castId, generation) && stage !is MediaStage.Active) {
                fail(castId, generation, CastFailureCode.STARTUP_TIMEOUT, retryable = true, beforeReady = true)
            }
        }
    }

    /**
     * Give back the time a picture-orientation re-prepare took, once per cast.
     *
     * The budget exists to judge the link, and a rotation correction is the
     * receiver's own decision to configure the decoder again — see
     * [StartupDeadlinePolicy] for why that may not be charged to it, and for the
     * bound. Reached only from the startup callback the player holds while a
     * first frame is still outstanding, so a corrected cast that never needed
     * this never touches it.
     */
    private fun extendStartupDeadlineForRotation(castId: String, generation: Long) {
        if (!gate.isCurrent(castId, generation)) return
        val budgetMs = StartupDeadlinePolicy.budgetAfterRotationRePrepare(
            deadlineElapsedMs = startupDeadlineElapsedMs,
            alreadyExtended = startupDeadlineExtended,
            nowElapsedMs = clock(),
        ) ?: return
        startupDeadlineExtended = true
        armStartupDeadline(castId, generation, budgetMs)
        FlickLog.i(
            "cast",
            "startupDeadline reason=rotation grantedMs=${StartupDeadlinePolicy.ROTATION_EXTENSION_MS} " +
                "budgetMs=$budgetMs castIdFp=${FlickLog.fp(castId)}",
        )
    }

    override fun replayResult(castId: String): ControlCastResult? = retainedResult?.takeIf { resultCastId(it) == castId }

    override fun onReadoptMedia(
        controlLeaseGeneration: Long,
        keyId: String,
        castId: String,
        url: String,
    ): ControlCastResult.Ready? {
        val id = this.castId ?: return null
        val active = stage is MediaStage.Active
        val held = orphan
        if (held != null) {
            if (!active || !lifecycleStarted()) return null
            if (!CastReattachPolicy.readopts(held, keyId, castId, url, clock())) return null
            clearOrphan()
            heardAtLossMs = null
            this.controlLeaseGeneration = controlLeaseGeneration
            gate.rebindLease(controlLeaseGeneration)
            stage = MediaStage.Active(id, controlLeaseGeneration)
            FlickLog.i("cast", "orphan readopted castIdFp=${FlickLog.fp(id)}")
        } else {
            if (controlLeaseGeneration != this.controlLeaseGeneration) return null
            if (!CastReattachPolicy.continues(id, castUrl, active, castId, url)) return null
            FlickLog.i("cast", "takeover readopted castIdFp=${FlickLog.fp(id)}")
        }
        return ControlCastResult.Ready(castId, probeLatencyMs = 0L, startupMs = 0L)
    }

    override fun onControlLeaseMoved(fromGeneration: Long, toGeneration: Long) {
        if (castId == null || controlLeaseGeneration != fromGeneration) return
        scrubCadence.reset()
        controlLeaseGeneration = toGeneration
        gate.rebindLease(toGeneration)
        stage = when (val value = stage) {
            is MediaStage.Checking -> value.copy(controlLeaseGeneration = toGeneration)
            is MediaStage.Preparing -> value.copy(controlLeaseGeneration = toGeneration)
            is MediaStage.Active -> value.copy(controlLeaseGeneration = toGeneration)
            else -> value
        }
    }

    /**
     * The phone a film is held for is back on a control socket. Its reattach load follows
     * within moments when it still wants the film; a phone that keeps that socket for
     * [CastReattachPolicy.RETURNED_GRACE_MS] and never sends one has dropped the film on
     * its side, and the hold ends quietly, with no card blaming a link that is plainly up.
     *
     * The clock belongs to that one lease. A recovery that is still shaky loses the
     * socket before the load is out and dials again, so [onControlLost] for the lease
     * stops the clock and the hold stands, and the next lease starts its own. A socket
     * that dies without this TV seeing it cannot be told from a silent phone and still
     * ends the hold; the stop is remembered, so the phone's next load restarts the film
     * on the same frame.
     *
     * A return that outruns the loss it follows finds nothing held and is ignored; that
     * hold then runs its full length, which is only the behaviour without this.
     */
    override fun onPhoneReturned(keyId: String, leaseGeneration: Long) {
        val held = orphan ?: return
        // Whoever it is, the lease before this one was displaced by it.
        forgetReturnedPhone()
        if (held.keyId != keyId) return
        FlickLog.i("cast", "orphan phone returned castIdFp=${FlickLog.fp(held.castId)}")
        returnedLease = leaseGeneration
        returnedJob = scope.launch {
            delay(CastReattachPolicy.RETURNED_GRACE_MS)
            if (returnedLease != leaseGeneration || orphan?.castId != held.castId || castId != held.castId) return@launch
            FlickLog.w("cast", "orphan dropped by its phone castIdFp=${FlickLog.fp(held.castId)}")
            closeSummary(held.castId, "dropped_by_phone")
            IncidentJournal.record("cast_end", "cast" to journalId(held.castId), "reason" to "dropped_by_phone")
            invalidateToNone(clearRetained = true)
        }
    }

    private fun forgetReturnedPhone() {
        val job = returnedJob
        returnedJob = null
        returnedLease = null
        job?.cancel()
    }

    /**
     * A held cast whose phone was just forgotten ends the way a Forget ends a cast that
     * phone was still driving: quietly, and at once. That phone can no longer prove
     * itself here, so waiting out the grace for it would only leave a film nobody can
     * stop from their phone.
     */
    override fun onPhoneForgotten(keyId: String?) {
        val held = orphan ?: return
        if (keyId != null && held.keyId != keyId) return
        FlickLog.i("cast", "orphan forgotten castIdFp=${FlickLog.fp(held.castId)}")
        closeSummary(held.castId, "forgotten")
        IncidentJournal.record("cast_end", "cast" to journalId(held.castId), "reason" to "forgotten")
        invalidateToNone(clearRetained = true, keepPoint = false)
    }

    private fun startPlayer(castId: String, generation: Long, probeLatencyMs: Long, startedElapsedMs: Long) {
        if (!gate.isCurrent(castId, generation) || clock() >= startupDeadlineElapsedMs) {
            fail(castId, generation, CastFailureCode.STARTUP_TIMEOUT, true, beforeReady = true)
            return
        }
        val lease = controlLeaseGeneration ?: return
        stage = MediaStage.Preparing(castId, lease)
        val url = startupUrl ?: run {
            fail(castId, generation, CastFailureCode.UNKNOWN, false, beforeReady = true)
            return
        }
        if (summaryCastId == castId) {
            if (summaryStartups > 0) summaryEarlier += runCatching { controller.castStats() }.getOrDefault(CastStats.NONE)
            summaryStartups++
        }
        controller.playStartup(
            url = url,
            startMs = startupPositionMs,
            mediaId = mediaIdFor(castId, generation),
            subtitle = preparedSubtitle,
            onFirstFrame = firstFrame@{
                if (!gate.isCurrent(castId, generation)) return@firstFrame
                startupDeadlineJob?.cancel()
                startupDeadlineJob = null
                if (summaryCastId == castId && summaryFirstFrameMs == NO_FIRST_FRAME) summaryFirstFrameMs = clock()
                // The live lease, not the one captured at prepare: a takeover can have
                // moved the cast to the phone's new socket while it was still starting.
                stage = MediaStage.Active(castId, controlLeaseGeneration ?: lease)
                // Spent: from here the phone hears this film's position from the feed.
                castFilm?.let(resumePoints::forget)
                FlickLog.i("cast", "stage=active castIdFp=${FlickLog.fp(castId)} startupMs=${clock() - startedElapsedMs}")
                IncidentJournal.record("cast_ready", "cast" to journalId(castId), "startup_ms" to clock() - startedElapsedMs)
                directLink.watchCast(castId, castUrl ?: url)
                val outcome = ControlCastResult.Ready(
                    castId = castId,
                    probeLatencyMs = probeLatencyMs,
                    startupMs = clock() - startedElapsedMs,
                )
                retainedResult = outcome
                ready?.invoke(castId, outcome.probeLatencyMs, outcome.startupMs)
                // Only now: a listing that went out ahead of `loadReady` would reach a
                // phone that has not adopted the cast it names.
                emitAudioTracks(castId, forced = false)
            },
            onError = { error, detail ->
                onStartupError(castId, generation, probeLatencyMs, startedElapsedMs, error, detail)
            },
            onRotationRePrepare = { extendStartupDeadlineForRotation(castId, generation) },
        )
    }

    private fun onStartupError(
        castId: String,
        generation: Long,
        probeLatencyMs: Long,
        startedElapsedMs: Long,
        error: PlaybackException,
        detail: ReceiverFaultDetail,
    ) {
        if (!gate.isCurrent(castId, generation)) return
        val retryDelay = StartupRetryPolicy.delayForRetry(
            completedRetries = startupRetries,
            isTransientIo = PlaybackFailureClassifier.isStartupRetryable(error),
            nowMs = clock(),
            deadlineMs = startupDeadlineElapsedMs,
        )
        if (retryDelay != null) {
            startupRetries++
            scope.launch {
                delay(retryDelay)
                if (gate.isCurrent(castId, generation) && stage !is MediaStage.Active) {
                    startPlayer(castId, generation, probeLatencyMs, startedElapsedMs)
                }
            }
            return
        }
        fail(
            castId,
            generation,
            if (PlaybackFailureClassifier.isStartupRetryable(error)) CastFailureCode.STARTUP_TIMEOUT else PlaybackFailureClassifier.classify(error),
            retryable = PlaybackFailureClassifier.isStartupRetryable(error),
            beforeReady = true,
            detail = detail,
        )
    }

    /**
     * The exact exception comes from PlayerController, rather than a polling phase.
     *
     * The gate — not the stage — is what answers "is this callback still mine". A stage
     * test discarded every fatal error raised outside Active and left the cast to expire
     * as STARTUP_TIMEOUT eighteen seconds later, under a screen still saying the film was
     * starting; [fail] re-asks the generation question and drops a genuinely stale one.
     */
    private fun onPlaybackError(error: PlaybackException, detail: ReceiverFaultDetail) {
        val id = castId ?: return
        fail(
            id,
            generation,
            PlaybackFailureClassifier.classify(error),
            retryable = true,
            beforeReady = TerminalPhase.beforeReady(stage),
            detail = detail,
        )
    }

    /**
     * Tell the phone its film is playing silent, at most once per cast.
     *
     * A courtesy and never a requirement. It is deliberately not gated on [stage]:
     * `onTracksChanged` arrives before the first frame, so this can be decided while
     * the cast is still Preparing, and holding it back until Active would lose it
     * entirely for a cast that never gets there. Nothing downstream may treat it as
     * a failure — the film keeps playing either way.
     *
     * The media-id test is [onExternalSubtitleDropped]'s, for the same reason: a
     * stale player callback must not be filed against a newer cast.
     */
    private fun onSilentAudio(mediaId: String, mimeType: String) {
        val id = castId ?: return
        if (mediaId != mediaIdFor(id, generation)) return
        if (audioSilentSent) return
        audioSilentSent = true
        audioSilent?.invoke(id, mimeType)
    }

    /** A stale player callback must not rewrite a newer subtitle or cast generation. */
    private fun onExternalSubtitleDropped(mediaId: String, subtitle: ExternalSubtitle) {
        val id = castId ?: return
        if (mediaId != mediaIdFor(id, generation)) return
        if (preparedSubtitle != subtitle) return
        preparedSubtitle = null
    }

    private fun fail(
        id: String,
        generation: Long,
        code: CastFailureCode,
        retryable: Boolean,
        status: Int? = null,
        beforeReady: Boolean,
        detail: ReceiverFaultDetail = ReceiverFaultDetail.None,
        rendered: Boolean = true,
    ) {
        if (!gate.isCurrent(id, generation)) return
        rememberStop()
        clearOrphan()
        scrubCadence.reset()
        directLink.releaseCast()
        FlickLog.w("cast", "fail code=${code.wire} detail=$detail retryable=$retryable beforeReady=$beforeReady status=${status ?: -1} castIdFp=${FlickLog.fp(id)}")
        IncidentJournal.record(
            "cast_fail",
            "cast" to journalId(id),
            "code" to code,
            "retryable" to retryable,
            "before_ready" to beforeReady,
            "status" to (status ?: -1),
        )
        closeSummary(id, "failed", "code" to code, "before_ready" to beforeReady)
        // Safe from inside the probe coroutine itself: nothing suspends after fail() there,
        // and its finally still releases the hold.
        probeJob?.cancel(); probeJob = null
        controller.stop()
        startupDeadlineJob?.cancel()
        startupDeadlineJob = null
        val outcome = ControlCastResult.Failed(id, code, retryable, status, beforeReady)
        retainedResult = outcome
        // [detail] never reaches the wire: the frame below carries [code] alone, which is
        // the whole of the vocabulary the sender validates against.
        // Unrendered only for a summon that missed: nobody saw this cast on the TV, and a
        // trampoline that lands late must open Flick on Idle, not on a card for a cast
        // the phone has already reported and moved past.
        if (rendered) {
            stage = MediaStage.Error(id, code, controlLeaseGeneration, detail, beforeReady)
        } else {
            stage = MediaStage.None
            title = null
            seekTargetMs = 0L
        }
        terminal?.invoke(id, code, retryable, status, beforeReady)
        // Keep only the immutable result for a duplicate replay; no player or
        // active ownership survives a terminal failure.
        gate.invalidate()
        clearStartupState()
        castFilm = null
        heardAtLossMs = null
    }

    // The phone ends a drag by sending the viewer's play or pause right after its last
    // seek, so either verb lands the drag before it acts.
    override fun onPlay(castId: String) {
        if (!current(castId)) return
        controller.landScrub()
        controller.resume()
    }
    override fun onPause(castId: String) {
        if (!current(castId)) return
        controller.landScrub()
        controller.pause()
    }
    override fun onSeek(castId: String, posMs: Long) = seek(castId, posMs, fromPhone = true)

    private fun seek(castId: String, posMs: Long, fromPhone: Boolean) {
        if (!current(castId)) return
        // Sampled BEFORE the seek: the player masks its position with the target
        // as soon as it is issued, and a pending seek whose origin is its own
        // target has lost the direction the reconciliation needs.
        val before = controller.readPlaybackState()
        val drag = fromPhone && (scrubCadence.onPhoneSeek(clock()) || controller.isScrubbing)
        if (drag) controller.scrubTo(posMs) else controller.seekTo(posMs)
        beginSeek(before.posMs, clampedSeekTarget(posMs, before.durationMs))
    }
    override fun onSkip(castId: String, deltaMs: Long) {
        if (!current(castId)) return
        val before = controller.readPlaybackState()
        controller.seekBy(deltaMs)
        beginSeek(before.posMs, clampedSeekTarget(before.posMs + deltaMs, before.durationMs))
    }
    override fun onSetVolume(castId: String, level: Float) { if (current(castId)) controller.setVolume(level) }
    // The three verbs whose only evidence is the picture itself: nothing echoes a
    // rotation or a delay back, so a frame dropped here is indistinguishable from
    // one the socket never delivered unless the drop says so.
    override fun onSetRotation(castId: String, degrees: Int) {
        if (!current(castId)) return dropStale("setRotation", castId)
        controller.setVideoRotationDegrees(degrees)
    }
    override fun onSetAutoRotation(castId: String) {
        if (!current(castId)) return dropStale("setAutoRotation", castId)
        controller.setAutoVideoRotation()
    }
    override fun onSetAudioDelay(castId: String, delayMs: Int) {
        if (!current(castId)) return dropStale("setAudioDelay", castId)
        controller.setAudioDelay(delayMs)
    }

    /**
     * The phone's pick. Every outcome is answered with a listing: one that changed
     * nothing is answered now (forced), and an applied one by the listing its
     * `onTracksChanged` publishes — or, should Media3 publish none, by a forced one
     * after [AUDIO_TRACK_ANSWER_MS], so the phone's pending row never waits on silence.
     */
    override fun onSetAudioTrack(castId: String, index: Int) {
        if (!current(castId)) return dropStale("setAudioTrack", castId)
        if (controller.selectAudioTrack(index, via = "phone") != AudioTrackPick.APPLY) {
            emitAudioTracks(castId, forced = true)
            return
        }
        owedAudioTrack = index
        owedAudioAnswerJob?.cancel()
        owedAudioAnswerJob = scope.launch {
            delay(AUDIO_TRACK_ANSWER_MS)
            owedAudioAnswerJob = null
            if (owedAudioTrack == null || !current(castId)) return@launch
            owedAudioTrack = null
            FlickLog.i("cast", "audioTrack answer reason=unconfirmed castIdFp=${FlickLog.fp(castId)}")
            AudioTrackJournal.record("unconfirmed", "phone", latestAudioTracks.getOrNull(index))
            emitAudioTracks(castId, forced = true)
        }
    }

    /** The TV remote's pick; it reaches the phone as the listing the switch publishes. */
    fun onSelectAudioTrack(index: Int) {
        if (castId == null || stage !is MediaStage.Active) return
        controller.selectAudioTrack(index, via = "remote")
    }

    /** A listing for THIS cast's media, from the player — see `PlayerController.reconcileAudioTracks`. */
    private fun onAudioTracks(mediaId: String, tracks: List<AudioTrackInfo>) {
        val id = castId ?: return
        if (mediaId != mediaIdFor(id, generation)) return
        latestAudioTracks = tracks
        val owed = owedAudioTrack
        if (owed != null && tracks.getOrNull(owed)?.selected == true) clearOwedAudioAnswer()
        if (stage is MediaStage.Active) emitAudioTracks(id, forced = false)
    }

    private fun emitAudioTracks(castId: String, forced: Boolean) {
        if (stage !is MediaStage.Active) return
        val tracks = if (forced) controller.audioTrackListing().ifEmpty { latestAudioTracks } else latestAudioTracks
        if (tracks.isEmpty()) return
        audioTracksEmit?.invoke(castId, tracks, forced)
    }

    private fun clearOwedAudioAnswer() {
        owedAudioTrack = null
        owedAudioAnswerJob?.cancel()
        owedAudioAnswerJob = null
    }

    override fun onCancelLoad(castId: String): Boolean {
        if (!current(castId)) return false
        closeSummary(castId, "cancelled")
        IncidentJournal.record("cast_end", "cast" to journalId(castId), "reason" to "cancelled")
        invalidateToNone()
        return true
    }
    override fun onStop(castId: String): Boolean {
        if (!current(castId)) return false
        closeSummary(castId, "stopped")
        IncidentJournal.record("cast_end", "cast" to journalId(castId), "reason" to "stopped")
        lastStoppedCastId = castId
        retainedResult = ControlCastResult.Stopped(castId)
        invalidateToNone(clearRetained = false)
        return true
    }

    /**
     * Called by control ownership before it can allow queued work to survive a close.
     *
     * A cast that was on screen when the socket died is owed the sentence, so this ends
     * at a rendered diagnosis rather than at "Ready for a flick". Nothing is sent: the
     * socket that would have carried a terminal frame is the thing that just closed.
     *
     * The sentence WAITS, and that wait is the whole of what makes it true. The sender
     * answers a lost link with a bounded automatic re-cast (`ControlRecoveryPolicy`, two
     * attempts inside a decaying window) whenever its own media path says the TV is still
     * pulling bytes, so the seconds after a drop are exactly when a card reading "nothing
     * here resumes on its own — start it again from your phone" is most likely to be
     * contradicted by the film restarting under it. A re-cast that lands inside
     * [CONTROL_LOSS_ANNOUNCE_DELAY_MS] takes the stage off None and this never speaks;
     * one that does not is a link nobody rescued, which is what the card claims.
     *
     * A stage that is ALREADY [MediaStage.Error] is left standing. It holds no player, no
     * probe job and no ownership — it is a rendered sentence, not a live session — and
     * tearing it down replaced the one explanation the room ever got, mid-read.
     *
     * [ControlLossReason.announces] is what keeps an owner's own Forget from being
     * dressed as a network fault.
     *
     * A film that is already PLAYING is not torn down here at all when the socket merely
     * dropped: it is held for its phone first (see [holdForPhone]), and only a hold that
     * runs out reaches the teardown and the sentence above.
     */
    override fun onControlLost(generation: Long, reason: ControlLossReason, keyId: String?) {
        if (generation == returnedLease) {
            FlickLog.i("cast", "orphan phone lost again reason=${reason.wire}")
            forgetReturnedPhone()
        }
        if (!gate.shouldInvalidateForControlLoss(generation) && stageLeaseGeneration() != generation) return
        if (stage is MediaStage.Error) return
        // Already held: the loss that orphaned it is the only one its lease can have.
        if (orphan != null) return
        val id = castId
        val url = castUrl
        if (id != null && url != null && CastReattachPolicy.entersGrace(reason, stage is MediaStage.Active, lifecycleStarted())) {
            holdForPhone(OrphanedCast(keyId, id, url, clock() + CastReattachPolicy.ORPHAN_GRACE_MS))
            return
        }
        val explains = reason.announces && id != null && stage !is MediaStage.None
        if (!explains) {
            id?.let {
                closeSummary(it, "control_lost")
                IncidentJournal.record("cast_end", "cast" to journalId(it), "reason" to "control_lost", "lost" to reason)
            }
            // A forgotten phone is owed no memory of what it was watching.
            invalidateToNone(clearRetained = true, keepPoint = reason != ControlLossReason.FORGOTTEN)
            return
        }
        announceControlLoss(id!!)
    }

    /**
     * The film plays on and the session keeps its player, lease generation and retained
     * `loadReady`; only the socket is gone. Nothing is sent and nothing is drawn but the
     * small notice — the phone is expected back inside the grace, and if it is not,
     * the grace ends exactly where a dropped socket always ended.
     */
    private fun holdForPhone(held: OrphanedCast) {
        clearOrphan()
        scrubCadence.reset()
        heardAtLossMs = controller.readPlaybackState().posMs
        FlickLog.w(
            "cast",
            "controlLost reason=dropped held graceMs=${CastReattachPolicy.ORPHAN_GRACE_MS} " +
                "keyIdFp=${held.keyId?.let(FlickLog::fp) ?: "none"} castIdFp=${FlickLog.fp(held.castId)}",
        )
        IncidentJournal.record("cast_orphaned", "cast" to journalId(held.castId))
        awaitPhone(held)
    }

    /**
     * Holds [held] until its deadline, and ends the hold there unless it was re-adopted
     * or [CastReattachPolicy.holdExtensionMs] carries it on.
     *
     * The look one recheck ahead of the deadline acts on nothing: it is there so the
     * look at the deadline has an earlier one to be read against.
     */
    private fun awaitPhone(held: OrphanedCast) {
        orphanJob?.cancel()
        orphan = held
        reconnecting = true
        reconnectingKeyId = held.keyId
        orphanJob = scope.launch {
            var waiting = held
            val holdMs = (waiting.deadlineElapsedMs - clock()).coerceAtLeast(0L)
            var waitMs = holdMs.coerceAtMost(CastReattachPolicy.PLAYING_RECHECK_MS)
            delay(holdMs - waitMs)
            var playingAtLastLook = controller.readPlaybackState().phase == PlaybackPhase.Playing
            while (true) {
                delay(waitMs)
                if (orphan !== waiting || castId != waiting.castId) return@launch
                val phase = controller.readPlaybackState().phase
                waitMs = CastReattachPolicy.holdExtensionMs(phase, playingAtLastLook, returnedLease != null) ?: break
                playingAtLastLook = phase == PlaybackPhase.Playing
                waiting = waiting.copy(deadlineElapsedMs = clock() + waitMs)
                orphan = waiting
            }
            FlickLog.w("cast", "orphan expired castIdFp=${FlickLog.fp(waiting.castId)}")
            announceControlLoss(waiting.castId)
        }
    }

    private fun clearOrphan() {
        val job = orphanJob
        orphanJob = null
        orphan = null
        reconnecting = false
        reconnectingKeyId = null
        job?.cancel()
        forgetReturnedPhone()
    }

    /** Today's dropped-socket teardown: the film stops, and the sentence follows unless rescued. */
    private fun announceControlLoss(id: String) {
        val beforeReady = TerminalPhase.beforeReady(stage)
        val lease = controlLeaseGeneration
        closeSummary(id, "control_lost")
        rememberStop()
        invalidate(clearRetained = true)
        controller.stop()
        title = null
        seekTargetMs = 0L
        stage = MediaStage.None
        FlickLog.w("cast", "controlLost reason=dropped beforeReady=$beforeReady castIdFp=${FlickLog.fp(id)}")
        IncidentJournal.record("cast_end", "cast" to journalId(id), "reason" to "control_lost", "before_ready" to beforeReady)
        controlLossAnnounceJob = scope.launch {
            delay(CONTROL_LOSS_ANNOUNCE_DELAY_MS)
            // Anything at all having happened in the meantime — a re-cast, a Back, a new
            // phone — owns the screen, and none of them wants this sentence over it.
            if (stage !is MediaStage.None) return@launch
            FlickLog.w("cast", "controlLost announced castIdFp=${FlickLog.fp(id)}")
            stage = MediaStage.Error(
                castId = id,
                code = CastFailureCode.CONTROL_DISCONNECTED,
                controlLeaseGeneration = lease,
                beforeReady = beforeReady,
            )
        }
    }

    /** Lifecycle/LAN teardown is terminal: never revive this URL on ON_START. */
    fun onBackground() {
        val teardown = forceLocalTeardown()
        teardown.castId?.let { terminal?.invoke(it, CastFailureCode.TV_BACKGROUNDED, false, null, teardown.beforeReady) }
    }

    /**
     * Unconditional local authority for lifecycle, LAN loss and endpoint rebind.
     *
     * [leftAs] is the answer kept for the cast when this TV left it on purpose. The
     * phone may be mid-outage and never hear the terminal, and it goes on reattaching
     * for minutes: a load for the same cast that then found nothing retained would be
     * taken as a new one, and bring Flick back over whatever the viewer left it for.
     * A teardown the network forced keeps nothing, so that the same load restarts the
     * film once this TV can be reached again.
     *
     * A cast that had already failed is left on purpose just the same: it has no live
     * id by then, and its retained failure is the only thing still naming it. Only a
     * failure the reattach would have restarted is replaced; any other is already the
     * truer answer.
     */
    fun forceLocalTeardown(leftAs: CastFailureCode? = null): LocalTeardown {
        val result = LocalTeardown(castId, TerminalPhase.beforeReady(stage))
        val failed = retainedResult as? ControlCastResult.Failed
        result.castId?.let {
            closeSummary(it, "local_teardown")
            IncidentJournal.record("cast_end", "cast" to journalId(it), "reason" to "local_teardown")
        }
        invalidateToNone(clearRetained = true)
        if (leftAs != null) {
            retainedResult = when {
                result.castId != null ->
                    ControlCastResult.Failed(result.castId, leftAs, retryable = false, beforeReady = result.beforeReady)
                failed != null && CastReattachPolicy.curedByLink(failed) ->
                    ControlCastResult.Failed(failed.castId, leftAs, retryable = false, beforeReady = failed.beforeReady)
                else -> failed
            }
        }
        return result
    }

    /**
     * The address this TV was reachable on went away, said on this screen too.
     *
     * Raised only by the LAN reconcile, and only after [forceLocalTeardown] has already
     * taken the cast down — the stage it publishes is a rendered diagnosis over a
     * session that no longer exists, which is why it takes the id back as an argument
     * rather than reading one.
     */
    fun raiseNetworkChanged(castId: String, beforeReady: Boolean) {
        stage = MediaStage.Error(
            castId = castId,
            code = CastFailureCode.NO_COMPATIBLE_LAN,
            controlLeaseGeneration = null,
            beforeReady = beforeReady,
        )
    }

    private fun current(id: String) = id == castId

    /** A command for a cast this session no longer owns, said out loud. */
    private fun dropStale(command: String, id: String) {
        FlickLog.i("cast", "command drop cmd=$command reason=not_current castIdFp=${FlickLog.fp(id)}")
    }

    private fun invalidate(clearRetained: Boolean) {
        directLink.releaseCast()
        gate.forceInvalidate()
        pendingSeek = null
        scrubCadence.reset()
        probeJob?.cancel(); probeJob = null
        // Cancelled before [onControlLost] arms its own, so a second drop cannot leave
        // two waiting sentences, and so a fresh cast or a Back silences the pending one.
        controlLossAnnounceJob?.cancel(); controlLossAnnounceJob = null
        startupDeadlineJob?.cancel(); startupDeadlineJob = null
        clearOrphan()
        controller.clearStartupListener()
        clearStartupState()
        latestAudioTracks = emptyList()
        clearOwedAudioAnswer()
        castUrl = null
        controlLeaseGeneration = null
        castFilm = null
        heardAtLossMs = null
        if (clearRetained) retainedResult = null
    }

    private fun clearStartupState() {
        startupRetries = 0
        startupDeadlineElapsedMs = 0L
        startupDeadlineExtended = false
        startupUrl = null
        preparedSubtitle = null
        startupPositionMs = 0L
    }

    /**
     * Keeps where the film on screen stopped, for the cast that picks it back up — see
     * [ResumePointPolicy]. Called by every teardown of a film that had started, while
     * the player still holds the position: a stopped player reports zero, which is
     * ignored here rather than read as a film at its first frame.
     */
    private fun rememberStop() {
        val film = castFilm ?: return
        if (stage !is MediaStage.Active) return
        val stoppedMs = controller.readPlaybackState().posMs
        if (stoppedMs <= 0L) return
        resumePoints.onStopped(film, heardMs = heardAtLossMs ?: stoppedMs, positionMs = stoppedMs)
    }

    private fun invalidateToNone(clearRetained: Boolean = true, keepPoint: Boolean = true) {
        if (keepPoint) rememberStop()
        invalidate(clearRetained)
        controller.stop()
        title = null
        seekTargetMs = 0L
        stage = MediaStage.None
    }

    /**
     * The ~10 Hz confirmed-position feed, and the only thing that ends a seek.
     *
     * With nothing outstanding the target simply IS the confirmed clock, which is
     * what keeps the scrub bar's ghost and its connecting line off screen while
     * playback is healthy. While a seek is outstanding the target is the viewer's
     * and is held until [SeekReconciler] can see the TV report it — a tick is a
     * sample, not an acknowledgement.
     */
    fun syncTick(position: Long) {
        if (stage !is MediaStage.Active) {
            // The feed ticks across every stage. A seek left pending through a
            // teardown would still be claiming a sync over the next film.
            pendingSeek = null
            return
        }
        val held = pendingSeek ?: run {
            lastScrubTickMs = NO_SCRUB_TICK
            seekTargetMs = position
            return
        }
        if (controller.isScrubbing) {
            // A drag's frames are keyframes short of its target, and none of them is the
            // landing: the seek's clocks start from the exact landing once the drag ends.
            lastScrubTickMs = clock()
            return
        }
        val pending = if (lastScrubTickMs == NO_SCRUB_TICK) held else {
            held.copy(issuedAtElapsedMs = lastScrubTickMs).also {
                pendingSeek = it
                lastScrubTickMs = NO_SCRUB_TICK
            }
        }
        when (SeekReconciler.phaseOf(pending, position, clock())) {
            SeekPhase.InFlight -> Unit
            SeekPhase.Settling -> seekTargetMs = position
            SeekPhase.Landed -> {
                pendingSeek = null
                seekTargetMs = position
            }
        }
    }

    private fun beginSeek(originMs: Long, targetMs: Long) {
        seekTargetMs = targetMs
        lastScrubTickMs = NO_SCRUB_TICK
        pendingSeek = PendingSeek(
            targetMs = targetMs,
            originMs = originMs,
            issuedAtElapsedMs = clock(),
        )
    }

    /** Kept only for compatibility with the polling surface; errors arrive immediately above. */
    fun onFatalPlaybackError() = Unit
    fun retry() = Unit
    /** Local Back has the same terminal outcome as a matching control stop. */
    fun backToStandby(): ControlCastResult.Stopped? {
        val id = castId ?: run { invalidateToNone(); return null }
        return if (onStop(id)) retainedResult as? ControlCastResult.Stopped else null
    }

    private fun resultCastId(result: ControlCastResult) = when (result) {
        is ControlCastResult.Accepted -> result.castId
        is ControlCastResult.Ready -> result.castId
        is ControlCastResult.Failed -> result.castId
        is ControlCastResult.Stopped -> result.castId
    }

    private fun mediaIdFor(castId: String, generation: Long) = "flick:$castId:$generation"

    /** A reload that falls back to a full load is the same cast, and keeps its summary. */
    private fun openSummary(castId: String) {
        if (summaryCastId == castId) return
        summaryCastId = castId
        summaryAcceptedMs = clock()
        summaryFirstFrameMs = NO_FIRST_FRAME
        summaryStartups = 0
        summaryEarlier = CastStats.NONE
    }

    /** Writes [castId]'s `cast_summary` if it is still open: at most once per cast, whichever end comes first. */
    private fun closeSummary(castId: String, outcome: String, vararg extra: Pair<String, Any?>) {
        if (summaryCastId != castId) return
        summaryCastId = null
        runCatching {
            val stats = if (summaryStartups > 0) summaryEarlier + controller.castStats() else CastStats.NONE
            val fields = ArrayList<Pair<String, Any?>>(18)
            fields += "cast" to journalId(castId)
            fields += "outcome" to outcome
            if (summaryFirstFrameMs != NO_FIRST_FRAME) fields += "ttff_ms" to summaryFirstFrameMs - summaryAcceptedMs
            fields += CastStatsTokens.fields(stats)
            fields += "startups" to summaryStartups
            fields += extra
            castSummary(fields)
        }
    }

    /** The cast's log fingerprint, spelled so the journal's token grammar accepts it. */
    private fun journalId(castId: String) = "c" + FlickLog.fp(castId)

    private fun stageLeaseGeneration(): Long? = when (val value = stage) {
        is MediaStage.Checking -> value.controlLeaseGeneration
        is MediaStage.Preparing -> value.controlLeaseGeneration
        is MediaStage.Active -> value.controlLeaseGeneration
        is MediaStage.Error -> value.controlLeaseGeneration
        MediaStage.None -> null
    }

    private companion object {
        const val STARTUP_DEADLINE_MS = 18_000L
        /**
         * How long an applied phone pick waits for the listing that confirms it before
         * the TV answers with a forced one. Well inside the phone's own 4 s timeout, and
         * well past an in-place audio swap, which publishes its tracks in a few frames.
         */
        const val AUDIO_TRACK_ANSWER_MS = 1_500L
        const val NO_SCRUB_TICK = -1L
        const val NO_FIRST_FRAME = -1L

        /**
         * Waits before each pre-flight after a cast-start link repair, on top of the
         * repair's own settle; a second check catches a link slower to come back.
         */
        val PREFLIGHT_RECHECK_DELAYS_MS = longArrayOf(0L, 1_500L)

        /**
         * How long a dropped control socket is given to be rescued before this TV says
         * so. Long enough for the sender's automatic re-cast — a dial, a handshake, a
         * pre-flight probe and a load — and far short of the 30–45 s its own ping
         * watchdog needs, so a phone that really is gone is never held behind it.
         */
        const val CONTROL_LOSS_ANNOUNCE_DELAY_MS = 6_000L
    }
}

data class LocalTeardown(val castId: String?, val beforeReady: Boolean)

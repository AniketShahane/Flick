package com.flick.sender.update

import com.flick.sender.library.LibraryLink
import com.flick.sender.net.ControlClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.flick.sender.util.UpdateResults

/** What the update panel shows. [carried] null means this build carries no TV build: show nothing. */
data class TvUpdateState(
    val carried: CarriedTvManifest?,
    val tv: TvBuildStatus?,
    val phase: TvUpdatePhase,
    /** Whether "Update TV" may be offered right now. */
    val canUpdate: Boolean = false,
    /** A newer build is carried but a cast is live, queued, starting or being reattached. */
    val castBlocked: Boolean = false,
) {
    val hidden: Boolean get() = carried == null

    /** §9: while an update is being sent or its outcome awaited, this phone starts no cast. */
    val holdsCasts: Boolean get() = when (phase) {
        TvUpdatePhase.Offering, is TvUpdatePhase.Sending, TvUpdatePhase.Installing, TvUpdatePhase.ConfirmOnTv -> true
        else -> false
    }
}

sealed interface TvUpdatePhase {
    data object Hidden : TvUpdatePhase
    data object NotConnected : TvUpdatePhase
    data object Checking : TvUpdatePhase
    data object UpToDate : TvUpdatePhase
    data object Available : TvUpdatePhase

    /** The TV has no `/update` route (HTTP 404): it must be updated once by TV setup or from a computer. */
    data object TvTooOld : TvUpdatePhase

    /** The offer is out; the TV is deciding, which may include coming to the front. */
    data object Offering : TvUpdatePhase
    data class Sending(val sent: Long, val total: Long) : TvUpdatePhase
    data object Installing : TvUpdatePhase
    data object ConfirmOnTv : TvUpdatePhase
    data class Restarting(val offered: Int) : TvUpdatePhase

    /**
     * The install ended as a success does (§7) and control v2 was seen dropping, but it has not
     * come back: Android does not start Flick TV again without "Display over other apps" (§8).
     * Whether the install took is unknown until the next authentication reads the build and
     * settles [offered].
     */
    data class ReopenOnTv(val offered: Int) : TvUpdatePhase
    data class Done(val build: TvBuildStatus) : TvUpdatePhase
    data class Refused(val reason: UpdateRefusal) : TvUpdatePhase
    data class Failed(val problem: TvUpdateProblem) : TvUpdatePhase
}

/** Every way an update can fail, each with one fixed message. */
enum class TvUpdateProblem {
    HASH, PARSE, PACKAGE, SIGNATURE, VERSION, STORAGE, TIMEOUT, CANCELLED, INSTALL,

    /** The TV does not know this phone's pairing. */
    DENIED,

    /** The socket failed or broke the protocol. */
    LOST,

    /** This phone could not read its own carried build. */
    ASSET,

    /** The TV came back after the install still on an older build. */
    NOT_INSTALLED,

    /** The TV closed the socket after `updInstalling`: Android never installed (§7). */
    UNFINISHED;

    companion object {
        fun of(failure: UpdateFailure): TvUpdateProblem = when (failure) {
            UpdateFailure.HASH -> HASH
            UpdateFailure.PARSE -> PARSE
            UpdateFailure.PACKAGE -> PACKAGE
            UpdateFailure.SIGNATURE -> SIGNATURE
            UpdateFailure.VERSION -> VERSION
            UpdateFailure.STORAGE -> STORAGE
            UpdateFailure.TIMEOUT -> TIMEOUT
            UpdateFailure.CANCELLED -> CANCELLED
            UpdateFailure.INSTALL -> INSTALL
        }

        fun ofBroken(reason: String): TvUpdateProblem = when (reason) {
            "denied" -> DENIED
            "asset" -> ASSET
            "stalled" -> TIMEOUT
            else -> LOST
        }
    }
}

/** What the controller needs of the coordinator. */
internal interface TvUpdatePhone {
    /** The endpoint control v2 last verified, and only while it is authenticated. */
    fun verifiedEndpoint(): ControlClient.AuthenticatedEndpoint?

    /** The pairing key for exactly that endpoint's tvId and keyId, or null. */
    fun pairingKey(endpoint: ControlClient.AuthenticatedEndpoint): String?

    /** A cast is live, queued, starting or being reattached. */
    fun castBusy(): Boolean

    /** This phone is setting up a TV over Wireless debugging. */
    fun setupBusy(): Boolean = false
}

/**
 * The phone's rules for updating Flick TV (contract §9). Main-confined. It dials only on the
 * person's opening the panel, their tap, or a control-v2 authentication, and never offers a
 * build by itself.
 */
internal class TvUpdateController(
    private val scope: CoroutineScope,
    private val phone: TvUpdatePhone,
    private val dialer: TvUpdateDialer,
    loadCarried: suspend () -> CarriedTvBuild?,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(TvUpdateState(null, null, TvUpdatePhase.Hidden))
    val state: StateFlow<TvUpdateState> = _state.asStateFlow()

    private var carried: CarriedTvBuild? = null
    private var tv: TvBuildStatus? = null
    private var tvFor: String? = null
    private var phase: TvUpdatePhase = TvUpdatePhase.Hidden
    private var panelOpen = false

    // §2: after a 404 the phone leaves that TV's /update alone until the next authentication.
    private var tooOldTvId: String? = null

    // The versionCode offered before the TV restarted, until a status read settles it.
    private var awaitingOffered: Int? = null
    private var job: Job? = null

    // §7: settles Restarting when control v2 never dropped, or never came back.
    private var restartTimer: Job? = null

    // Control v2 dropped once the TV was installing: only then is "open Flick on your TV" the
    // likely fix. A link that never dropped yet has no endpoint is plain NotConnected.
    private var controlDroppedSinceInstall = false
    private var cancelWatchdog: Job? = null

    // Moves on every dial, so an abandoned one can never land its answer.
    private var opToken = 0L
    private var running = false
    private var installing = false
    private var cancelAsked = false
    private var publishedSent = 0L

    // The TV's build when the update was offered, for the result lines that follow it.
    private var offeredFrom = -1

    init {
        scope.launch {
            val build = loadCarried() ?: return@launch
            carried = build
            phase = idlePhase()
            if (panelOpen) probe() else publish()
        }
    }

    fun panelOpened() {
        panelOpen = true
        probe()
    }

    fun panelClosed() {
        panelOpen = false
    }

    /** Every change of control v2's connection; [authenticated] is a CONNECTED with a verified endpoint. */
    fun onControl(authenticated: Boolean) {
        if (carried == null) return
        if (authenticated) {
            tooOldTvId = null
            val endpoint = phone.verifiedEndpoint()
            if (endpoint != null && endpoint.tvId != tvFor) {
                tv = null
                tvFor = null
            }
            if (awaitingOffered != null || panelOpen) {
                probe()
                return
            }
            if (phase.isIdle()) phase = idlePhase()
        } else {
            if (running && !installing) {
                opToken++
                running = false
                job?.cancel()
                job = null
            }
            if (!installing && phase.isIdle()) {
                phase = TvUpdatePhase.NotConnected
                tv = null
                tvFor = null
            }
            if (phase.afterInstalling()) controlDroppedSinceInstall = true
            if (phase is TvUpdatePhase.Restarting) armRestartTimer()
        }
        publish()
    }

    /** A cast started, queued, ended or began reattaching, or TV setup began or ended. */
    fun onCastActivity() = publish()

    /** §9: no cast may start while this is true. */
    fun holdsCasts(): Boolean = installing || _state.value.holdsCasts

    /** "Update TV". */
    fun updateTv() {
        val build = carried ?: return
        if (!computeCanUpdate()) return
        val endpoint = phone.verifiedEndpoint() ?: return
        val key = phone.pairingKey(endpoint) ?: return
        val target = LibraryLink.Target(endpoint.tvId, endpoint.keyId, key, endpoint.peerIp, endpoint.host, endpoint.port)
        val token = ++opToken
        running = true
        installing = true
        cancelAsked = false
        publishedSent = 0L
        offeredFrom = tv?.versionCode ?: -1
        awaitingOffered = null
        controlDroppedSinceInstall = false
        restartTimer?.cancel()
        restartTimer = null
        phase = TvUpdatePhase.Offering
        publish()
        log("update offered versionCode=${build.manifest.versionCode}")
        job = scope.launch {
            val outcome = settle { dialer.install(target, build, { cancelAsked }, ::onInstallEvent) }
            if (opToken != token) return@launch
            running = false
            installing = false
            job = null
            cancelWatchdog?.cancel()
            cancelWatchdog = null
            onInstallOutcome(endpoint, build, outcome)
        }
    }

    /**
     * Cancel, only while bytes are still going: after the last one the phone may send nothing
     * (§6). The session sends `updCancel` (or hangs up before the answer) at its next chance;
     * a session blocked in a send gets [CANCEL_GRACE_MS] and is then abandoned.
     */
    fun cancel() {
        if (!installing || !phase.cancellable() || cancelAsked) return
        cancelAsked = true
        val token = opToken
        cancelWatchdog = scope.launch {
            delay(CANCEL_GRACE_MS)
            if (opToken != token || !installing || !phase.cancellable()) return@launch
            log("update cancel abandoned the session")
            opToken++
            running = false
            installing = false
            job?.cancel()
            job = null
            cancelWatchdog = null
            phase = TvUpdatePhase.Failed(TvUpdateProblem.CANCELLED)
            recordResult(STEP_SEND, UpdateResults.FAIL, "cancel_abandoned", carried?.manifest?.versionCode ?: -1)
            publish()
        }
    }

    private fun TvUpdatePhase.cancellable() = this is TvUpdatePhase.Sending || this == TvUpdatePhase.Offering

    private fun TvUpdatePhase.afterInstalling() =
        this == TvUpdatePhase.Installing || this == TvUpdatePhase.ConfirmOnTv || this is TvUpdatePhase.Restarting

    /**
     * Every session ends in an outcome. A CancellationException that is not this job's own
     * (a dead socket's) and any other escape both read as a lost socket; when the job itself
     * was cancelled, the caller's token check drops the answer.
     */
    private suspend fun settle(dial: suspend () -> UpdateOutcome): UpdateOutcome = try {
        dial()
    } catch (_: CancellationException) {
        UpdateOutcome.Broken("lost")
    } catch (e: Exception) {
        UpdateOutcome.Broken(e.javaClass.simpleName)
    }

    private fun onInstallEvent(event: InstallEvent) {
        when (event) {
            is InstallEvent.Status -> {
                tv = event.tv
                publish()
            }
            is InstallEvent.Accepted -> {
                phase = TvUpdatePhase.Sending(0L, event.total)
                publish()
            }
            is InstallEvent.Sent -> {
                // Whole percents only: a frame's worth of progress is not worth a recomposition.
                val step = (event.total / 100L).coerceAtLeast(1L)
                if (event.bytes == event.total || event.bytes - publishedSent >= step) {
                    publishedSent = event.bytes
                    phase = TvUpdatePhase.Sending(event.bytes, event.total)
                    publish()
                }
            }
            InstallEvent.Installing -> {
                phase = TvUpdatePhase.Installing
                publish()
            }
            InstallEvent.Confirm -> {
                phase = TvUpdatePhase.ConfirmOnTv
                publish()
            }
        }
    }

    private fun onInstallOutcome(endpoint: ControlClient.AuthenticatedEndpoint, build: CarriedTvBuild, outcome: UpdateOutcome) {
        val cause = when (outcome) {
            UpdateOutcome.Restarting -> UpdateResults.NONE
            UpdateOutcome.Unfinished -> "unfinished"
            is UpdateOutcome.Refused -> "refused_" + outcome.reason.name.lowercase()
            is UpdateOutcome.Failed -> TvUpdateProblem.of(outcome.reason).name.lowercase()
            UpdateOutcome.Cancelled -> "cancelled"
            UpdateOutcome.Unsupported -> "unsupported"
            is UpdateOutcome.Broken -> TvUpdateProblem.ofBroken(outcome.reason).name.lowercase()
            is UpdateOutcome.Status -> "lost"
        }
        phase = when (outcome) {
            UpdateOutcome.Restarting -> {
                awaitingOffered = build.manifest.versionCode
                armRestartTimer()
                TvUpdatePhase.Restarting(build.manifest.versionCode)
            }
            UpdateOutcome.Unfinished -> TvUpdatePhase.Failed(TvUpdateProblem.UNFINISHED)
            is UpdateOutcome.Refused -> TvUpdatePhase.Refused(outcome.reason)
            is UpdateOutcome.Failed -> TvUpdatePhase.Failed(TvUpdateProblem.of(outcome.reason))
            UpdateOutcome.Cancelled -> TvUpdatePhase.Failed(TvUpdateProblem.CANCELLED)
            UpdateOutcome.Unsupported -> {
                tooOldTvId = endpoint.tvId
                TvUpdatePhase.TvTooOld
            }
            is UpdateOutcome.Broken -> TvUpdatePhase.Failed(TvUpdateProblem.ofBroken(outcome.reason))
            is UpdateOutcome.Status -> TvUpdatePhase.Failed(TvUpdateProblem.LOST)
        }
        recordResult(
            STEP_SEND,
            if (outcome == UpdateOutcome.Restarting) UpdateResults.OK else UpdateResults.FAIL,
            cause,
            build.manifest.versionCode,
        )
        if (tv != null) tvFor = endpoint.tvId
        publish()
    }

    private fun probe() {
        if (carried == null || running) return
        val endpoint = phone.verifiedEndpoint()
        if (endpoint == null) {
            if (phase.isIdle()) phase = TvUpdatePhase.NotConnected
            publish()
            return
        }
        if (endpoint.tvId == tooOldTvId) {
            phase = TvUpdatePhase.TvTooOld
            publish()
            return
        }
        val key = phone.pairingKey(endpoint)
        if (key == null) {
            if (phase.isIdle()) phase = TvUpdatePhase.NotConnected
            publish()
            return
        }
        val target = LibraryLink.Target(endpoint.tvId, endpoint.keyId, key, endpoint.peerIp, endpoint.host, endpoint.port)
        val token = ++opToken
        running = true
        phase = awaitingOffered?.let(TvUpdatePhase::Restarting) ?: TvUpdatePhase.Checking
        publish()
        job = scope.launch {
            val outcome = settle { dialer.status(target) }
            if (opToken != token) return@launch
            running = false
            job = null
            onStatusOutcome(endpoint, outcome)
        }
    }

    /**
     * §7: the new build is confirmed at the next control-v2 authentication, or after
     * [RESTART_CONFIRM_MS] if that never comes. Re-armed whenever Restarting is left with
     * nothing pending, so the phase always has a timer or a dial that ends it.
     */
    private fun armRestartTimer() {
        if (restartTimer?.isActive == true) return
        restartTimer = scope.launch {
            delay(RESTART_CONFIRM_MS)
            restartTimer = null
            if (awaitingOffered == null || running || phase !is TvUpdatePhase.Restarting) return@launch
            val endpoint = phone.verifiedEndpoint()
            if (endpoint != null && endpoint.tvId != tooOldTvId && phone.pairingKey(endpoint) != null) {
                probe()
            } else {
                // Control is not back: the next authentication settles it (awaitingOffered stays).
                val offered = awaitingOffered ?: return@launch
                phase = if (controlDroppedSinceInstall) TvUpdatePhase.ReopenOnTv(offered) else TvUpdatePhase.NotConnected
                tv = null
                tvFor = null
                publish()
            }
        }
    }

    private fun onStatusOutcome(endpoint: ControlClient.AuthenticatedEndpoint, outcome: UpdateOutcome) {
        when (outcome) {
            is UpdateOutcome.Status -> {
                tv = outcome.tv
                tvFor = endpoint.tvId
                val offered = awaitingOffered
                awaitingOffered = null
                restartTimer?.cancel()
                restartTimer = null
                phase = when {
                    offered == null -> idlePhase()
                    outcome.tv.versionCode >= offered -> TvUpdatePhase.Done(outcome.tv)
                    else -> TvUpdatePhase.Failed(TvUpdateProblem.NOT_INSTALLED)
                }
                if (offered != null) {
                    log("update confirmed offered=$offered running=${outcome.tv.versionCode}")
                    recordResult(
                        STEP_CONFIRM,
                        if (outcome.tv.versionCode >= offered) UpdateResults.OK else UpdateResults.FAIL,
                        if (outcome.tv.versionCode >= offered) UpdateResults.NONE else "not_installed",
                        offered,
                        "running_code" to outcome.tv.versionCode,
                    )
                }
            }
            UpdateOutcome.Unsupported -> {
                tooOldTvId = endpoint.tvId
                phase = TvUpdatePhase.TvTooOld
            }
            is UpdateOutcome.Broken -> phase = TvUpdatePhase.Failed(TvUpdateProblem.ofBroken(outcome.reason))
            else -> phase = TvUpdatePhase.Failed(TvUpdateProblem.LOST)
        }
        publish()
    }

    private fun recordResult(step: String, result: String, cause: String, toCode: Int, vararg extra: Pair<String, Any?>) {
        UpdateResults.record(UpdateResults.TV_PUSH, step, result, offeredFrom.toLong(), toCode.toLong(), cause, *extra)
    }

    companion object {
        const val STEP_SEND = "send"
        const val STEP_CONFIRM = "confirm"

        /** §7: how long Restarting waits for control v2 to drop and return before it reads the status itself. */
        const val RESTART_CONFIRM_MS = 180_000L

        /** The session's own cancel waits [UpdateExchange.CANCEL_MS] for the TV's answer. */
        const val CANCEL_GRACE_MS = UpdateExchange.CANCEL_MS + 2_000L
    }

    private fun idlePhase(): TvUpdatePhase {
        val build = carried ?: return TvUpdatePhase.Hidden
        val endpoint = phone.verifiedEndpoint() ?: return TvUpdatePhase.NotConnected
        if (endpoint.tvId == tooOldTvId) return TvUpdatePhase.TvTooOld
        val running = tv ?: return TvUpdatePhase.Checking
        return if (build.manifest.versionCode > running.versionCode) TvUpdatePhase.Available else TvUpdatePhase.UpToDate
    }

    /** Phases that only describe what is known, with nothing running and nothing awaited. */
    private fun TvUpdatePhase.isIdle(): Boolean = when (this) {
        TvUpdatePhase.NotConnected, TvUpdatePhase.Checking, TvUpdatePhase.UpToDate,
        TvUpdatePhase.Available, TvUpdatePhase.TvTooOld -> true
        else -> false
    }

    private fun newerCarried(): Boolean {
        val build = carried ?: return false
        val running = tv ?: return false
        return build.manifest.versionCode > running.versionCode
    }

    private fun computeCanUpdate(): Boolean {
        if (running || !newerCarried()) return false
        val offerable = when (phase) {
            TvUpdatePhase.Available, is TvUpdatePhase.Refused, is TvUpdatePhase.Failed, is TvUpdatePhase.Done -> true
            else -> false
        }
        if (!offerable) return false
        val endpoint = phone.verifiedEndpoint() ?: return false
        if (endpoint.tvId == tooOldTvId || endpoint.tvId != tvFor) return false
        return !phone.castBusy() && !phone.setupBusy()
    }

    private fun publish() {
        val build = carried
        _state.value = if (build == null) {
            TvUpdateState(null, null, TvUpdatePhase.Hidden)
        } else {
            TvUpdateState(
                carried = build.manifest,
                tv = tv,
                phase = phase,
                canUpdate = computeCanUpdate(),
                castBlocked = newerCarried() && phone.castBusy(),
            )
        }
    }
}

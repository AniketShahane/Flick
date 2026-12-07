package com.flick.sender.update

import com.flick.sender.library.LibraryLink
import com.flick.sender.net.ControlClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
}

sealed interface TvUpdatePhase {
    data object Hidden : TvUpdatePhase
    data object NotConnected : TvUpdatePhase
    data object Checking : TvUpdatePhase
    data object UpToDate : TvUpdatePhase
    data object Available : TvUpdatePhase

    /** The TV has no `/update` route (HTTP 404): it must be updated once from a computer. */
    data object TvTooOld : TvUpdatePhase

    /** The offer is out; the TV is deciding, which may include coming to the front. */
    data object Offering : TvUpdatePhase
    data class Sending(val sent: Long, val total: Long) : TvUpdatePhase
    data object Installing : TvUpdatePhase
    data object ConfirmOnTv : TvUpdatePhase
    data class Restarting(val offered: Int) : TvUpdatePhase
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
    NOT_INSTALLED;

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

    // Moves on every dial, so an abandoned one can never land its answer.
    private var opToken = 0L
    private var running = false
    private var installing = false
    private var cancelAsked = false
    private var publishedSent = 0L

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
        }
        publish()
    }

    /** A cast started, queued, ended or began reattaching. */
    fun onCastActivity() = publish()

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
        phase = TvUpdatePhase.Offering
        publish()
        log("update offered versionCode=${build.manifest.versionCode}")
        job = scope.launch {
            val outcome = try {
                dialer.install(target, build, { cancelAsked }, ::onInstallEvent)
            } finally {
                if (opToken == token) {
                    running = false
                    installing = false
                }
            }
            if (opToken == token) onInstallOutcome(endpoint, build, outcome)
        }
    }

    /** Cancel, only while bytes are still going: after the last one the phone may send nothing (§6). */
    fun cancel() {
        if (installing && (phase is TvUpdatePhase.Sending || phase == TvUpdatePhase.Offering)) cancelAsked = true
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
        phase = when (outcome) {
            UpdateOutcome.Restarting -> {
                awaitingOffered = build.manifest.versionCode
                TvUpdatePhase.Restarting(build.manifest.versionCode)
            }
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
            val outcome = try {
                dialer.status(target)
            } finally {
                if (opToken == token) running = false
            }
            if (opToken == token) onStatusOutcome(endpoint, outcome)
        }
    }

    private fun onStatusOutcome(endpoint: ControlClient.AuthenticatedEndpoint, outcome: UpdateOutcome) {
        when (outcome) {
            is UpdateOutcome.Status -> {
                tv = outcome.tv
                tvFor = endpoint.tvId
                val offered = awaitingOffered
                awaitingOffered = null
                phase = when {
                    offered == null -> idlePhase()
                    outcome.tv.versionCode >= offered -> TvUpdatePhase.Done(outcome.tv)
                    else -> TvUpdatePhase.Failed(TvUpdateProblem.NOT_INSTALLED)
                }
                if (offered != null) log("update confirmed offered=$offered running=${outcome.tv.versionCode}")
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
        return !phone.castBusy()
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

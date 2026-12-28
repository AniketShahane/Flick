package com.flick.sender.selfupdate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.flick.sender.util.UpdateResults

sealed interface SelfUpdatePhase {
    /** Nothing checked yet in this process. */
    data object Idle : SelfUpdatePhase
    data object Checking : SelfUpdatePhase
    data object UpToDate : SelfUpdatePhase

    /** A newer build is published; it downloads on the next unmetered check, or on "Download". */
    data object Available : SelfUpdatePhase

    /** The newest build is signed with another key than this installed copy, so it is never downloaded. */
    data object SignedDifferently : SelfUpdatePhase
    data class Downloading(val percent: Int) : SelfUpdatePhase
    data object Ready : SelfUpdatePhase
    data object Installing : SelfUpdatePhase

    /** Android asked the person to confirm. */
    data object Confirm : SelfUpdatePhase
    data class Failed(val problem: SelfUpdateProblem) : SelfUpdatePhase
}

data class SelfUpdateState(
    val installed: Long,
    /** The newest published build seen in this process, or the one downloaded earlier. */
    val latest: Long? = null,
    val phase: SelfUpdatePhase = SelfUpdatePhase.Idle,
    val autoInstall: Boolean = true,
    /** Android's "Install unknown apps" for Flick. */
    val installAllowed: Boolean = false,
    /** A cast, TV update or TV setup is running, so nothing installs. */
    val busy: Boolean = false,
    /** The TV is linked to or dialing this phone, so nothing downloads or installs by itself. */
    val tvInUse: Boolean = false,
    val canUpdateNow: Boolean = false,
    /** The size of the available build while a "Download" tap is offered, else null. */
    val downloadSize: Long? = null,
)

sealed interface ManifestFetch {
    data class Found(val manifest: ReleaseManifest) : ManifestFetch
    data object NotPublished : ManifestFetch
    data object Malformed : ManifestFetch
    data object Unreachable : ManifestFetch
}

/** What the controller needs of the device. Suspending calls do their own blocking work off the main thread. */
internal interface SelfUpdateBackend {
    val runningVersionCode: Long

    suspend fun fetchManifest(): ManifestFetch

    /** Streams the build to private storage, replacing any other download; null on success. */
    suspend fun download(manifest: ReleaseManifest, onProgress: (bytes: Long) -> Unit): SelfUpdateProblem?

    /** Whether the file for [manifest] is still on disk with the right size. */
    suspend fun hasDownload(manifest: ReleaseManifest): Boolean

    /** phone-updates.md §5 against the file on disk; null passes. */
    suspend fun verify(manifest: ReleaseManifest): SelfUpdateProblem?

    /** This installed copy's signing certificate digests; empty when Android would not say. */
    suspend fun installedSigners(): Set<String>

    /** Abandons every PackageInstaller session of this app still open; returns their ids. */
    suspend fun abandonStale(): Set<Int>

    /** Copies the downloaded file into a new PackageInstaller session; throws when nothing was staged. */
    suspend fun stage(manifest: ReleaseManifest): Int

    /** Throws (session abandoned) when Android did not take the commit. */
    fun commit(sessionId: Int, versionCode: Long)

    fun abandon(sessionId: Int)

    /** Deletes every downloaded file but [keep]'s; with nothing kept, also withdraws the confirmation notice. */
    suspend fun discard(keep: ReleaseManifest? = null)

    fun unmetered(): Boolean

    fun installAllowed(): Boolean

    /** "An update is ready": a tap opens Flick's update settings. False when it could not be shown. */
    fun postReadyNotice(): Boolean
}

internal interface SelfUpdateStore {
    var autoInstall: Boolean

    /** The build whose file was downloaded and verified, until it is installed or dropped. */
    var pending: ReleaseManifest?

    /** The last build that failed verification for good, so automatic checks leave it alone. */
    var rejected: RejectedBuild?

    /** The build the "update is ready" notice was last shown for. */
    var readyNoticeFor: Long?
}

/** What the controller needs of the rest of the phone. */
internal interface SelfUpdatePhone {
    /** A cast is live, queued, starting or reattaching, or a TV update or TV setup is running. */
    fun busy(): Boolean

    /** The TV holds control or the library link, or a dial or silent resume to it is running. */
    fun tvInUse(): Boolean

    /** MainActivity is started. */
    fun foreground(): Boolean
}

/** Android's answer to a commit, from the install-status receiver. */
sealed interface SelfInstallEvent {
    val sessionId: Int

    data class Confirming(override val sessionId: Int) : SelfInstallEvent
    data class Failed(override val sessionId: Int) : SelfInstallEvent
}

/**
 * The phone updating itself from GitHub Releases (docs/design/phone-updates.md). Main-confined.
 * One operation (check, download, install) runs at a time.
 */
internal class SelfUpdateController(
    private val scope: CoroutineScope,
    private val backend: SelfUpdateBackend,
    private val store: SelfUpdateStore,
    private val phone: SelfUpdatePhone,
    private val clock: () -> Long,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(SelfUpdateState(installed = backend.runningVersionCode))
    val state: StateFlow<SelfUpdateState> = _state.asStateFlow()

    private var phase: SelfUpdatePhase = SelfUpdatePhase.Idle
    private var latest: ReleaseManifest? = null
    private var lastPanelCheckAtMs: Long? = null
    private var job: Job? = null
    private var running = false
    private var opToken = 0L
    private var committedSession: Int? = null
    private var installWatchdog: Job? = null
    private val abandonedSessions = HashSet<Int>()
    private var installAllowed = false
    private var signedDifferentlyLogged = false

    private val restored: Job = scope.launch { restore() }

    val inForeground: Boolean get() = phone.foreground()

    /** §6: a newer running build drops what an older one downloaded. */
    private suspend fun restore() {
        installAllowed = backend.installAllowed()
        store.rejected?.takeIf { it.versionCode <= backend.runningVersionCode }?.let { store.rejected = null }
        val pending = store.pending
        when {
            pending == null -> backend.discard()
            pending.versionCode <= backend.runningVersionCode -> {
                log("installed versionCode=${backend.runningVersionCode} cleared=${pending.versionCode}")
                // The build that ran before this one is not kept, only the one it fetched. A
                // running build newer than that came from somewhere else.
                UpdateResults.record(
                    UpdateResults.PHONE_SELF,
                    STEP_INSTALL,
                    if (pending.versionCode == backend.runningVersionCode) UpdateResults.OK else RESULT_SUPERSEDED,
                    fromCode = -1L,
                    toCode = pending.versionCode,
                    cause = UpdateResults.NONE,
                    "running_code" to backend.runningVersionCode,
                )
                store.pending = null
                backend.discard()
            }
            backend.hasDownload(pending) -> {
                backend.discard(keep = pending)
                latest = pending
                phase = SelfUpdatePhase.Ready
            }
            else -> {
                store.pending = null
                backend.discard()
            }
        }
        publish()
    }

    /** The Settings section came on screen or Flick resumed under it. */
    fun panelShown() {
        installAllowed = backend.installAllowed()
        val now = clock()
        // A committed install is Android's until it answers; a check would offer it again.
        val installing = phase == SelfUpdatePhase.Installing
        if (!running && !installing && SelfUpdatePolicy.panelCheckDue(lastPanelCheckAtMs, now)) {
            lastPanelCheckAtMs = now
            check(SelfUpdateTrigger.PANEL)
        } else {
            publish()
        }
    }

    fun checkNow() {
        check(SelfUpdateTrigger.MANUAL) ?: publish()
    }

    /** "Download (size)": the person accepts the download on whatever network is up. */
    fun downloadNow() {
        val manifest = offeredDownload() ?: return
        launchOp {
            if (!download(manifest)) return@launchOp
            phase = SelfUpdatePhase.Ready
            publish()
            maybeAutoInstall(manifest)
        }
    }

    /** While true the phone starts no cast: the process may be replaced at any moment. */
    fun holdsCasts(): Boolean = phase == SelfUpdatePhase.Installing

    /** The periodic job. Returns once this run's work ends; the caller's cancellation stops a check or download, never an install. */
    suspend fun runScheduled() {
        val run = job?.takeIf { running } ?: check(SelfUpdateTrigger.SCHEDULED) ?: return
        try {
            run.join()
        } catch (e: CancellationException) {
            if (phase == SelfUpdatePhase.Checking || phase is SelfUpdatePhase.Downloading) {
                run.cancel()
                phase = latest?.takeIf { store.pending == it }?.let { SelfUpdatePhase.Ready } ?: SelfUpdatePhase.Idle
                publish()
            }
            throw e
        }
    }

    fun updateNow() {
        if (!computeCanUpdateNow()) return
        val manifest = store.pending ?: return
        launchOp { install(manifest, auto = false) }
    }

    fun setAutoInstall(on: Boolean) {
        if (store.autoInstall == on) return
        store.autoInstall = on
        publish()
    }

    /** Cast, TV update, TV setup or TV link state may have changed. */
    fun refresh() = publish()

    /** Flick came back in front, perhaps from Android's "Install unknown apps" page. */
    fun onForeground() {
        installAllowed = backend.installAllowed()
        publish()
    }

    /**
     * Whether an answer for [sessionId] may still reach the person. Abandoning a session can
     * still bring its own answer in after the watchdog gave up or a newer one was committed.
     */
    fun accepts(sessionId: Int): Boolean {
        if (sessionId in abandonedSessions) return false
        return committedSession == null || sessionId < 0 || sessionId == committedSession
    }

    fun onInstallEvent(event: SelfInstallEvent) {
        if (!accepts(event.sessionId)) return
        installWatchdog?.cancel()
        installWatchdog = null
        phase = when (event) {
            is SelfInstallEvent.Confirming -> SelfUpdatePhase.Confirm
            is SelfInstallEvent.Failed -> {
                committedSession = null
                recordResult(STEP_INSTALL, UpdateResults.FAIL, SelfUpdateProblem.INSTALL.name.lowercase(), "android_refused" to true)
                SelfUpdatePhase.Failed(SelfUpdateProblem.INSTALL)
            }
        }
        log("install event=${event.javaClass.simpleName} session=${event.sessionId}")
        publish()
    }

    private fun check(trigger: SelfUpdateTrigger): Job? {
        // A committed install is Android's until it answers; a check would stage it again.
        if (running || phase == SelfUpdatePhase.Installing) return null
        return launchOp {
            restored.join()
            phase = SelfUpdatePhase.Checking
            publish()
            when (val fetched = backend.fetchManifest()) {
                is ManifestFetch.Found -> onManifest(fetched.manifest, trigger)
                ManifestFetch.NotPublished -> fail(SelfUpdateProblem.NOT_PUBLISHED)
                ManifestFetch.Malformed -> fail(SelfUpdateProblem.MANIFEST)
                ManifestFetch.Unreachable -> fail(SelfUpdateProblem.NETWORK)
            }
        }
    }

    /** [running] covers the whole operation, so the state published as it ends offers what it left. */
    private fun launchOp(body: suspend () -> Unit): Job {
        val token = ++opToken
        running = true
        val run = scope.launch {
            try {
                body()
            } catch (e: CancellationException) {
                // A call Ktor cancelled can surface here while nobody cancelled this operation.
                if (!isActive) throw e
                log("operation ended by a cancelled call")
                fail(interruptedProblem())
            } finally {
                if (opToken == token) {
                    running = false
                    publish()
                }
            }
        }
        job = run
        return run
    }

    private suspend fun onManifest(manifest: ReleaseManifest, trigger: SelfUpdateTrigger) {
        log("check trigger=${trigger.name.lowercase()} latest=${manifest.versionCode} installed=${backend.runningVersionCode}")
        if (manifest.versionCode <= backend.runningVersionCode) {
            latest = manifest
            if (store.pending != null) {
                store.pending = null
                backend.discard()
            }
            phase = SelfUpdatePhase.UpToDate
            recordResult(STEP_CHECK, UpdateResults.NONE, "up_to_date", "trigger" to trigger.name.lowercase())
            publish()
            return
        }
        latest = manifest
        if (SelfUpdateVerification.signedDifferently(manifest.signer, backend.installedSigners())) {
            if (!signedDifferentlyLogged) {
                signedDifferentlyLogged = true
                log("signed differently latest=${manifest.versionCode}")
                recordResult(STEP_CHECK, UpdateResults.FAIL, "signed_differently", "trigger" to trigger.name.lowercase())
            }
            if (store.pending != null) {
                store.pending = null
                backend.discard()
            }
            phase = SelfUpdatePhase.SignedDifferently
            publish()
            return
        }
        val pending = store.pending
        if (pending != manifest || !backend.hasDownload(manifest)) {
            if (pending != null) store.pending = null
            val rejected = store.rejected
            if (SelfUpdatePolicy.skipsRejected(trigger, rejected, manifest)) {
                log("skipped rejected versionCode=${manifest.versionCode}")
                recordResult(STEP_CHECK, UpdateResults.FAIL, "rejected_before", "trigger" to trigger.name.lowercase())
                backend.discard()
                phase = SelfUpdatePhase.Failed(rejected!!.problem)
                publish()
                return
            }
            if (!SelfUpdatePolicy.mayDownload(trigger, backend.unmetered(), autoBusy())) {
                backend.discard()
                phase = SelfUpdatePhase.Available
                recordResult(STEP_CHECK, RESULT_AVAILABLE, "metered_or_busy", "trigger" to trigger.name.lowercase())
                publish()
                return
            }
            if (!download(manifest)) return
        }
        phase = SelfUpdatePhase.Ready
        publish()
        maybeAutoInstall(manifest)
    }

    private suspend fun download(manifest: ReleaseManifest): Boolean {
        phase = SelfUpdatePhase.Downloading(0)
        publish()
        log("download versionCode=${manifest.versionCode} size=${manifest.size}")
        val problem = backend.download(manifest) { bytes ->
            val percent = (bytes * 100 / manifest.size).toInt().coerceIn(0, 100)
            if ((phase as? SelfUpdatePhase.Downloading)?.percent != percent) {
                phase = SelfUpdatePhase.Downloading(percent)
                publish()
            }
        }
        if (problem != null) {
            backend.discard()
            fail(problem)
            return false
        }
        // Checked now, so "Ready to install" is never shown for a build Android would refuse.
        backend.verify(manifest)?.let { failed ->
            reject(manifest, failed)
            return false
        }
        store.pending = manifest
        recordResult(STEP_DOWNLOAD, UpdateResults.OK, UpdateResults.NONE, "size_mb" to manifest.size / 1_000_000L)
        if (store.rejected?.let { it.versionCode == manifest.versionCode && it.sha256 == manifest.sha256 } == true) {
            store.rejected = null
        }
        return true
    }

    private suspend fun reject(manifest: ReleaseManifest, problem: SelfUpdateProblem) {
        log("verify failed problem=${problem.name.lowercase()}")
        store.pending = null
        if (SelfUpdatePolicy.rejects(problem)) store.rejected = RejectedBuild(manifest.versionCode, manifest.sha256, problem)
        backend.discard()
        fail(problem)
    }

    private suspend fun maybeAutoInstall(manifest: ReleaseManifest) {
        val hold = autoHold()
        if (hold != null) {
            log("auto install held reason=${hold.name.lowercase()}")
            if (SelfUpdatePolicy.readyNoticeDue(hold, phone.foreground(), store.readyNoticeFor, manifest.versionCode) &&
                backend.postReadyNotice()
            ) {
                store.readyNoticeFor = manifest.versionCode
                log("ready notice versionCode=${manifest.versionCode}")
            }
            return
        }
        install(manifest, auto = true)
    }

    private fun autoHold(): AutoInstallHold? {
        installAllowed = backend.installAllowed()
        return SelfUpdatePolicy.autoInstallHold(
            autoInstall = store.autoInstall,
            installAllowed = installAllowed,
            busy = autoBusy(),
            foreground = phone.foreground(),
        )
    }

    private fun autoBusy(): Boolean = phone.busy() || phone.tvInUse()

    private suspend fun install(manifest: ReleaseManifest, auto: Boolean) {
        phase = SelfUpdatePhase.Installing
        publish()
        val problem = backend.verify(manifest)
        if (problem != null) {
            reject(manifest, problem)
            return
        }
        committedSession = null
        abandonedSessions += backend.abandonStale()
        val sessionId = try {
            backend.stage(manifest)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("stage failed error=${e.javaClass.simpleName}")
            fail(SelfUpdateProblem.INSTALL)
            return
        }
        val stillMay = if (auto) autoHold() == null else SelfUpdatePolicy.manualInstallAllowed(phone.busy())
        if (!stillMay) {
            log("install abandoned before commit auto=$auto")
            recordResult(STEP_INSTALL, UpdateResults.NONE, "held", "auto" to auto)
            abandonedSessions += sessionId
            backend.abandon(sessionId)
            phase = SelfUpdatePhase.Ready
            publish()
            return
        }
        try {
            backend.commit(sessionId, manifest.versionCode)
        } catch (e: Exception) {
            abandonedSessions += sessionId
            log("commit failed error=${e.javaClass.simpleName}")
            fail(SelfUpdateProblem.INSTALL)
            return
        }
        committedSession = sessionId
        log("install committed versionCode=${manifest.versionCode} auto=$auto")
        // Not the finish: a successful install replaces this process, and the next one
        // records it from restore().
        recordResult(STEP_INSTALL, RESULT_COMMITTED, UpdateResults.NONE, "auto" to auto)
        watchInstall(sessionId)
    }

    /**
     * Android normally answers a commit within seconds, or stops this process. One it never
     * answers would hold casts and block checks for good, so after [INSTALL_WATCHDOG_MS] the
     * session is abandoned and its late answers are ignored like any abandoned session's.
     */
    private fun watchInstall(sessionId: Int) {
        installWatchdog?.cancel()
        installWatchdog = scope.launch {
            delay(INSTALL_WATCHDOG_MS)
            if (committedSession != sessionId || phase != SelfUpdatePhase.Installing) return@launch
            log("install unanswered session=$sessionId")
            abandonedSessions += sessionId
            committedSession = null
            backend.abandon(sessionId)
            fail(SelfUpdateProblem.INSTALL)
        }
    }

    private fun fail(problem: SelfUpdateProblem) {
        val step = when (phase) {
            is SelfUpdatePhase.Downloading -> STEP_DOWNLOAD
            SelfUpdatePhase.Installing, SelfUpdatePhase.Ready, SelfUpdatePhase.Confirm -> STEP_INSTALL
            else -> STEP_CHECK
        }
        recordResult(step, UpdateResults.FAIL, problem.name.lowercase())
        phase = SelfUpdatePhase.Failed(problem)
        log("failed problem=${problem.name.lowercase()}")
        publish()
    }

    private fun interruptedProblem(): SelfUpdateProblem = when (phase) {
        is SelfUpdatePhase.Downloading -> SelfUpdateProblem.DOWNLOAD
        SelfUpdatePhase.Installing -> SelfUpdateProblem.INSTALL
        else -> SelfUpdateProblem.NETWORK
    }

    private fun offeredDownload(): ReleaseManifest? {
        if (running || phase != SelfUpdatePhase.Available) return null
        return latest?.takeIf { it.versionCode > backend.runningVersionCode }
    }

    private fun computeCanUpdateNow(): Boolean {
        if (running || store.pending == null) return false
        val offerable = when (phase) {
            SelfUpdatePhase.Ready, SelfUpdatePhase.Confirm, is SelfUpdatePhase.Failed -> true
            else -> false
        }
        return offerable && SelfUpdatePolicy.manualInstallAllowed(phone.busy())
    }

    private fun recordResult(step: String, result: String, cause: String, vararg extra: Pair<String, Any?>) {
        UpdateResults.record(
            UpdateResults.PHONE_SELF,
            step,
            result,
            fromCode = backend.runningVersionCode,
            toCode = latest?.versionCode ?: store.pending?.versionCode ?: -1L,
            cause = cause,
            *extra,
        )
    }

    companion object {
        const val INSTALL_WATCHDOG_MS = 10L * 60 * 1000
        const val STEP_CHECK = "check"
        const val STEP_DOWNLOAD = "download"
        const val STEP_INSTALL = "install"
        const val RESULT_AVAILABLE = "available"
        const val RESULT_COMMITTED = "committed"
        const val RESULT_SUPERSEDED = "superseded"
    }

    private fun publish() {
        _state.value = SelfUpdateState(
            installed = backend.runningVersionCode,
            latest = latest?.versionCode ?: store.pending?.versionCode,
            phase = phase,
            autoInstall = store.autoInstall,
            installAllowed = installAllowed,
            busy = phone.busy(),
            tvInUse = phone.tvInUse(),
            canUpdateNow = computeCanUpdateNow(),
            downloadSize = offeredDownload()?.size,
        )
    }
}

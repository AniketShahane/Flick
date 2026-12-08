package com.flick.sender.selfupdate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface SelfUpdatePhase {
    /** Nothing checked yet in this process. */
    data object Idle : SelfUpdatePhase
    data object Checking : SelfUpdatePhase
    data object UpToDate : SelfUpdatePhase

    /** A newer build is published; it downloads on the next unmetered check, or on "Check now". */
    data object Available : SelfUpdatePhase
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
    val canUpdateNow: Boolean = false,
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

    /** Copies the downloaded file into a new PackageInstaller session; throws when nothing was staged. */
    suspend fun stage(manifest: ReleaseManifest): Int

    /** Throws (session abandoned) when Android did not take the commit. */
    fun commit(sessionId: Int, versionCode: Long)

    fun abandon(sessionId: Int)

    /** Deletes every downloaded file, keeping [keep]'s if given, and withdraws the confirmation notice. */
    suspend fun discard(keep: ReleaseManifest? = null)

    fun unmetered(): Boolean

    fun installAllowed(): Boolean
}

internal interface SelfUpdateStore {
    var autoInstall: Boolean

    /** The build whose file was downloaded and hash-checked, until it is installed or dropped. */
    var pending: ReleaseManifest?
}

/** What the controller needs of the rest of the phone. */
internal interface SelfUpdatePhone {
    /** A cast is live, queued, starting or reattaching, or a TV update or TV setup is running. */
    fun busy(): Boolean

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

    private val restored: Job = scope.launch { restore() }

    val inForeground: Boolean get() = phone.foreground()

    /** §6: a newer running build drops what an older one downloaded. */
    private suspend fun restore() {
        val pending = store.pending
        when {
            pending == null -> backend.discard()
            pending.versionCode <= backend.runningVersionCode -> {
                log("installed versionCode=${backend.runningVersionCode} cleared=${pending.versionCode}")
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

    fun checkNow() = check(SelfUpdateTrigger.MANUAL)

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

    /** Cast, TV update or TV setup state may have changed. */
    fun refresh() = publish()

    fun onInstallEvent(event: SelfInstallEvent) {
        if (committedSession != null && event.sessionId >= 0 && event.sessionId != committedSession) return
        phase = when (event) {
            is SelfInstallEvent.Confirming -> SelfUpdatePhase.Confirm
            is SelfInstallEvent.Failed -> {
                committedSession = null
                SelfUpdatePhase.Failed(SelfUpdateProblem.INSTALL)
            }
        }
        log("install event=${event.javaClass.simpleName} session=${event.sessionId}")
        publish()
    }

    private fun check(trigger: SelfUpdateTrigger): Job? {
        if (running) return null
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
            publish()
            return
        }
        latest = manifest
        val pending = store.pending
        if (pending != manifest || !backend.hasDownload(manifest)) {
            if (pending != null) store.pending = null
            if (!SelfUpdatePolicy.mayDownload(trigger, backend.unmetered())) {
                backend.discard()
                phase = SelfUpdatePhase.Available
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
        store.pending = manifest
        return true
    }

    private suspend fun maybeAutoInstall(manifest: ReleaseManifest) {
        val hold = autoHold()
        if (hold != null) {
            log("auto install held reason=${hold.name.lowercase()}")
            return
        }
        install(manifest, auto = true)
    }

    private fun autoHold(): AutoInstallHold? = SelfUpdatePolicy.autoInstallHold(
        autoInstall = store.autoInstall,
        installAllowed = backend.installAllowed(),
        busy = phone.busy(),
        foreground = phone.foreground(),
    )

    private suspend fun install(manifest: ReleaseManifest, auto: Boolean) {
        phase = SelfUpdatePhase.Installing
        publish()
        val problem = backend.verify(manifest)
        if (problem != null) {
            log("verify failed problem=${problem.name.lowercase()}")
            store.pending = null
            backend.discard()
            fail(problem)
            return
        }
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
            backend.abandon(sessionId)
            phase = SelfUpdatePhase.Ready
            publish()
            return
        }
        try {
            backend.commit(sessionId, manifest.versionCode)
        } catch (e: Exception) {
            log("commit failed error=${e.javaClass.simpleName}")
            fail(SelfUpdateProblem.INSTALL)
            return
        }
        committedSession = sessionId
        log("install committed versionCode=${manifest.versionCode} auto=$auto")
    }

    private fun fail(problem: SelfUpdateProblem) {
        phase = SelfUpdatePhase.Failed(problem)
        log("failed problem=${problem.name.lowercase()}")
        publish()
    }

    private fun computeCanUpdateNow(): Boolean {
        if (running || store.pending == null) return false
        val offerable = when (phase) {
            SelfUpdatePhase.Ready, SelfUpdatePhase.Confirm, is SelfUpdatePhase.Failed -> true
            else -> false
        }
        return offerable && SelfUpdatePolicy.manualInstallAllowed(phone.busy())
    }

    private fun publish() {
        _state.value = SelfUpdateState(
            installed = backend.runningVersionCode,
            latest = latest?.versionCode ?: store.pending?.versionCode,
            phase = phase,
            autoInstall = store.autoInstall,
            installAllowed = backend.installAllowed(),
            busy = phone.busy(),
            canUpdateNow = computeCanUpdateNow(),
        )
    }
}

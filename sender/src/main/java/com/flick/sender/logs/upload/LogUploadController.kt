package com.flick.sender.logs.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** The Diagnostics sheet's Daily upload block (log-upload contract §4). */
enum class LogUploadPhase { OFF, SETTING_UP, SAVING, ON, NEEDS_SETUP }

enum class LogUploadSetupError { BAD_REPO, BAD_TOKEN, PUBLIC, TOKEN_REFUSED, NOT_VISIBLE, NETWORK, OTHER, STORAGE }

/** The last run's failure, as the sheet says it. */
enum class LogUploadFailure { TOKEN_REFUSED, REPO_NOT_FOUND, RATE_LIMITED, NETWORK, SERVER, REJECTED, BUSY, FAILED }

data class LogUploadUi(
    val phase: LogUploadPhase = LogUploadPhase.OFF,
    /** `owner/name`: the person's own screen. */
    val repo: String? = null,
    val setupError: LogUploadSetupError? = null,
    val lastUploadMs: Long? = null,
    val lastFailure: LogUploadFailure? = null,
    /** Whole days until the token expires, when GitHub said. */
    val tokenDays: Int? = null,
    val running: Boolean = false,
)

/** The periodic job (§7), behind a seam so the controller runs on the JVM. */
internal interface UploadSchedule {
    fun ensure()
    fun cancel()
}

/** What the controller needs of the app besides a run's own [UploadHost]. */
internal interface UploadAppSignals {
    fun unmetered(): Boolean
}

/**
 * Setup, Upload now, Turn off, the job's runs and the opportunistic run, one run at a time.
 * Main-confined; every file and network step runs on the IO dispatcher.
 */
internal class LogUploadController(
    private val scope: CoroutineScope,
    private val vault: TokenVault,
    private val uploader: LogUploader,
    private val api: GitHubApi,
    private val schedule: UploadSchedule,
    private val signals: UploadAppSignals,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
    private val foregroundDelayMs: Long = FOREGROUND_DELAY_MS,
    private val castEndDelayMs: Long = CAST_END_DELAY_MS,
) {
    private val _state = MutableStateFlow(LogUploadUi())
    val state: StateFlow<LogUploadUi> = _state.asStateFlow()

    private var run: Job? = null
    private var setup: Job? = null
    private var opportunistic: Job? = null
    private var opportunisticSpent = false
    /** Moved by Turn off, so a run cut short before it leaves no state behind. */
    private var generation = 0
    private val interrupted = AtomicBoolean(false)

    init {
        scope.launch {
            val configured = withContext(Dispatchers.IO) { vault.repo() != null }
            if (configured) schedule.ensure() else schedule.cancel()
            reload()
        }
    }

    fun sheetOpened() = reload()

    fun startSetup() {
        if (_state.value.phase == LogUploadPhase.SAVING) return
        _state.value = _state.value.copy(phase = LogUploadPhase.SETTING_UP, setupError = null)
    }

    fun cancelSetup() {
        setup?.cancel()
        setup = null
        reload(keepForm = false)
    }

    /** Save: accepted only once GitHub says the token sees [repoText] and it is private. */
    fun save(repoText: String, tokenText: String) {
        if (_state.value.phase == LogUploadPhase.SAVING) return
        val repo = RepoName.parse(repoText) ?: return setupFailed(LogUploadSetupError.BAD_REPO)
        val token = TokenShape.clean(tokenText) ?: return setupFailed(LogUploadSetupError.BAD_TOKEN)
        _state.value = _state.value.copy(phase = LogUploadPhase.SAVING, setupError = null)
        setup = scope.launch {
            val answer = withContext(Dispatchers.IO) { api.checkRepo(repo, token) }
            val error = when (val check = answer.outcome) {
                RepoCheck.Private -> null
                RepoCheck.Public -> LogUploadSetupError.PUBLIC
                RepoCheck.TokenRefused -> LogUploadSetupError.TOKEN_REFUSED
                RepoCheck.NotVisible -> LogUploadSetupError.NOT_VISIBLE
                RepoCheck.Unreachable -> LogUploadSetupError.NETWORK
                is RepoCheck.Other -> LogUploadSetupError.OTHER.also { log("setup status=${check.status}") }
            }
            log("setup status=${answer.status} accepted=${error == null}")
            if (error != null) return@launch setupFailed(error)
            val stored = withContext(Dispatchers.IO) {
                vault.save(token, repo) && uploader.states.write(
                    uploader.states.read().copy(stopped = null, tokenExpiry = answer.expiry ?: TokenExpiry.Unknown),
                )
            }
            if (!stored) return@launch setupFailed(LogUploadSetupError.STORAGE)
            schedule.ensure()
            reload(keepForm = false)
            start(force = true)
        }
    }

    fun uploadNow() = start(force = true)

    fun turnOff() {
        generation++
        opportunistic?.cancel()
        schedule.cancel()
        val running = run
        val saving = setup
        scope.launch {
            // A run still inside a file step would otherwise write its state after the delete.
            running?.cancelAndJoin()
            saving?.cancelAndJoin()
            withContext(Dispatchers.IO) {
                vault.clear()
                uploader.outbox.clear()
                uploader.states.delete()
            }
            log("turned off")
            _state.value = LogUploadUi()
        }
    }

    /** A cast is starting: a run in progress gives way at once. */
    fun onCastStarting() {
        opportunistic?.cancel()
        interrupt()
    }

    /** Ends the run in progress, if any; it commits nothing it had not already committed. */
    fun interrupt() {
        interrupted.set(true)
        run?.cancel()
    }

    fun onForeground() = maybeOpportunistic(foregroundDelayMs)

    fun onCastEnded() = maybeOpportunistic(castEndDelayMs)

    /** The periodic job's run. True asks Android to retry with backoff. */
    suspend fun runScheduled(): Boolean {
        run?.let { if (it.isActive) it.join() }
        val outcome = runNow(force = false)
        return outcome == null || outcome.result == UploadResult.BUSY
    }

    private fun maybeOpportunistic(delayMs: Long) {
        if (opportunisticSpent || opportunistic?.isActive == true) return
        opportunistic = scope.launch {
            val state = withContext(Dispatchers.IO) { if (vault.repo() == null) null else uploader.states.read() } ?: return@launch
            if (clock() - state.lastSuccessMs <= OPPORTUNISTIC_AFTER_MS) return@launch
            delay(delayMs)
            if (!signals.unmetered() || run?.isActive == true) return@launch
            opportunisticSpent = true
            runNow(force = false)
        }
    }

    private fun start(force: Boolean) {
        if (run?.isActive == true) return
        scope.launch { runNow(force) }
    }

    /** Null when another run was already going or this one was cancelled. */
    private suspend fun runNow(force: Boolean): UploadRun? {
        if (run?.isActive == true) return null
        val started = generation
        interrupted.set(false)
        var outcome: UploadRun? = null
        val job = scope.launch {
            _state.value = _state.value.copy(running = true)
            try {
                outcome = uploader.run(force) { interrupted.get() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("run failed ${e.javaClass.simpleName}")
            }
        }
        run = job
        job.join()
        if (run === job) run = null
        // A cast that cut the run short still gets its journal line.
        if (outcome == null && job.isCancelled && started == generation) scope.launch { runCatching { uploader.recordBusy() } }
        _state.value = _state.value.copy(running = false)
        reload()
        return outcome
    }

    private fun setupFailed(error: LogUploadSetupError) {
        _state.value = _state.value.copy(phase = LogUploadPhase.SETTING_UP, setupError = error)
    }

    /** [keepForm] leaves an open setup form alone. */
    private fun reload(keepForm: Boolean = true) {
        scope.launch {
            val (repo, hasToken, state) = withContext(Dispatchers.IO) {
                Triple(vault.repo(), vault.token() != null, uploader.states.read())
            }
            val current = _state.value
            if (keepForm && (current.phase == LogUploadPhase.SAVING || current.phase == LogUploadPhase.SETTING_UP)) return@launch
            _state.value = ui(repo, hasToken, state, clock(), current.running)
        }
    }

    companion object {
        const val OPPORTUNISTIC_AFTER_MS = 30L * 60 * 60 * 1000
        const val FOREGROUND_DELAY_MS = 15_000L
        /** After the TV-copy refresh 60 s after a cast ends, so the batch carries the film's lines. */
        const val CAST_END_DELAY_MS = 90_000L
        const val SHOW_EXPIRY_DAYS = 21

        fun ui(repo: RepoName?, hasToken: Boolean, state: UploadState, nowMs: Long, running: Boolean): LogUploadUi {
            if (repo == null) return LogUploadUi(running = running)
            val phase = if (!hasToken || state.stopped != null) LogUploadPhase.NEEDS_SETUP else LogUploadPhase.ON
            val failure = when (state.lastResult) {
                UploadResult.TOKEN_REFUSED -> LogUploadFailure.TOKEN_REFUSED
                UploadResult.REPO_NOT_FOUND -> LogUploadFailure.REPO_NOT_FOUND
                UploadResult.RATE_LIMITED -> LogUploadFailure.RATE_LIMITED
                UploadResult.NETWORK -> LogUploadFailure.NETWORK
                UploadResult.SERVER, UploadResult.CONFLICT -> LogUploadFailure.SERVER
                UploadResult.REJECTED -> LogUploadFailure.REJECTED
                UploadResult.BUSY -> LogUploadFailure.BUSY
                UploadResult.FAILED -> LogUploadFailure.FAILED
                UploadResult.STOPPED -> when (state.stopped) {
                    UploadStop.REPO_NOT_FOUND -> LogUploadFailure.REPO_NOT_FOUND
                    else -> LogUploadFailure.TOKEN_REFUSED
                }
                UploadResult.OK, UploadResult.PARTIAL, UploadResult.NEEDS_SETUP, null -> null
            }
            val days = LogUploader.tokenDays(state.tokenExpiry, nowMs).takeIf {
                state.tokenExpiry is TokenExpiry.At && it <= SHOW_EXPIRY_DAYS
            }
            return LogUploadUi(
                phase = phase,
                repo = repo.toString(),
                lastUploadMs = state.lastUploadMs.takeIf { it > 0L },
                lastFailure = failure,
                tokenDays = days?.coerceAtLeast(0),
                running = running,
            )
        }
    }
}

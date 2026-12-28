package com.flick.sender.logs.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** The Diagnostics sheet's Daily upload block (log-upload contract §4). */
enum class LogUploadPhase { OFF, SETTING_UP, SAVING, ON, NEEDS_SETUP }

enum class LogUploadSetupError { BAD_REPO, BAD_TOKEN, PUBLIC, TOKEN_REFUSED, NOT_VISIBLE, NETWORK, OTHER, STORAGE }

/** The last run's failure, or why uploading stopped, as the sheet says it. */
enum class LogUploadFailure {
    TOKEN_REFUSED, REPO_NOT_FOUND, REPO_PUBLIC, NO_PERMISSION, REPO_MOVED,
    RATE_LIMITED, NETWORK, SERVER, REJECTED, BUSY, FAILED,
}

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
    /** Stopped by a refusal while a token is still stored: Try again can use it. */
    val canRetry: Boolean = false,
)

/** The periodic job (§7), behind a seam so the controller runs on the JVM. */
internal interface UploadSchedule {
    fun ensure()
    fun cancel()
}

/**
 * Setup, Upload now, Try again, Turn off, the job's runs and the opportunistic run, one run at
 * a time. Main-confined; every file and network step runs on the IO dispatcher.
 */
internal class LogUploadController(
    private val scope: CoroutineScope,
    private val vault: TokenVault,
    private val uploader: LogUploader,
    private val api: GitHubApi,
    private val schedule: UploadSchedule,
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

    /** A run asked for while another was going; the strongest ask wins. */
    private var queued: Ask? = null

    /** Moved by Turn off: anything begun before it leaves no trace after it. */
    private var generation = 0
    private var turningOff = false
    private var reloads = 0
    private val interrupted = AtomicBoolean(false)

    private data class Ask(val force: Boolean, val anyAmount: Boolean) {
        fun merge(other: Ask?) = if (other == null) this else Ask(force || other.force, anyAmount || other.anyAmount)
    }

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
        if (_state.value.phase == LogUploadPhase.SAVING || turningOff) return
        val repo = RepoName.parse(repoText) ?: return setupFailed(LogUploadSetupError.BAD_REPO)
        val token = TokenShape.clean(tokenText) ?: return setupFailed(LogUploadSetupError.BAD_TOKEN)
        _state.value = _state.value.copy(phase = LogUploadPhase.SAVING, setupError = null)
        val gen = generation
        setup = scope.launch {
            val answer = withContext(Dispatchers.IO) { api.checkRepo(repo, token) }
            val error = when (val check = answer.outcome) {
                RepoCheck.Private -> null
                RepoCheck.Public -> LogUploadSetupError.PUBLIC
                RepoCheck.TokenRefused -> LogUploadSetupError.TOKEN_REFUSED
                RepoCheck.NotVisible -> LogUploadSetupError.NOT_VISIBLE
                RepoCheck.Unreachable, RepoCheck.RateLimited -> LogUploadSetupError.NETWORK
                RepoCheck.Moved -> LogUploadSetupError.OTHER
                is RepoCheck.Other -> LogUploadSetupError.OTHER.also { log("setup status=${check.status}") }
            }
            log("setup status=${answer.status} accepted=${error == null}")
            if (error != null) return@launch setupFailed(error)
            // A run still going would write over what this stores; it gives way first.
            run?.let { running ->
                interrupt()
                running.join()
            }
            // Cancel from here on would leave a stored token behind an Off sheet.
            withContext(NonCancellable) {
                val stored = withContext(Dispatchers.IO) {
                    vault.save(token, repo) && uploader.states.update {
                        it.copy(stopped = null, tokenExpiry = answer.expiry ?: TokenExpiry.Unknown)
                    } != null
                }
                // Turn off came during the store: it deletes what was stored, and nothing may schedule.
                if (gen != generation) return@withContext
                if (!stored) {
                    setupFailed(LogUploadSetupError.STORAGE)
                    return@withContext
                }
                schedule.ensure()
                reload(keepForm = false)
                start(Ask(force = true, anyAmount = true))
            }
        }
    }

    fun uploadNow() = start(Ask(force = true, anyAmount = true))

    /** Stopped by a refusal: tries again with the stored token. */
    fun tryAgain() {
        if (turningOff) return
        val gen = generation
        scope.launch {
            withContext(Dispatchers.IO) { uploader.states.update { it.copy(stopped = null) } }
            if (gen != generation) return@launch
            reload()
            start(Ask(force = true, anyAmount = true))
        }
    }

    /**
     * Deletes the token, the repository name and the outbox. The cursors stay, so a later
     * setup sends only what is new; batches still waiting are named as deleted unsent.
     */
    fun turnOff() {
        generation++
        turningOff = true
        queued = null
        // A batch being built gives way at its next check instead of holding the sheet.
        interrupted.set(true)
        opportunistic?.cancel()
        schedule.cancel()
        val running = run
        val saving = setup
        scope.launch {
            try {
                // A run still inside a file step would otherwise write its state after the delete.
                running?.cancelAndJoin()
                saving?.cancelAndJoin()
                withContext(Dispatchers.IO) {
                    vault.clear()
                    val waiting = uploader.outbox.clear()
                    uploader.states.update {
                        UploadState(
                            lastBatchMs = it.lastBatchMs,
                            lastBatch = it.lastBatch,
                            cursors = it.cursors,
                            dropped = it.dropped + waiting,
                            droppedParts = it.droppedParts,
                        )
                    }
                }
                // Whatever ran before this point cannot have left the job scheduled.
                schedule.cancel()
                log("turned off")
            } finally {
                turningOff = false
                reloads++
                _state.value = LogUploadUi()
            }
        }
    }

    /** A cast is starting: a run in progress gives way at once. */
    fun onCastStarting() {
        opportunistic?.cancel()
        interrupt()
    }

    /** Ends the run in progress, if any; it keeps what it already delivered and commits nothing else. */
    fun interrupt() {
        interrupted.set(true)
        run?.cancel()
    }

    fun onForeground() = maybeOpportunistic(foregroundDelayMs)

    fun onCastEnded() = maybeOpportunistic(castEndDelayMs)

    /** The periodic job's run. True asks Android to retry with backoff. */
    suspend fun runScheduled(): Boolean {
        run?.let { if (it.isActive) it.join() }
        val outcome = runNow(Ask(force = false, anyAmount = false), generation)
        return outcome == null || outcome.result == UploadResult.BUSY
    }

    private fun maybeOpportunistic(delayMs: Long) {
        if (opportunisticSpent || opportunistic?.isActive == true || turningOff) return
        val gen = generation
        opportunistic = scope.launch {
            val state = withContext(Dispatchers.IO) { if (vault.repo() == null) null else uploader.states.read() } ?: return@launch
            if (clock() - state.lastSuccessMs <= OPPORTUNISTIC_AFTER_MS) return@launch
            delay(delayMs)
            if (run?.isActive == true) return@launch
            // The daily job never runs roaming; neither does this.
            if (withContext(Dispatchers.IO) { uploader.roaming() }) return@launch
            opportunisticSpent = true
            // A metered network gets the same 1 MiB a run as the daily job.
            runNow(Ask(force = false, anyAmount = false), gen)
        }
    }

    private fun start(ask: Ask) {
        if (turningOff) return
        if (run?.isActive == true) {
            queued = ask.merge(queued)
            return
        }
        val gen = generation
        scope.launch { runNow(ask, gen) }
    }

    /**
     * Null when another run was already going, Turn off came first, or this one was cancelled.
     * The run's own `finally` ends it on the sheet, whatever happens to the caller.
     */
    private suspend fun runNow(ask: Ask, gen: Int): UploadRun? {
        if (gen != generation || turningOff) return null
        if (run?.isActive == true) {
            queued = ask.merge(queued)
            return null
        }
        interrupted.set(false)
        val done = CompletableDeferred<UploadRun?>()
        // Undispatched: a cancel can never land before the try below, so the finally always runs.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val job = coroutineContext.job
            run = job
            _state.value = _state.value.copy(running = true)
            var outcome: UploadRun? = null
            var cut = false
            try {
                outcome = uploader.run(ask.force, ask.anyAmount) { interrupted.get() }
            } catch (e: CancellationException) {
                cut = true
                throw e
            } catch (e: Exception) {
                log("run failed ${e.javaClass.simpleName}")
            } finally {
                withContext(NonCancellable) {
                    if (run === job) run = null
                    if (gen == generation) ended(outcome, cut)
                    done.complete(outcome)
                }
            }
        }
        return done.await()
    }

    private suspend fun ended(outcome: UploadRun?, cut: Boolean) {
        // A cast that cut the run short still gets its journal line.
        if (outcome == null && cut) runCatching { uploader.recordBusy() }
        _state.value = _state.value.copy(running = false)
        reload()
        queued?.let { next ->
            queued = null
            if (!interrupted.get()) start(next)
        }
    }

    private fun setupFailed(error: LogUploadSetupError) {
        _state.value = _state.value.copy(phase = LogUploadPhase.SETTING_UP, setupError = error)
    }

    /** [keepForm] leaves an open setup form alone. Only the newest reload lands, and none from before a Turn off. */
    private fun reload(keepForm: Boolean = true) {
        val seq = ++reloads
        val gen = generation
        scope.launch {
            val (repo, hasToken, state) = withContext(Dispatchers.IO) {
                Triple(vault.repo(), vault.token() != null, uploader.states.read())
            }
            if (seq != reloads || gen != generation || turningOff) return@launch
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
            val failure = state.stopped?.let(::stopFailure) ?: when (state.lastResult) {
                UploadResult.TOKEN_REFUSED -> LogUploadFailure.TOKEN_REFUSED
                UploadResult.REPO_NOT_FOUND -> LogUploadFailure.REPO_NOT_FOUND
                UploadResult.REPO_PUBLIC -> LogUploadFailure.REPO_PUBLIC
                UploadResult.NO_PERMISSION -> LogUploadFailure.NO_PERMISSION
                UploadResult.REPO_MOVED -> LogUploadFailure.REPO_MOVED
                UploadResult.RATE_LIMITED -> LogUploadFailure.RATE_LIMITED
                UploadResult.NETWORK -> LogUploadFailure.NETWORK
                UploadResult.SERVER, UploadResult.CONFLICT -> LogUploadFailure.SERVER
                UploadResult.REJECTED -> LogUploadFailure.REJECTED
                UploadResult.BUSY -> LogUploadFailure.BUSY
                UploadResult.FAILED -> LogUploadFailure.FAILED
                UploadResult.OK, UploadResult.PARTIAL, UploadResult.NEEDS_SETUP, UploadResult.STOPPED, null -> null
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
                canRetry = hasToken && state.stopped != null,
            )
        }

        private fun stopFailure(stop: UploadStop): LogUploadFailure = when (stop) {
            UploadStop.TOKEN_REFUSED -> LogUploadFailure.TOKEN_REFUSED
            UploadStop.REPO_NOT_FOUND -> LogUploadFailure.REPO_NOT_FOUND
            UploadStop.REPO_PUBLIC -> LogUploadFailure.REPO_PUBLIC
            UploadStop.NO_PERMISSION -> LogUploadFailure.NO_PERMISSION
            UploadStop.REPO_MOVED -> LogUploadFailure.REPO_MOVED
        }
    }
}

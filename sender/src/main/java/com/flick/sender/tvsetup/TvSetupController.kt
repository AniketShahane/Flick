package com.flick.sender.tvsetup

import com.flick.sender.net.PairLaunch
import com.flick.sender.update.CarriedTvBuild
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.Socket

/** The two choices offered before setup starts; both default on. */
data class TvSetupOptions(val openWhenDone: Boolean = true, val turnOffWhenDone: Boolean = true)

/** What setup achieved. [flickOpened] and [wirelessDebuggingOff] are null when not asked for. */
data class TvSetupResult(
    /** False when the TV already had this exact build. */
    val installed: Boolean,
    val versionName: String,
    /** "Install unknown apps" and "Display over other apps" both read back as allowed. */
    val permissionsGranted: Boolean,
    val flickOpened: Boolean?,
    val wirelessDebuggingOff: Boolean?,
)

sealed interface TvSetupPhase {
    data object Choosing : TvSetupPhase
    data object Pairing : TvSetupPhase

    /**
     * Paired; looking for the TV's connect port. [askPort]: the search ran out and the person may
     * type it. [retry]: connecting failed, so only a typed port is tried, with the same pairing.
     */
    data class WaitingForConnectPort(val askPort: Boolean, val retry: TvSetupProblem? = null) : TvSetupPhase
    data object Connecting : TvSetupPhase
    data object Checking : TvSetupPhase
    data class Installing(val sent: Long, val total: Long) : TvSetupPhase

    /** Android refused the install: the Flick TV there is signed differently. Removing it clears its settings. */
    data object ConfirmReinstall : TvSetupPhase
    data object RemovingOld : TvSetupPhase
    data object Granting : TvSetupPhase
    data object Opening : TvSetupPhase
    data object TurningOff : TvSetupPhase
    data class Done(val result: TvSetupResult) : TvSetupPhase

    /** [wirelessDebuggingOn]: setup had connected, so Wireless debugging was left on. */
    data class Failed(val problem: TvSetupProblem, val wirelessDebuggingOn: Boolean = false) : TvSetupPhase
}

enum class TvSetupProblem {
    WRONG_CODE, PAIRING_FAILED, NOT_REACHABLE, NOT_PAIRED, TV_NEWER, NO_SPACE, INSTALL_FAILED,

    /** The person chose to keep the differently signed Flick TV. */
    SIGNED_DIFFERENTLY,

    /** The connection broke after it was made. */
    CONNECTION_LOST,
    NO_CARRIED_BUILD, UNSUPPORTED,

    /** A cast is live, queued, starting or reattaching. */
    BUSY,

    /** A TV update from this phone is running. */
    UPDATING,
    CANCELLED,

    /** Nobody answered a question or typed a port in time. */
    TIMED_OUT,
}

/** Why typed input was not accepted; nothing starts. */
enum class TvSetupInputError { CODE, ADDRESS, PORT }

data class TvSetupState(
    /** Whether the entry may be offered at all: a carried TV build and Android 10 or later. */
    val available: Boolean = false,
    /** Settings should show the setup screen rather than its own list. */
    val screenOpen: Boolean = false,
    val phase: TvSetupPhase = TvSetupPhase.Choosing,
    /** TVs showing a pairing code right now. */
    val pairingServices: List<DiscoveredAdbService> = emptyList(),
    val options: TvSetupOptions = TvSetupOptions(),
    val carriedVersionName: String? = null,
) {
    val running: Boolean get() = isRunning(phase)
}

internal fun isRunning(phase: TvSetupPhase): Boolean = when (phase) {
    TvSetupPhase.Choosing, is TvSetupPhase.Done, is TvSetupPhase.Failed -> false
    else -> true
}

/** Input rules for setup: a 6-digit code, a private IPv4 literal, a port 1..65535. */
internal object TvSetupInput {
    private val CODE = Regex("[0-9]{6}")

    fun code(value: String): String? = value.filterNot(Char::isWhitespace).takeIf(CODE::matches)

    fun host(value: String): String? = value.trim().takeIf(PairLaunch::isCanonicalIpv4)

    fun port(value: String): Int? = value.trim()
        .takeIf { it.length in 1..5 && it.all { c -> c in '0'..'9' } }
        ?.toInt()?.takeIf { it in 1..65535 }

    /**
     * After these the TV's pairing dialog has to be opened again, and it then shows a new code
     * and usually a new port, so a retry must not reuse the port typed or chosen before.
     */
    fun retryNeedsNewPairingPort(problem: TvSetupProblem): Boolean = when (problem) {
        TvSetupProblem.WRONG_CODE, TvSetupProblem.PAIRING_FAILED, TvSetupProblem.NOT_PAIRED -> true
        else -> false
    }

    /** What the setup form keeps for **Try again** after [problem]. */
    fun formAfterRetry(form: TvSetupForm, problem: TvSetupProblem): TvSetupForm =
        if (retryNeedsNewPairingPort(problem)) form.copy(port = "", chosen = null) else form
}

/** The setup form's target as typed or chosen; [chosen] is a discovered TV's instance name. */
internal data class TvSetupForm(
    val manual: Boolean = false,
    val host: String = "",
    val port: String = "",
    val chosen: String? = null,
)

/** What setup needs of the rest of the phone. */
internal interface TvSetupPhone {
    /** A cast is live, queued, starting or being reattached. */
    fun castBusy(): Boolean

    /** A TV update from this phone holds casts. */
    fun tvUpdateBusy(): Boolean

    /** [TvSetupController.holdsCasts] may have changed. */
    fun onHoldChanged() {}
}

/**
 * Installs the carried TV build on a TV over Wireless debugging. Main-confined; blocking steps
 * run on [io]. Each setup pairs a fresh identity that is dropped when the setup ends.
 */
internal class TvSetupController(
    private val scope: CoroutineScope,
    private val backend: TvSetupBackend?,
    private val discovery: AdbServiceDiscovery,
    private val phone: TvSetupPhone,
    loadCarried: suspend () -> CarriedTvBuild?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val _state = MutableStateFlow(TvSetupState())
    val state: StateFlow<TvSetupState> = _state.asStateFlow()

    private var carried: CarriedTvBuild? = null
    private var phase: TvSetupPhase = TvSetupPhase.Choosing
    private var options = TvSetupOptions()
    private var screenOpen = false
    private var screenShown = false
    private var discovering = false
    private var current: Run? = null
    private var lastRun: Run? = null
    private var tokens = 0L

    /** One setup's secrets and connection; closed when it ends however it ends. */
    private class Run(val token: Long, val options: TvSetupOptions, val startedAt: Long) {
        @Volatile var identity: AdbIdentity? = null

        /** A connection was made, so Wireless debugging stays on if the setup fails from here. */
        @Volatile var connected = false
        val manualPort = MutableStateFlow<Int?>(null)
        var reinstall: CompletableDeferred<Boolean>? = null
        var job: Job? = null
        private var ended = false
        private var socket: Socket? = null
        private var shell: AdbShell? = null

        /** Keeps [raw] closable by a cancel; a run that has ended refuses it. On the io dispatcher. */
        @Synchronized
        fun track(raw: Socket) {
            if (ended) throw IOException("setup ended")
            socket = raw
        }

        /** Takes [open] into the run; a run that has ended closes it. On the io dispatcher. */
        @Synchronized
        fun adopt(open: AdbShell) {
            if (ended) {
                closeQuietly(open)
                throw IOException("setup ended")
            }
            shell = open
            connected = true
        }

        /** Ends the run and hands back what is still open, for closing off the main thread. */
        @Synchronized
        fun end(): List<Closeable> {
            ended = true
            identity = null
            val open = listOfNotNull(shell, socket)
            shell = null
            socket = null
            return open
        }
    }

    init {
        scope.launch {
            carried = loadCarried()
            publish()
        }
        scope.launch { discovery.services.collect { publish() } }
    }

    /** Test seam: whether any setup still holds an adb identity. */
    internal val holdsIdentity: Boolean get() = (current ?: lastRun)?.identity != null

    /** No cast may start while this is true. */
    fun holdsCasts(): Boolean = current != null

    /** Asks Settings to show the setup screen; discovery waits until it is actually shown. */
    fun openScreen() {
        screenOpen = true
        publish()
    }

    /** The setup screen is on screen. */
    fun screenShown() {
        screenOpen = true
        screenShown = true
        updateDiscovery()
        publish()
    }

    /** The setup screen left, by Back or with Settings. A setup waiting for a retyped port ends with it. */
    fun screenClosed() {
        screenOpen = false
        screenShown = false
        val awaitingRetry = (phase as? TvSetupPhase.WaitingForConnectPort)?.retry != null
        if (current != null && awaitingRetry) cancel()
        if (current == null) phase = TvSetupPhase.Choosing
        updateDiscovery()
        publish()
    }

    fun setOpenWhenDone(on: Boolean) {
        if (current != null) return
        options = options.copy(openWhenDone = on)
        publish()
    }

    fun setTurnOffWhenDone(on: Boolean) {
        if (current != null) return
        options = options.copy(turnOffWhenDone = on)
        publish()
    }

    /** Pairs with a TV found on the network. */
    fun pairWith(service: DiscoveredAdbService, code: String): TvSetupInputError? {
        val validCode = TvSetupInput.code(code) ?: return TvSetupInputError.CODE
        if (service.kind != DiscoveredAdbService.Kind.PAIRING) return TvSetupInputError.ADDRESS
        val host = TvSetupInput.host(service.endpoint.host) ?: return TvSetupInputError.ADDRESS
        if (service.endpoint.port !in 1..65535) return TvSetupInputError.PORT
        begin(AdbEndpoint(host, service.endpoint.port), validCode)
        return null
    }

    /** Pairs with the address and port the TV shows under "Pair device with pairing code". */
    fun pairManually(host: String, port: String, code: String): TvSetupInputError? {
        val validHost = TvSetupInput.host(host) ?: return TvSetupInputError.ADDRESS
        val validPort = TvSetupInput.port(port) ?: return TvSetupInputError.PORT
        val validCode = TvSetupInput.code(code) ?: return TvSetupInputError.CODE
        begin(AdbEndpoint(validHost, validPort), validCode)
        return null
    }

    /** The port shown under "IP address & Port" on the TV, when the search did not find it. */
    fun enterConnectPort(port: String): TvSetupInputError? {
        val run = current ?: return null
        if (phase !is TvSetupPhase.WaitingForConnectPort) return null
        val valid = TvSetupInput.port(port) ?: return TvSetupInputError.PORT
        run.manualPort.value = valid
        return null
    }

    fun confirmReinstall() = answerReinstall(true)

    fun declineReinstall() = answerReinstall(false)

    private fun answerReinstall(yes: Boolean) {
        if (phase != TvSetupPhase.ConfirmReinstall) return
        current?.reinstall?.complete(yes)
    }

    fun cancel() {
        val run = current ?: return
        log("cancelled phase=${phaseName(phase)}")
        finish(run, TvSetupPhase.Failed(TvSetupProblem.CANCELLED))
        run.job?.cancel()
    }

    /** From a result back to the start, for "Try again". */
    fun reset() {
        if (current != null) return
        phase = TvSetupPhase.Choosing
        publish()
    }

    private fun begin(pairing: AdbEndpoint, code: String) {
        if (current != null) return
        val build = carried
        val network = backend
        val refusal = when {
            network == null -> TvSetupProblem.UNSUPPORTED
            build == null -> TvSetupProblem.NO_CARRIED_BUILD
            phone.castBusy() -> TvSetupProblem.BUSY
            phone.tvUpdateBusy() -> TvSetupProblem.UPDATING
            else -> null
        }
        if (refusal != null || network == null || build == null) {
            log("refused reason=${refusal?.name?.lowercase()}")
            phase = TvSetupPhase.Failed(refusal ?: TvSetupProblem.UNSUPPORTED)
            publish()
            return
        }
        val run = Run(++tokens, options, clock())
        current = run
        lastRun = run
        phase = TvSetupPhase.Pairing
        log("started carried=${build.manifest.versionCode}")
        publish()
        updateDiscovery()
        phone.onHoldChanged()
        run.job = scope.launch {
            val end = try {
                setup(run, network, build, pairing, code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("broken step=${phaseName(phase)} error=${e.javaClass.simpleName}")
                TvSetupPhase.Failed(TvSetupProblem.CONNECTION_LOST)
            } finally {
                close(run)
            }
            finish(run, end)
        }
    }

    /**
     * Ends [run]'s connection. Closing a TLS socket writes to the network, which Android
     * forbids on the main thread, so the close runs on [io] and survives the run's cancel.
     */
    private fun close(run: Run) {
        val open = run.end()
        if (open.isEmpty()) return
        scope.launch(io + NonCancellable) { open.forEach(::closeQuietly) }
    }

    private fun finish(run: Run, outcome: TvSetupPhase) {
        close(run)
        if (current !== run) return
        current = null
        val end = if (outcome is TvSetupPhase.Failed && run.connected) outcome.copy(wirelessDebuggingOn = true) else outcome
        phase = end
        log("ended phase=${phaseName(end)} ms=${clock() - run.startedAt}")
        publish()
        updateDiscovery()
        phone.onHoldChanged()
    }

    private suspend fun setup(
        run: Run,
        network: TvSetupBackend,
        build: CarriedTvBuild,
        pairing: AdbEndpoint,
        code: String,
    ): TvSetupPhase {
        val identity = blocking { network.newIdentity().also { run.identity = it } }
        when (val paired = blocking { network.pair(pairing, code, identity, run::track) }) {
            PairOutcome.Paired -> log("paired ms=${clock() - run.startedAt}")
            PairOutcome.WrongCode -> return TvSetupPhase.Failed(TvSetupProblem.WRONG_CODE)
            is PairOutcome.Failed -> {
                log("pair failed reason=${paired.reason}")
                return TvSetupPhase.Failed(
                    if (paired.reason == "connect") TvSetupProblem.NOT_REACHABLE else TvSetupProblem.PAIRING_FAILED,
                )
            }
        }

        moveTo(run, TvSetupPhase.WaitingForConnectPort(askPort = false))
        var target = withTimeoutOrNull(PORT_WAIT_LIMIT_MS) { awaitConnectEndpoint(run, pairing.host) }
            ?: return timedOut()

        // The pairing stays good after a failed connect, so the person retypes the port instead of pairing again.
        while (true) {
            moveTo(run, TvSetupPhase.Connecting)
            val problem = try {
                val shell = connectPatiently(run, network, target, identity)
                log("connected ms=${clock() - run.startedAt}")
                return steps(run, shell, build)
            } catch (e: ConnectFailure) {
                e.problem
            }
            run.manualPort.value = null
            moveTo(run, TvSetupPhase.WaitingForConnectPort(askPort = true, retry = problem))
            val port = withTimeoutOrNull(PORT_WAIT_LIMIT_MS) { run.manualPort.filterNotNull().first() }
                ?: return timedOut()
            log("connect port source=manual retry")
            target = AdbEndpoint(pairing.host, port)
        }
    }

    private class ConnectFailure(val problem: TvSetupProblem) : Exception()

    /**
     * Connects as [identity]. adbd answers the pairing before the framework has stored the key,
     * so a refusal right after pairing is retried a few times before it counts.
     */
    private suspend fun connectPatiently(run: Run, network: TvSetupBackend, target: AdbEndpoint, identity: AdbIdentity): AdbShell {
        var refusals = 0
        while (true) {
            try {
                return blocking { network.connect(target, identity, run::track).also(run::adopt) }
            } catch (e: AdbNotPairedException) {
                refusals++
                log("connect refused attempt=$refusals")
                if (refusals > NOT_PAIRED_RETRIES) throw ConnectFailure(TvSetupProblem.NOT_PAIRED)
                delay(NOT_PAIRED_RETRY_MS)
            } catch (e: IOException) {
                log("connect failed error=${e.javaClass.simpleName}")
                throw ConnectFailure(TvSetupProblem.NOT_REACHABLE)
            }
        }
    }

    private fun timedOut(): TvSetupPhase {
        log("timed out step=${phaseName(phase)}")
        return TvSetupPhase.Failed(TvSetupProblem.TIMED_OUT)
    }

    /** The TV's connect service on the pairing host, or the port the person types. */
    private suspend fun awaitConnectEndpoint(run: Run, host: String): AdbEndpoint = coroutineScope {
        val prompt = launch {
            delay(CONNECT_PORT_WAIT_MS)
            if (current === run && phase is TvSetupPhase.WaitingForConnectPort) {
                log("connect port not found")
                moveTo(run, TvSetupPhase.WaitingForConnectPort(askPort = true))
            }
        }
        val found = combine(discovery.services, run.manualPort) { services, manual ->
            manual?.let { AdbEndpoint(host, it) to "manual" }
                ?: services.firstOrNull { it.kind == DiscoveredAdbService.Kind.CONNECT && it.endpoint.host == host }
                    ?.let { it.endpoint to "found" }
        }.filterNotNull().first()
        prompt.cancel()
        log("connect port source=${found.second}")
        found.first
    }

    private suspend fun steps(run: Run, shell: AdbShell, build: CarriedTvBuild): TvSetupPhase {
        moveTo(run, TvSetupPhase.Checking)
        val installed = blocking { TvSetupSteps.installedVersion(shell) }
        val carriedCode = build.manifest.versionCode.toLong()
        log("installed=${installed ?: "none"} carried=$carriedCode")
        if (installed != null && installed > carriedCode) return TvSetupPhase.Failed(TvSetupProblem.TV_NEWER)

        var installedNow = false
        if (installed != carriedCode) {
            when (val result = install(run, shell, build)) {
                InstallResult.Installed -> installedNow = true
                InstallResult.SignedDifferently -> {
                    val answer = CompletableDeferred<Boolean>()
                    run.reinstall = answer
                    moveTo(run, TvSetupPhase.ConfirmReinstall)
                    val yes = withTimeoutOrNull(REINSTALL_ANSWER_LIMIT_MS) { answer.await() } ?: return timedOut()
                    run.reinstall = null
                    log("reinstall answer=${if (yes) "remove" else "keep"}")
                    if (!yes) return TvSetupPhase.Failed(TvSetupProblem.SIGNED_DIFFERENTLY)
                    moveTo(run, TvSetupPhase.RemovingOld)
                    if (!blocking { TvSetupSteps.uninstall(shell) }) {
                        log("uninstall failed")
                        return TvSetupPhase.Failed(TvSetupProblem.INSTALL_FAILED)
                    }
                    when (val again = install(run, shell, build)) {
                        InstallResult.Installed -> installedNow = true
                        InstallResult.SignedDifferently -> return TvSetupPhase.Failed(TvSetupProblem.INSTALL_FAILED)
                        else -> return failureOf(again)
                    }
                }
                else -> return failureOf(result)
            }
        }

        moveTo(run, TvSetupPhase.Granting)
        val granted = blocking { TvSetupSteps.grantPermissions(shell) }
        log("permissions granted=$granted")

        val opened = if (run.options.openWhenDone) {
            moveTo(run, TvSetupPhase.Opening)
            blocking { TvSetupSteps.openFlick(shell) }.also { log("opened=$it") }
        } else {
            null
        }

        // Last: adbd drops this connection as Wireless debugging goes off.
        val off = if (run.options.turnOffWhenDone) {
            moveTo(run, TvSetupPhase.TurningOff)
            blocking { TvSetupSteps.disableWirelessDebugging(shell) }.also { log("wireless debugging off=$it") }
        } else {
            null
        }
        return TvSetupPhase.Done(TvSetupResult(installedNow, build.manifest.versionName, granted, opened, off))
    }

    private suspend fun install(run: Run, shell: AdbShell, build: CarriedTvBuild): InstallResult {
        val total = build.manifest.size
        moveTo(run, TvSetupPhase.Installing(0L, total))
        val started = clock()
        var lastPercent = 0L
        val result = blocking {
            TvSetupSteps.install(shell, build::open, total) { sent ->
                // Whole percents only: a chunk's worth of progress is not worth a recomposition.
                val percent = if (total > 0L) sent * 100L / total else 0L
                if (percent != lastPercent) {
                    lastPercent = percent
                    scope.launch { if (current === run && phase is TvSetupPhase.Installing) moveTo(run, TvSetupPhase.Installing(sent, total)) }
                }
            }
        }
        log("install result=${installResultName(result)} bytes=$total ms=${clock() - started}")
        return result
    }

    private fun failureOf(result: InstallResult): TvSetupPhase = TvSetupPhase.Failed(
        when (result) {
            InstallResult.TvNewer -> TvSetupProblem.TV_NEWER
            InstallResult.NoSpace -> TvSetupProblem.NO_SPACE
            else -> TvSetupProblem.INSTALL_FAILED
        },
    )

    private suspend fun <T> blocking(block: () -> T): T = withContext(io) { block() }

    private fun moveTo(run: Run, next: TvSetupPhase) {
        if (current !== run) return
        phase = next
        publish()
    }

    /** Discovery runs while the screen is shown and while a setup may still need the connect port. */
    private fun updateDiscovery() {
        val want = screenShown || current != null
        if (want == discovering) return
        discovering = want
        if (want) discovery.start() else discovery.stop()
    }

    private fun publish() {
        val build = carried
        _state.value = TvSetupState(
            available = build != null && backend != null,
            screenOpen = screenOpen,
            phase = phase,
            pairingServices = discovery.services.value.filter { it.kind == DiscoveredAdbService.Kind.PAIRING },
            options = options,
            carriedVersionName = build?.manifest?.versionName,
        )
    }

    companion object {
        /** How long to look for the connect service before asking the person for its port. */
        const val CONNECT_PORT_WAIT_MS = 10_000L

        /** How long a setup, which holds casts, waits for a port to be found or typed. */
        const val PORT_WAIT_LIMIT_MS = 10 * 60_000L

        /** How long a setup, which holds casts and a connection, waits for the reinstall answer. */
        const val REINSTALL_ANSWER_LIMIT_MS = 5 * 60_000L

        const val NOT_PAIRED_RETRIES = 3
        const val NOT_PAIRED_RETRY_MS = 700L

        private fun phaseName(phase: TvSetupPhase): String = when (phase) {
            TvSetupPhase.Choosing -> "choosing"
            TvSetupPhase.Pairing -> "pairing"
            is TvSetupPhase.WaitingForConnectPort -> "waiting_port"
            TvSetupPhase.Connecting -> "connecting"
            TvSetupPhase.Checking -> "checking"
            is TvSetupPhase.Installing -> "installing"
            TvSetupPhase.ConfirmReinstall -> "confirm_reinstall"
            TvSetupPhase.RemovingOld -> "removing_old"
            TvSetupPhase.Granting -> "granting"
            TvSetupPhase.Opening -> "opening"
            TvSetupPhase.TurningOff -> "turning_off"
            is TvSetupPhase.Done -> "done"
            is TvSetupPhase.Failed -> "failed_${phase.problem.name.lowercase()}"
        }

        private fun installResultName(result: InstallResult): String = when (result) {
            InstallResult.Installed -> "installed"
            InstallResult.TvNewer -> "tv_newer"
            InstallResult.SignedDifferently -> "signed_differently"
            InstallResult.NoSpace -> "no_space"
            is InstallResult.Failed -> result.code
        }
    }
}

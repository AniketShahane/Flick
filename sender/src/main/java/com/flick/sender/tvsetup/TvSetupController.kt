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
import kotlinx.coroutines.flow.update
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
     * Paired, but setup could not find the TV's connect port itself, so the person types it.
     * [retry]: connecting failed; the port is asked for again, with the same pairing.
     */
    data class WaitingForConnectPort(val retry: TvSetupProblem? = null) : TvSetupPhase

    /** Paired; finding the TV's connect port and connecting to it. */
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
    WRONG_CODE,

    /** The TV answers, but nothing on it took the pairing: its pairing code screen is not open. */
    NO_PAIRING_CODE,

    /** Nothing at the TV's address answered at all. */
    NOT_REACHABLE, NOT_PAIRED, TV_NEWER, NO_SPACE, INSTALL_FAILED,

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
    /** TVs this phone already knows from casting, offered so their address need not be typed. */
    val knownTvs: List<KnownTv> = emptyList(),
    val options: TvSetupOptions = TvSetupOptions(),
    val carriedVersionName: String? = null,
) {
    val running: Boolean get() = isRunning(phase)
}

internal fun isRunning(phase: TvSetupPhase): Boolean = when (phase) {
    TvSetupPhase.Choosing, is TvSetupPhase.Done, is TvSetupPhase.Failed -> false
    else -> true
}

/** A TV known by name and address, from a Flick pairing or the cast device list. */
data class KnownTv(val name: String, val host: String)

/** Input rules for setup: a 6-digit code, a private IPv4 literal, a port 1..65535. */
internal object TvSetupInput {
    private val CODE = Regex("[0-9]{6}")

    fun code(value: String): String? = value.filterNot(Char::isWhitespace).takeIf(CODE::matches)

    fun host(value: String): String? = value.trim().takeIf(PairLaunch::isCanonicalIpv4)

    fun port(value: String): Int? = value.trim()
        .takeIf { it.length in 1..5 && it.all { c -> c in '0'..'9' } }
        ?.toInt()?.takeIf { it in 1..65535 }

    /**
     * What the person typed for the TV: its address, or the address and port as the TV shows
     * them (`192.168.1.20:37123`). Null when it is neither.
     */
    fun address(value: String): Pair<String, Int?>? {
        val text = value.trim()
        val colon = text.indexOf(':')
        if (colon < 0) return host(text)?.let { it to null }
        val host = host(text.substring(0, colon)) ?: return null
        val port = port(text.substring(colon + 1)) ?: return null
        return host to port
    }

    /**
     * After these the TV's pairing dialog may have been opened again, on a new port, so a
     * retry must not insist on the port typed before; the address still holds.
     */
    fun retryNeedsNewPairingPort(problem: TvSetupProblem): Boolean = when (problem) {
        TvSetupProblem.WRONG_CODE, TvSetupProblem.NO_PAIRING_CODE, TvSetupProblem.NOT_PAIRED -> true
        else -> false
    }

    /** The typed address as **Try again** keeps it after [problem]. */
    fun addressAfterRetry(typed: String, problem: TvSetupProblem): String =
        if (retryNeedsNewPairingPort(problem)) typed.substringBefore(':') else typed
}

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
    private val knownTvs: () -> List<KnownTv> = { emptyList() },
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

    /**
     * Where a wrong code last proved a pairing server to be. adbd ends a pairing after 20 failed
     * connections, and a bare probe is one, so a retry goes straight there instead of searching again.
     */
    private var pairingServer: AdbEndpoint? = null

    /** One setup's secrets and connection; closed when it ends however it ends. */
    private class Run(val token: Long, val options: TvSetupOptions, val startedAt: Long) {
        @Volatile var identity: AdbIdentity? = null

        /** A connection was made, so Wireless debugging stays on if the setup fails from here. */
        @Volatile var connected = false

        /** Set once the run is over, so its port search stops. */
        @Volatile var over = false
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
            over = true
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

    /** The setup screen left, by Back or with Settings. A setup waiting for a typed port ends with it. */
    fun screenClosed() {
        screenOpen = false
        screenShown = false
        if (current != null && phase is TvSetupPhase.WaitingForConnectPort) cancel()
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
        begin(host, service.endpoint.port, validCode)
        return null
    }

    /**
     * Pairs with the TV at [host]. [port] is the pairing port when the person typed it as the
     * TV shows it; blank, setup finds the port itself.
     */
    fun pairManually(host: String, port: String, code: String): TvSetupInputError? {
        val validHost = TvSetupInput.host(host) ?: return TvSetupInputError.ADDRESS
        val validPort = if (port.isBlank()) null else TvSetupInput.port(port) ?: return TvSetupInputError.PORT
        val validCode = TvSetupInput.code(code) ?: return TvSetupInputError.CODE
        begin(validHost, validPort, validCode)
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

    private fun begin(host: String, pairingPort: Int?, code: String) {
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
                setup(run, network, build, host, pairingPort, code)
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
        host: String,
        pairingPort: Int?,
        code: String,
    ): TvSetupPhase {
        val identity = blocking { network.newIdentity().also { run.identity = it } }
        val search = PortSearch(run, network, host)

        var pairedAt: Int? = null
        val pairingTried = HashSet<Int>()
        val triedTwice = HashSet<Int>()
        var scannedTries = 0
        // Something at the address answered an attempt, whatever the search goes on to hear.
        var reached = false
        while (pairedAt == null && scannedTries < MAX_SCANNED_TRIES) {
            val remembered = pairingServer?.takeIf { it.host == host }?.port
            val candidate = nextCandidate(pairingTried, listOfNotNull(pairingPort, remembered), DiscoveredAdbService.Kind.PAIRING, host, search) ?: break
            pairingTried += candidate.port
            if (candidate.source == SCANNED) scannedTries++
            val target = AdbEndpoint(host, candidate.port)
            when (val outcome = blocking { network.pair(target, code, identity, run::track) }) {
                PairOutcome.Paired -> {
                    pairedAt = candidate.port
                    // A pairing ends its server, wherever it was.
                    if (pairingServer?.host == host) pairingServer = null
                }
                PairOutcome.WrongCode -> {
                    pairingServer = target
                    return TvSetupPhase.Failed(TvSetupProblem.WRONG_CODE)
                }
                is PairOutcome.Failed -> {
                    log("pair failed port=${candidate.source} reason=${outcome.reason}${errorText(outcome.cause)}")
                    if (outcome.reason != REASON_CONNECT || refused(outcome.cause)) reached = true
                    // Anything but a hiccup means no pairing server is there any more: the TV's
                    // pairing screen was closed or opened again.
                    if (pairingServer == target && outcome.reason !in PASSING_FAILURES) pairingServer = null
                    // A port there was reason to believe in gets one more try after a failure that a Wi-Fi hiccup can cause.
                    if (candidate.source == GIVEN && outcome.reason in PASSING_FAILURES && triedTwice.add(candidate.port)) {
                        pairingTried -= candidate.port
                    }
                }
            }
        }
        if (pairedAt == null) {
            // Only an answer proves the TV is there; with none, nothing reached it.
            val reachable = reached || scannedTries > 0 || search.result.filterNotNull().first().answered
            log("pairing not found tried=${pairingTried.size} reachable=$reachable")
            return TvSetupPhase.Failed(if (reachable) TvSetupProblem.NO_PAIRING_CODE else TvSetupProblem.NOT_REACHABLE)
        }
        log("paired ms=${clock() - run.startedAt}")

        moveTo(run, TvSetupPhase.Connecting)
        var shell: AdbShell? = null
        var retry: TvSetupProblem? = null
        // The pairing server has closed its port; nothing else answers there now.
        val connectTried = hashSetOf(pairedAt)
        scannedTries = 0
        while (shell == null && scannedTries < MAX_SCANNED_TRIES) {
            val candidate = nextCandidate(connectTried, emptyList(), DiscoveredAdbService.Kind.CONNECT, host, search) ?: break
            connectTried += candidate.port
            if (candidate.source == SCANNED) scannedTries++
            try {
                shell = connectPatiently(run, network, AdbEndpoint(host, candidate.port), identity)
                log("connect port source=${candidate.source}")
            } catch (e: ConnectFailure) {
                // Only adbd's Wireless debugging port can turn this key down, so no other port is worth a try.
                if (e.problem == TvSetupProblem.NOT_PAIRED) {
                    retry = e.problem
                    break
                }
            }
        }

        // The pairing stays good after a failed connect, so the person types the port instead of pairing again.
        while (shell == null) {
            if (retry == null) log("connect port not found tried=${connectTried.size - 1}")
            run.manualPort.value = null
            moveTo(run, TvSetupPhase.WaitingForConnectPort(retry))
            // A port the TV announces only now is as good as a typed one.
            val candidate = withTimeoutOrNull(PORT_WAIT_LIMIT_MS) {
                combine(run.manualPort, discovery.services) { typed, services ->
                    typed?.let { Candidate(it, "manual") }
                        ?: services.firstOrNull {
                            it.kind == DiscoveredAdbService.Kind.CONNECT && it.endpoint.host == host && it.endpoint.port !in connectTried
                        }?.let { Candidate(it.endpoint.port, "found") }
                }.filterNotNull().first()
            } ?: return timedOut()
            connectTried += candidate.port
            moveTo(run, TvSetupPhase.Connecting)
            try {
                shell = connectPatiently(run, network, AdbEndpoint(host, candidate.port), identity)
                log("connect port source=${candidate.source}")
            } catch (e: ConnectFailure) {
                retry = e.problem
            }
        }
        // The install shares the TV's Wi-Fi with whatever the search still has in flight.
        search.stop()
        log("connected ms=${clock() - run.startedAt}")
        return steps(run, shell, build)
    }

    private class ConnectFailure(val problem: TvSetupProblem) : Exception()

    /** One port worth trying and where it came from, for the log. */
    private class Candidate(val port: Int, val source: String)

    /**
     * [host]'s open ports, looked for from the first time setup has no other port to try until
     * [run] is over. Wireless debugging's two ports are the TV's to choose and its mDNS records
     * do not reach every phone, so setup can find them itself. Once per setup: each search costs
     * the TV's pairing server one of its 20 failed connections.
     */
    private inner class PortSearch(private val run: Run, private val network: TvSetupBackend, private val host: String) {
        val open = MutableStateFlow<List<Int>>(emptyList())

        /** Set once the search is over. */
        val result = MutableStateFlow<PortScanResult?>(null)
        private var started = false

        @Volatile private var stopped = false

        /** Ends the search early: both ports are known. */
        fun stop() {
            stopped = true
        }

        fun start() {
            if (started) return
            started = true
            val startedAt = clock()
            scope.launch(io + NonCancellable) {
                val found = try {
                    network.openPorts(host, { stopped || run.over }) { port -> open.update { it + port } }
                } catch (e: Exception) {
                    log("scan broken${errorText(e)}")
                    PortScanResult(open.value, answered = open.value.isNotEmpty(), cancelled = true)
                }
                log("scan ended open=${found.open.size} answered=${found.answered} cut=${found.cancelled} ms=${clock() - startedAt}")
                result.value = found
            }
        }
    }

    /**
     * The next port to try for [kind] on [host]: those [given], then any discovery names, then
     * what the search finds, in that order. Waits while the search may still find one; null
     * once it is over and every port has been tried.
     */
    private suspend fun nextCandidate(
        tried: Set<Int>,
        given: List<Int>,
        kind: DiscoveredAdbService.Kind,
        host: String,
        search: PortSearch,
    ): Candidate? {
        fun pick(services: List<DiscoveredAdbService>, open: List<Int>): Candidate? {
            val named = services.filter { it.kind == kind && it.endpoint.host == host }.map { it.endpoint.port }
            return given.firstOrNull { it !in tried }?.let { Candidate(it, GIVEN) }
                ?: named.firstOrNull { it !in tried }?.let { Candidate(it, "found") }
                ?: open.firstOrNull { it !in tried }?.let { Candidate(it, SCANNED) }
        }
        pick(discovery.services.value, search.open.value)?.let { return it }
        search.start()
        return combine(discovery.services, search.open, search.result) { services, open, result ->
            // The result holds every port found; the list beside it can be one emission behind.
            pick(services, result?.open ?: open) ?: if (result != null) NO_CANDIDATE else null
        }.filterNotNull().first().takeIf { it !== NO_CANDIDATE }
    }

    /**
     * Connects as [identity]. adbd answers the pairing before the framework has stored the key,
     * so a refusal right after pairing is retried a few times before it counts.
     */
    /**
     * A port that answers as adbd's Wireless debugging and then turns the key down or drops the
     * connection is the right port at a bad moment: the TV stores a new pairing a moment after
     * it confirms it, and Wi-Fi drops packets. It is tried again there rather than given up on.
     * So, briefly, is a port that hangs up on adb's greeting: adbd names a connection after its
     * socket number and turns a new one away while an older one of that number is still being
     * taken down, which is what the search's own touch of the port leaves behind.
     */
    private suspend fun connectPatiently(run: Run, network: TvSetupBackend, target: AdbEndpoint, identity: AdbIdentity): AdbShell {
        var attempt = 0
        var hangUps = 0
        while (true) {
            val turnedAway: IOException = try {
                return blocking { network.connect(target, identity, run::track).also(run::adopt) }
            } catch (e: AdbNotPairedException) {
                e
            } catch (e: AdbWirelessPortException) {
                e
            } catch (e: AdbHungUpException) {
                e
            } catch (e: IOException) {
                log("connect failed${errorText(e)}")
                throw ConnectFailure(TvSetupProblem.NOT_REACHABLE)
            }
            val wait = if (turnedAway is AdbHungUpException) {
                log("connect hung up attempt=${hangUps + 1}")
                HUNG_UP_RETRY_MS.getOrNull(hangUps++) ?: throw ConnectFailure(TvSetupProblem.NOT_REACHABLE)
            } else {
                val refused = turnedAway is AdbNotPairedException
                log("connect ${if (refused) "refused" else "broke"} attempt=${attempt + 1}${if (refused) "" else errorText(turnedAway.cause)}")
                RIGHT_PORT_RETRY_MS.getOrNull(attempt++)
                    ?: throw ConnectFailure(if (refused) TvSetupProblem.NOT_PAIRED else TvSetupProblem.NOT_REACHABLE)
            }
            delay(wait)
        }
    }

    private fun timedOut(): TvSetupPhase {
        log("timed out step=${phaseName(phase)}")
        return TvSetupPhase.Failed(TvSetupProblem.TIMED_OUT)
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
            knownTvs = if (screenOpen) knownTvs().filter { TvSetupInput.host(it.host) != null } else emptyList(),
            options = options,
            carriedVersionName = build?.manifest?.versionName,
        )
    }

    companion object {
        /** How long a setup, which holds casts, waits for a port to be typed. */
        const val PORT_WAIT_LIMIT_MS = 10 * 60_000L

        /** How long a setup, which holds casts and a connection, waits for the reinstall answer. */
        const val REINSTALL_ANSWER_LIMIT_MS = 5 * 60_000L

        /**
         * Waits between tries at a port that answered as Wireless debugging and then turned the
         * key down or broke: quick at first for the moment the TV takes to store a pairing, then
         * slower for a busy TV or a Wi-Fi drop. About 15 s in all.
         */
        val RIGHT_PORT_RETRY_MS: List<Long> = listOf(700L, 700L, 1_500L, 1_500L, 3_000L, 3_000L, 4_000L)

        /**
         * Waits between tries at a port that hung up on adb's greeting. adbd is past its old
         * connection in a few milliseconds; any other service that hangs up costs these once.
         */
        val HUNG_UP_RETRY_MS: List<Long> = listOf(300L, 1_000L)

        /**
         * Open ports from the search tried for each of the two ports. A TV has a handful open;
         * a mistyped address can be a machine with hundreds, each worth seconds of held casts.
         */
        const val MAX_SCANNED_TRIES = 16

        private const val GIVEN = "given"
        private const val SCANNED = "scanned"
        private const val REASON_CONNECT = "connect"
        private val PASSING_FAILURES = setOf("timeout", "io")
        private val NO_CANDIDATE = Candidate(0, "none")

        private fun refused(e: Throwable?): Boolean = e?.message?.contains("refused", ignoreCase = true) == true

        /**
         * The exception's class and message for the log, without digits: a connect failure's
         * message names the TV's address and port, which these logs never carry.
         */
        internal fun errorText(e: Throwable?): String {
            e ?: return ""
            val message = e.message.orEmpty().replace(Regex("[0-9]+"), "#").replace(Regex("[^\\x20-\\x7e]"), " ").take(160)
            return " error=${e.javaClass.simpleName}" + if (message.isBlank()) "" else " ($message)"
        }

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

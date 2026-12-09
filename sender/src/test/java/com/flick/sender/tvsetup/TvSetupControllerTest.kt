package com.flick.sender.tvsetup

import com.flick.sender.update.CarriedTvBuild
import com.flick.sender.update.CarriedTvManifest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class TvSetupControllerTest {

    private val pairingTv = DiscoveredAdbService(
        DiscoveredAdbService.Kind.PAIRING, "tv-pair", AdbEndpoint("192.168.1.20", 37000),
    )
    private val connectTv = DiscoveredAdbService(
        DiscoveredAdbService.Kind.CONNECT, "tv-connect", AdbEndpoint("192.168.1.20", 41000),
    )

    private class FakeDiscovery : AdbServiceDiscovery {
        val flow = MutableStateFlow<List<DiscoveredAdbService>>(emptyList())
        override val services: StateFlow<List<DiscoveredAdbService>> = flow
        var running = false
        override fun start() { running = true }
        override fun stop() { running = false }
    }

    private class FakeBuild(code: Int = 100, size: Long = 1_000L) : CarriedTvBuild {
        override val manifest = CarriedTvManifest(code, "1.0.$code", size, "ab".repeat(32))
        override fun open(): InputStream = ByteArrayInputStream(ByteArray(manifest.size.toInt()))
    }

    /** Marks the blocks it runs, so a test can tell where a close happened. */
    private class IoDispatcher(private val inner: CoroutineDispatcher) : CoroutineDispatcher() {
        private var depth = 0
        val active: Boolean get() = depth > 0

        override fun dispatch(context: CoroutineContext, block: Runnable) =
            inner.dispatch(context, Runnable {
                depth++
                try { block.run() } finally { depth-- }
            })
    }

    /** Answers the fixed commands from a script and records what ran, in order. */
    private class FakeShell(private val onIo: () -> Boolean) : AdbShell {
        val commands = mutableListOf<String>()
        var installed: Long? = null
        val installAnswers = ArrayDeque(listOf("Success"))
        var uninstallAnswer = "Success"
        var appOpsAllowed = true
        var openAnswer = "Starting: Intent { cmp=com.flick.receiver/.MainActivity }"
        var duringInstall: (() -> Unit)? = null
        var closed = false
        var closedOnIo: Boolean? = null

        override fun exec(command: String, limitBytes: Int): String {
            if (closed) throw IOException("closed")
            commands += command
            return when (command) {
                TvSetupCommands.INSTALLED_VERSION ->
                    installed?.let { "package:${TvSetupCommands.PACKAGE} versionCode:$it" } ?: ""
                TvSetupCommands.UNINSTALL -> uninstallAnswer
                TvSetupCommands.GET_INSTALL_PACKAGES ->
                    "${TvSetupCommands.OP_INSTALL_PACKAGES}: ${if (appOpsAllowed) "allow" else "default"}"
                TvSetupCommands.GET_OVERLAY -> "${TvSetupCommands.OP_OVERLAY}: ${if (appOpsAllowed) "allow" else "default"}"
                TvSetupCommands.OPEN_FLICK -> openAnswer
                TvSetupCommands.DISABLE_WIRELESS_DEBUGGING -> throw IOException("connection dropped")
                else -> ""
            }
        }

        override fun execWithInput(command: String, source: InputStream, size: Long, onSent: (Long) -> Unit): String {
            if (closed) throw IOException("closed")
            commands += command
            onSent(size / 2)
            duringInstall?.invoke()
            if (closed) throw IOException("closed")
            onSent(size)
            return installAnswers.removeFirst()
        }

        override fun close() {
            closed = true
            if (closedOnIo == null) closedOnIo = onIo()
        }
    }

    private class FakeBackend(val shell: FakeShell) : TvSetupBackend {
        var pairOutcome: PairOutcome = PairOutcome.Paired

        /** Outcomes for the next pairings at a pairing server, before [pairOutcome] applies. */
        val pairOutcomes = ArrayDeque<PairOutcome>()
        var connectError: IOException? = null
        val connectErrors = ArrayDeque<IOException>()
        val identities = mutableListOf<AdbIdentity>()
        val connectIdentities = mutableListOf<AdbIdentity>()
        val pairedAt = mutableListOf<AdbEndpoint>()
        val connectedAt = mutableListOf<AdbEndpoint>()
        val codes = mutableListOf<String>()
        val sockets = mutableListOf<Socket>()
        var duringPair: ((onSocket: (Socket) -> Unit) -> Unit)? = null

        /** The only ports a pairing server answers at; null, every port is one. */
        var pairingPorts: Set<Int>? = null

        /** The only ports adbd answers at; null, every port is one. */
        var adbPorts: Set<Int>? = null

        /** Ports that take a connection and close it before answering. */
        var hangUpPorts: Set<Int> = emptySet()

        /** What a search of the TV's ports finds, in the order found. */
        var scanOpen: List<Int> = emptyList()
        var scanAnswered = true
        val scannedHosts = mutableListOf<String>()
        var scanCancelled: (() -> Boolean)? = null

        /** How many searches had run when each pairing was attempted. */
        val searchesAtPair = mutableListOf<Int>()

        override fun newIdentity(): AdbIdentity = newAdbIdentityStub().also { identities += it }

        override fun pair(endpoint: AdbEndpoint, code: String, identity: AdbIdentity, onSocket: (Socket) -> Unit): PairOutcome {
            pairedAt += endpoint
            codes += code
            searchesAtPair += scannedHosts.size
            Socket().also { sockets += it; onSocket(it) }
            duringPair?.invoke(onSocket)
            if (pairingPorts?.contains(endpoint.port) == false) {
                return PairOutcome.Failed("tls", IOException("not TLS at /${endpoint.host}:${endpoint.port}"))
            }
            return pairOutcomes.removeFirstOrNull() ?: pairOutcome
        }

        override fun connect(endpoint: AdbEndpoint, identity: AdbIdentity, onSocket: (Socket) -> Unit): AdbShell {
            connectedAt += endpoint
            connectIdentities += identity
            Socket().also { sockets += it; onSocket(it) }
            if (endpoint.port in hangUpPorts) throw AdbHungUpException("closed")
            if (adbPorts?.contains(endpoint.port) == false) {
                throw IOException("failed to connect to /${endpoint.host} (port ${endpoint.port})")
            }
            connectErrors.removeFirstOrNull()?.let { throw it }
            connectError?.let { throw it }
            return shell
        }

        override fun openPorts(host: String, cancelled: () -> Boolean, onOpen: (Int) -> Unit): PortScanResult {
            scannedHosts += host
            scanCancelled = cancelled
            scanOpen.forEach(onOpen)
            return PortScanResult(scanOpen, scanAnswered, cancelled = false)
        }

        /** A distinct identity per setup, sharing the one test key. */
        private fun newAdbIdentityStub() = AdbIdentity(testIdentity.keyPair, testIdentity.certificate, "id-${identities.size}")
    }

    private class FakePhone : TvSetupPhone {
        var castBusy = false
        var updateBusy = false
        var holdChanges = 0
        override fun castBusy() = castBusy
        override fun tvUpdateBusy() = updateBusy
        override fun onHoldChanged() { holdChanges++ }
    }

    private class Rig(
        val controller: TvSetupController,
        val backend: FakeBackend,
        val shell: FakeShell,
        val discovery: FakeDiscovery,
        val phone: FakePhone,
        val logs: MutableList<String>,
        val io: IoDispatcher,
    ) {
        val phase get() = controller.state.value.phase
    }

    private fun TestScope.rig(
        build: CarriedTvBuild? = FakeBuild(),
        supported: Boolean = true,
        connectAdvertised: Boolean = true,
        advertised: Boolean = true,
        known: List<KnownTv> = emptyList(),
    ): Rig {
        val io = IoDispatcher(StandardTestDispatcher(testScheduler))
        val shell = FakeShell { io.active }
        val backend = FakeBackend(shell)
        val discovery = FakeDiscovery()
        discovery.flow.value = when {
            !advertised -> emptyList()
            connectAdvertised -> listOf(pairingTv, connectTv)
            else -> listOf(pairingTv)
        }
        val phone = FakePhone()
        val logs = mutableListOf<String>()
        val controller = TvSetupController(
            scope = backgroundScope,
            backend = if (supported) backend else null,
            discovery = discovery,
            phone = phone,
            loadCarried = { build },
            knownTvs = { known },
            io = io,
            log = { logs += it },
        )
        runCurrent()
        controller.openScreen()
        controller.screenShown()
        return Rig(controller, backend, shell, discovery, phone, logs, io)
    }

    private val tailCommands = listOf(
        TvSetupCommands.ALLOW_INSTALL_PACKAGES,
        TvSetupCommands.ALLOW_OVERLAY,
        TvSetupCommands.GET_INSTALL_PACKAGES,
        TvSetupCommands.GET_OVERLAY,
    )

    @Test
    fun happyPathRunsEveryStepInOrder() = runTest {
        val r = rig()
        assertTrue(r.controller.state.value.available)
        assertEquals(listOf(pairingTv), r.controller.state.value.pairingServices)
        assertNull(r.controller.pairWith(pairingTv, "123456"))
        assertTrue(r.controller.holdsCasts())
        runCurrent()

        assertEquals(listOf(pairingTv.endpoint), r.backend.pairedAt)
        assertEquals(listOf("123456"), r.backend.codes)
        assertEquals(listOf(connectTv.endpoint), r.backend.connectedAt)
        assertEquals(
            listOf(TvSetupCommands.INSTALLED_VERSION, TvSetupCommands.install(1_000L)) + tailCommands +
                listOf(TvSetupCommands.OPEN_FLICK, TvSetupCommands.DISABLE_WIRELESS_DEBUGGING),
            r.shell.commands,
        )
        assertEquals(
            TvSetupPhase.Done(TvSetupResult(true, "1.0.100", true, flickOpened = true, wirelessDebuggingOff = true)),
            r.phase,
        )
        assertTrue(r.shell.closed)
        assertEquals(true, r.shell.closedOnIo)
        assertFalse(r.controller.holdsCasts())
        assertFalse(r.controller.holdsIdentity)
        assertEquals(1, r.backend.identities.size)
        assertTrue(r.phone.holdChanges >= 2)
        // The TV named both ports, so nothing was searched for.
        assertTrue(r.backend.scannedHosts.isEmpty())
    }

    @Test
    fun theAddressAndTheCodeAreEnough() = runTest {
        val r = rig(advertised = false)
        // The TV's connect port turns up before its pairing port, among ports that are neither.
        r.backend.scanOpen = listOf(41000, 37000, 8009)
        r.backend.pairingPorts = setOf(37000)
        r.backend.adbPorts = setOf(41000)
        assertNull(r.controller.pairManually("192.168.1.20", "", "123456"))
        runCurrent()

        assertEquals(listOf("192.168.1.20"), r.backend.scannedHosts)
        assertEquals(listOf(41000, 37000), r.backend.pairedAt.map { it.port })
        assertEquals(listOf(AdbEndpoint("192.168.1.20", 41000)), r.backend.connectedAt)
        assertTrue(r.phase is TvSetupPhase.Done)
        assertEquals(1, r.backend.identities.size)
        assertEquals(true, r.backend.scanCancelled?.invoke())
    }

    @Test
    fun otherOpenPortsAreSkippedOnTheWayToTheConnectPort() = runTest {
        val r = rig(advertised = false)
        r.backend.scanOpen = listOf(37000, 8009, 9000, 41000)
        r.backend.pairingPorts = setOf(37000)
        r.backend.adbPorts = setOf(41000)
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        assertEquals(listOf(37000), r.backend.pairedAt.map { it.port })
        // Never the pairing port again: its server closed with the pairing.
        assertEquals(listOf(8009, 9000, 41000), r.backend.connectedAt.map { it.port })
        assertTrue(r.phase is TvSetupPhase.Done)
    }

    @Test
    fun aTypedPairingPortIsTriedFirstAndAStaleOneIsCoveredFor() = runTest {
        val r = rig(advertised = false)
        r.backend.scanOpen = listOf(37000, 41000)
        r.backend.pairingPorts = setOf(37000)
        r.backend.adbPorts = setOf(41000)
        r.controller.pairManually("192.168.1.20", "37005", "123456")
        runCurrent()
        assertEquals(listOf(37005, 37000), r.backend.pairedAt.map { it.port })
        assertTrue(r.phase is TvSetupPhase.Done)
    }

    @Test
    fun aTvWithoutItsPairingScreenIsToldApartFromAnAbsentOne() = runTest {
        val r = rig(advertised = false)
        r.backend.scanOpen = listOf(8009, 41000)
        r.backend.pairingPorts = emptySet()
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NO_PAIRING_CODE), r.phase)
        assertEquals(listOf(8009, 41000), r.backend.pairedAt.map { it.port })
        assertTrue(r.backend.connectedAt.isEmpty())
        assertFalse(r.controller.holdsIdentity)
        assertFalse(r.controller.holdsCasts())

        r.controller.reset()
        r.backend.scanOpen = emptyList()
        r.backend.scanAnswered = false
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NOT_REACHABLE), r.phase)
    }

    @Test
    fun aWrongCodeEndsTheSearchAtThePairingPort() = runTest {
        val r = rig(advertised = false)
        r.backend.scanOpen = listOf(37000, 41000)
        r.backend.pairOutcome = PairOutcome.WrongCode
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.WRONG_CODE), r.phase)
        assertEquals(listOf(37000), r.backend.pairedAt.map { it.port })
        assertEquals(true, r.backend.scanCancelled?.invoke())
    }

    @Test
    fun aRetryAfterAWrongCodeGoesStraightToThePairingServer() = runTest {
        val r = rig(advertised = false)
        r.backend.scanOpen = listOf(41000, 37000)
        r.backend.pairingPorts = setOf(37000)
        r.backend.adbPorts = setOf(41000)
        r.backend.pairOutcome = PairOutcome.WrongCode
        r.controller.pairManually("192.168.1.20", "", "111111")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.WRONG_CODE), r.phase)
        assertEquals(listOf(41000, 37000), r.backend.pairedAt.map { it.port })

        // adbd allows a pairing 20 failed connections and a search is one of them, so none is spent here.
        r.controller.reset()
        r.backend.pairOutcome = PairOutcome.Paired
        r.controller.pairManually("192.168.1.20", "", "222222")
        runCurrent()
        assertEquals(listOf(41000, 37000, 37000), r.backend.pairedAt.map { it.port })
        assertEquals(listOf(1, 1, 1), r.backend.searchesAtPair)
        // The connect port still had to be found, once the pairing server had closed.
        assertEquals(2, r.backend.scannedHosts.size)
        assertTrue(r.phase is TvSetupPhase.Done)
    }

    @Test
    fun aRememberedPairingServerThatHasGoneIsSearchedForAgain() = runTest {
        val r = rig(advertised = false)
        r.backend.scanOpen = listOf(37000, 41000)
        r.backend.pairingPorts = setOf(37000)
        r.backend.adbPorts = setOf(41000)
        r.backend.pairOutcome = PairOutcome.WrongCode
        r.controller.pairManually("192.168.1.20", "", "111111")
        runCurrent()

        // The TV's dialog was opened again: a new port, and nothing at the old one.
        r.controller.reset()
        r.backend.scanOpen = listOf(37001, 41000)
        r.backend.pairingPorts = setOf(37001)
        r.backend.pairOutcome = PairOutcome.Paired
        r.controller.pairManually("192.168.1.20", "", "222222")
        runCurrent()
        assertEquals(listOf(37000, 37000, 37001), r.backend.pairedAt.map { it.port })
        assertTrue(r.phase is TvSetupPhase.Done)

        // Nothing is remembered past a pairing: the next setup searches afresh.
        r.controller.reset()
        r.shell.closed = false
        r.shell.installed = 100L
        r.backend.scanOpen = listOf(37002, 41000)
        r.backend.pairingPorts = setOf(37002)
        r.controller.pairManually("192.168.1.20", "", "333333")
        runCurrent()
        assertEquals(37002, r.backend.pairedAt.last().port)
        assertEquals(4, r.backend.pairedAt.size)
    }

    @Test
    fun knownTvsAreOfferedWhileTheScreenIsOpen() = runTest {
        val r = rig(known = listOf(KnownTv("Living room", "192.168.1.20"), KnownTv("Elsewhere", "8.8.8.8")))
        assertEquals(listOf(KnownTv("Living room", "192.168.1.20")), r.controller.state.value.knownTvs)
        r.controller.screenClosed()
        assertTrue(r.controller.state.value.knownTvs.isEmpty())
    }

    @Test
    fun typedAddresses() {
        assertEquals("192.168.1.20" to null, TvSetupInput.address(" 192.168.1.20 "))
        assertEquals("192.168.1.20" to 37123, TvSetupInput.address("192.168.1.20:37123"))
        for (bad in listOf("", "192.168.1.20:", "192.168.1.20:0", "192.168.1.20:65536", "192.168.1.20:37a", "8.8.8.8", "tv.local", "192.168.1.020", ":37123")) {
            assertNull(bad, TvSetupInput.address(bad))
        }
        assertEquals("192.168.1.20", TvSetupInput.addressAfterRetry("192.168.1.20:37123", TvSetupProblem.WRONG_CODE))
        assertEquals("192.168.1.20:37123", TvSetupInput.addressAfterRetry("192.168.1.20:37123", TvSetupProblem.CONNECTION_LOST))
        assertEquals("192.168.1.20", TvSetupInput.addressAfterRetry("192.168.1.20", TvSetupProblem.NO_PAIRING_CODE))
    }

    @Test
    fun loggedErrorsCarryNoDigits() {
        val text = TvSetupController.errorText(IOException("failed to connect to /192.168.1.20 (port 37000) after 5000ms"))
        assertEquals(" error=IOException (failed to connect to /#.#.#.# (port #) after #ms)", text)
        assertEquals("", TvSetupController.errorText(null))
    }

    @Test
    fun optionsOffSkipOpenAndTurnOff() = runTest {
        val r = rig()
        r.controller.setOpenWhenDone(false)
        r.controller.setTurnOffWhenDone(false)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(listOf(TvSetupCommands.INSTALLED_VERSION, TvSetupCommands.install(1_000L)) + tailCommands, r.shell.commands)
        assertEquals(
            TvSetupPhase.Done(TvSetupResult(true, "1.0.100", true, flickOpened = null, wirelessDebuggingOff = null)),
            r.phase,
        )
        assertTrue(r.shell.closed)
        // The shell was still open when the job ended: its close must not run on the job's thread.
        assertEquals(true, r.shell.closedOnIo)
    }

    @Test
    fun optionsCannotChangeWhileRunning() = runTest {
        val r = rig(connectAdvertised = false)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        r.controller.setOpenWhenDone(false)
        assertTrue(r.controller.state.value.options.openWhenDone)
        r.controller.cancel()
    }

    @Test
    fun currentBuildSkipsInstall() = runTest {
        val r = rig()
        r.shell.installed = 100L
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(
            listOf(TvSetupCommands.INSTALLED_VERSION) + tailCommands +
                listOf(TvSetupCommands.OPEN_FLICK, TvSetupCommands.DISABLE_WIRELESS_DEBUGGING),
            r.shell.commands,
        )
        val done = r.phase as TvSetupPhase.Done
        assertFalse(done.result.installed)
    }

    @Test
    fun olderBuildIsUpdated() = runTest {
        val r = rig()
        r.shell.installed = 99L
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertTrue(r.shell.commands.contains(TvSetupCommands.install(1_000L)))
        assertTrue((r.phase as TvSetupPhase.Done).result.installed)
    }

    @Test
    fun newerTvBuildStopsWithoutChangingAnything() = runTest {
        val r = rig()
        r.shell.installed = 101L
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.TV_NEWER, wirelessDebuggingOn = true), r.phase)
        assertEquals(listOf(TvSetupCommands.INSTALLED_VERSION), r.shell.commands)
        assertTrue(r.shell.closed)
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun installDowngradeRefusalIsTvNewer() = runTest {
        val r = rig()
        r.shell.installAnswers.clear()
        r.shell.installAnswers += "Failure [INSTALL_FAILED_VERSION_DOWNGRADE]"
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.TV_NEWER, wirelessDebuggingOn = true), r.phase)
    }

    @Test
    fun noSpaceAndOtherInstallFailures() = runTest {
        val r = rig()
        r.shell.installAnswers.clear()
        r.shell.installAnswers += "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]"
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NO_SPACE, wirelessDebuggingOn = true), r.phase)

        r.controller.reset()
        r.shell.closed = false
        r.shell.installAnswers += "Failure [INSTALL_PARSE_FAILED_NO_CERTIFICATES]"
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.INSTALL_FAILED, wirelessDebuggingOn = true), r.phase)
        assertTrue(r.logs.any { it.contains("INSTALL_PARSE_FAILED_NO_CERTIFICATES") })
    }

    @Test
    fun signedDifferentlyAsksThenReinstalls() = runTest {
        val r = rig()
        r.shell.installed = 50L
        r.shell.installAnswers.clear()
        r.shell.installAnswers += listOf("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures differ]", "Success")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.ConfirmReinstall, r.phase)
        assertTrue(r.controller.holdsCasts())
        assertFalse(r.shell.commands.contains(TvSetupCommands.UNINSTALL))

        r.controller.confirmReinstall()
        runCurrent()
        assertEquals(
            listOf(
                TvSetupCommands.INSTALLED_VERSION,
                TvSetupCommands.install(1_000L),
                TvSetupCommands.UNINSTALL,
                TvSetupCommands.install(1_000L),
            ) + tailCommands + listOf(TvSetupCommands.OPEN_FLICK, TvSetupCommands.DISABLE_WIRELESS_DEBUGGING),
            r.shell.commands,
        )
        assertTrue((r.phase as TvSetupPhase.Done).result.installed)
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun signedDifferentlyDeclinedLeavesTheTvAlone() = runTest {
        val r = rig()
        r.shell.installAnswers.clear()
        r.shell.installAnswers += "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.ConfirmReinstall, r.phase)
        r.controller.declineReinstall()
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.SIGNED_DIFFERENTLY, wirelessDebuggingOn = true), r.phase)
        assertFalse(r.shell.commands.contains(TvSetupCommands.UNINSTALL))
        assertTrue(r.shell.closed)
        assertEquals(true, r.shell.closedOnIo)
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun failedUninstallStops() = runTest {
        val r = rig()
        r.shell.installAnswers.clear()
        r.shell.installAnswers += "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"
        r.shell.uninstallAnswer = "Failure [DELETE_FAILED_INTERNAL_ERROR]"
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        r.controller.confirmReinstall()
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.INSTALL_FAILED, wirelessDebuggingOn = true), r.phase)
    }

    @Test
    fun wrongCode() = runTest {
        val r = rig()
        r.backend.pairOutcome = PairOutcome.WrongCode
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.WRONG_CODE), r.phase)
        assertTrue(r.backend.connectedAt.isEmpty())
        assertFalse(r.controller.holdsIdentity)
        assertFalse(r.controller.holdsCasts())
    }

    @Test
    fun aRetryAfterAWrongCodePairsWithTheTvsNewPairingPort() = runTest {
        val r = rig()
        r.backend.pairOutcome = PairOutcome.WrongCode
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.WRONG_CODE), r.phase)
        assertTrue(TvSetupInput.retryNeedsNewPairingPort(TvSetupProblem.WRONG_CODE))

        // The TV closed its dialog; reopened, it advertises the same name on a new port.
        val reopened = DiscoveredAdbService(
            DiscoveredAdbService.Kind.PAIRING, pairingTv.instanceName, AdbEndpoint("192.168.1.20", pairingTv.endpoint.port + 1),
        )
        r.discovery.flow.value = listOf(reopened, connectTv)
        runCurrent()
        r.controller.reset()
        assertEquals(listOf(reopened), r.controller.state.value.pairingServices)
        r.backend.pairOutcome = PairOutcome.Paired
        r.controller.pairWith(r.controller.state.value.pairingServices.single(), "654321")
        runCurrent()
        assertEquals(listOf(pairingTv.endpoint, reopened.endpoint), r.backend.pairedAt)

        r.controller.cancel()
        runCurrent()
        r.controller.reset()
        r.backend.pairOutcome = PairOutcome.WrongCode
        r.controller.pairManually("192.168.1.20", "37000", "111111")
        runCurrent()
        r.controller.reset()
        r.controller.pairManually("192.168.1.20", "37001", "222222")
        runCurrent()
        assertEquals(AdbEndpoint("192.168.1.20", 37001), r.backend.pairedAt.last())
    }

    @Test
    fun onlyPairingProblemsDropTheTypedPairingPort() {
        val drop = TvSetupProblem.entries.filter(TvSetupInput::retryNeedsNewPairingPort).toSet()
        assertEquals(setOf(TvSetupProblem.WRONG_CODE, TvSetupProblem.NO_PAIRING_CODE, TvSetupProblem.NOT_PAIRED), drop)
    }

    @Test
    fun aPairingThatBreaksLooksForThePairingPortBeforeGivingUp() = runTest {
        val r = rig()
        r.backend.pairOutcome = PairOutcome.Failed("tls")
        // A search that hears nothing does not undo the answer the named port gave.
        r.backend.scanAnswered = false
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        // The port the TV named was tried once, then the search had nothing else to offer.
        assertEquals(listOf(pairingTv.endpoint), r.backend.pairedAt)
        assertEquals(listOf("192.168.1.20"), r.backend.scannedHosts)
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NO_PAIRING_CODE), r.phase)

        r.controller.reset()
        r.backend.pairOutcome = PairOutcome.Failed("connect", java.net.ConnectException("Connection refused"))
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NO_PAIRING_CODE), r.phase)

        r.controller.reset()
        r.backend.pairOutcome = PairOutcome.Failed("connect", java.net.SocketTimeoutException("connect timed out"))
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NOT_REACHABLE), r.phase)
        assertEquals(3, r.backend.identities.size)
    }

    @Test
    fun aPortThereWasReasonToBelieveInGetsOneMoreTryAfterAHiccup() = runTest {
        val r = rig(advertised = false)
        r.backend.scanOpen = listOf(41000)
        r.backend.adbPorts = setOf(41000)
        r.backend.pairOutcomes += PairOutcome.Failed("timeout")
        r.controller.pairManually("192.168.1.20", "37000", "123456")
        runCurrent()
        assertEquals(listOf(37000, 37000), r.backend.pairedAt.map { it.port })
        assertTrue(r.phase is TvSetupPhase.Done)

        // Twice is the limit, and a searched-for port gets no second try at all.
        r.controller.reset()
        r.shell.closed = false
        r.backend.pairedAt.clear()
        r.backend.scanOpen = listOf(41000, 37000)
        r.backend.pairOutcome = PairOutcome.Failed("io")
        r.controller.pairManually("192.168.1.20", "37000", "123456")
        runCurrent()
        assertEquals(listOf(37000, 37000, 41000), r.backend.pairedAt.map { it.port })
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NO_PAIRING_CODE), r.phase)
    }

    @Test
    fun aRememberedPairingServerSurvivesAHiccup() = runTest {
        val r = rig(advertised = false)
        r.backend.scanOpen = listOf(37000, 41000)
        r.backend.pairingPorts = setOf(37000)
        r.backend.adbPorts = setOf(41000)
        r.backend.pairOutcome = PairOutcome.WrongCode
        r.controller.pairManually("192.168.1.20", "", "111111")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.WRONG_CODE), r.phase)

        r.controller.reset()
        r.backend.pairOutcome = PairOutcome.Failed("io")
        r.controller.pairManually("192.168.1.20", "", "222222")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NO_PAIRING_CODE), r.phase)

        r.controller.reset()
        r.backend.pairedAt.clear()
        r.backend.searchesAtPair.clear()
        r.backend.pairOutcome = PairOutcome.Paired
        val searchesBefore = r.backend.scannedHosts.size
        r.controller.pairManually("192.168.1.20", "", "333333")
        runCurrent()
        assertEquals(listOf(37000), r.backend.pairedAt.map { it.port })
        assertEquals(listOf(searchesBefore), r.backend.searchesAtPair)
        assertTrue(r.phase is TvSetupPhase.Done)
    }

    @Test
    fun onlySoManySearchedPortsAreTried() = runTest {
        val r = rig(advertised = false)
        // Not a TV: a machine with a great many open ports, none of them a pairing server.
        r.backend.scanOpen = (40000 until 40100).toList()
        r.backend.pairingPorts = emptySet()
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        assertEquals(TvSetupController.MAX_SCANNED_TRIES, r.backend.pairedAt.size)
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NO_PAIRING_CODE), r.phase)
        assertFalse(r.controller.holdsCasts())
    }

    @Test
    fun theSearchStopsOnceBothPortsAreKnown() = runTest {
        val r = rig(advertised = false)
        r.backend.scanOpen = listOf(37000, 41000)
        r.backend.pairingPorts = setOf(37000)
        r.backend.adbPorts = setOf(41000)
        var stoppedByInstall: Boolean? = null
        r.shell.duringInstall = { stoppedByInstall = r.backend.scanCancelled?.invoke() }
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        // The setup was still running then, so it was the connection that stopped the search.
        assertEquals(true, stoppedByInstall)
        assertTrue(r.phase is TvSetupPhase.Done)
    }

    @Test
    fun aRefusalRightAfterPairingIsRetriedWithTheSameIdentity() = runTest {
        val r = rig()
        r.backend.connectErrors += listOf(AdbNotPairedException("refused"), AdbNotPairedException("refused"))
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Connecting, r.phase)
        advanceTimeBy(TvSetupController.RIGHT_PORT_RETRY_MS.take(2).sum() + 1)
        runCurrent()
        assertTrue(r.phase is TvSetupPhase.Done)
        assertEquals(3, r.backend.connectedAt.size)
        assertEquals(1, r.backend.identities.size)
        assertEquals(List(3) { r.backend.identities.single() }, r.backend.connectIdentities)
    }

    @Test
    fun aTvSlowToStoreThePairingIsWaitedFor() = runTest {
        val r = rig()
        r.backend.connectErrors += List(TvSetupController.RIGHT_PORT_RETRY_MS.size) { AdbNotPairedException("refused") }
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        advanceTimeBy(TvSetupController.RIGHT_PORT_RETRY_MS.sum() + 1)
        runCurrent()
        assertTrue(r.phase is TvSetupPhase.Done)
        assertTrue(r.backend.connectedAt.all { it == connectTv.endpoint })
    }

    @Test
    fun aConnectionThatBreaksAtTheRightPortIsTriedAgainThere() = runTest {
        val r = rig(advertised = false)
        r.backend.pairingPorts = setOf(37000)
        r.backend.scanOpen = listOf(37000, 41000, 52000)
        r.backend.adbPorts = setOf(41000)
        r.backend.connectErrors += listOf(AdbWirelessPortException("broke"), AdbWirelessPortException("broke"))
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        advanceTimeBy(TvSetupController.RIGHT_PORT_RETRY_MS.take(2).sum() + 1)
        runCurrent()
        assertTrue(r.phase is TvSetupPhase.Done)
        // The port that spoke adb and broke is the one tried again; the search's next port is not.
        assertEquals(listOf(41000, 41000, 41000), r.backend.connectedAt.map { it.port })
    }

    @Test
    fun aPortThatHangsUpOnTheGreetingIsTriedAgain() = runTest {
        val r = rig(advertised = false)
        r.backend.pairingPorts = setOf(37000)
        r.backend.scanOpen = listOf(37000, 41000, 52000)
        r.backend.adbPorts = setOf(41000)
        // adbd turning a connection away because the search's probe of the port is still being taken down.
        r.backend.connectErrors += AdbHungUpException("closed")
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Connecting, r.phase)
        advanceTimeBy(TvSetupController.HUNG_UP_RETRY_MS.first() + 1)
        runCurrent()
        assertTrue(r.phase is TvSetupPhase.Done)
        assertEquals(listOf(41000, 41000), r.backend.connectedAt.map { it.port })
    }

    @Test
    fun aPortThatKeepsHangingUpIsLeftForTheNext() = runTest {
        val r = rig(advertised = false)
        r.backend.pairingPorts = setOf(37000)
        r.backend.scanOpen = listOf(37000, 40000, 41000)
        r.backend.hangUpPorts = setOf(40000)
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        advanceTimeBy(TvSetupController.HUNG_UP_RETRY_MS.sum() + 1)
        runCurrent()
        assertTrue(r.phase is TvSetupPhase.Done)
        val tries = 1 + TvSetupController.HUNG_UP_RETRY_MS.size
        assertEquals(List(tries) { 40000 } + 41000, r.backend.connectedAt.map { it.port })
    }

    @Test
    fun aRefusalEndsTheSearchForOtherPorts() = runTest {
        val r = rig(advertised = false)
        r.backend.pairingPorts = setOf(37000)
        r.backend.scanOpen = listOf(37000, 41000, 52000)
        r.backend.adbPorts = setOf(41000)
        r.backend.connectError = AdbNotPairedException("refused")
        r.controller.pairManually("192.168.1.20", "", "123456")
        runCurrent()
        advanceTimeBy(TvSetupController.RIGHT_PORT_RETRY_MS.sum() + 1)
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(TvSetupProblem.NOT_PAIRED), r.phase)
        assertTrue(r.backend.connectedAt.all { it.port == 41000 })
    }

    @Test
    fun notPairedAtConnectAsksForThePortAgainKeepingThePairing() = runTest {
        val r = rig()
        r.backend.connectError = AdbNotPairedException("refused")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        advanceTimeBy(TvSetupController.RIGHT_PORT_RETRY_MS.sum() + 1)
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(TvSetupProblem.NOT_PAIRED), r.phase)
        assertEquals(1 + TvSetupController.RIGHT_PORT_RETRY_MS.size, r.backend.connectedAt.size)
        assertTrue(r.controller.holdsIdentity)
        assertTrue(r.controller.holdsCasts())

        // The port that refused, announced again, does not trigger another attempt: only a typed port does.
        r.discovery.flow.value = listOf(connectTv)
        runCurrent()
        assertEquals(1 + TvSetupController.RIGHT_PORT_RETRY_MS.size, r.backend.connectedAt.size)

        r.backend.connectError = null
        assertNull(r.controller.enterConnectPort("41002"))
        runCurrent()
        assertTrue(r.phase is TvSetupPhase.Done)
        assertEquals(AdbEndpoint("192.168.1.20", 41002), r.backend.connectedAt.last())
        assertEquals(1, r.backend.pairedAt.size)
        assertEquals(1, r.backend.identities.size)
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun aWrongPortCanBeRetypedUntilItWorks() = runTest {
        val r = rig(connectAdvertised = false)
        r.backend.connectError = IOException("refused")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(), r.phase)
        r.controller.enterConnectPort("41009")
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(TvSetupProblem.NOT_REACHABLE), r.phase)
        r.controller.enterConnectPort("41008")
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(TvSetupProblem.NOT_REACHABLE), r.phase)
        assertEquals(2, r.backend.connectedAt.size)
        assertTrue(r.controller.holdsIdentity)

        r.controller.cancel()
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.CANCELLED), r.phase)
        assertFalse(r.controller.holdsIdentity)
        assertEquals(1, r.backend.pairedAt.size)
    }

    @Test
    fun leavingTheScreenWhileARetryWaitsEndsTheSetup() = runTest {
        val r = rig()
        r.backend.connectError = IOException("refused")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        r.controller.enterConnectPort("41009")
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(TvSetupProblem.NOT_REACHABLE), r.phase)
        r.controller.screenClosed()
        runCurrent()
        assertFalse(r.controller.holdsCasts())
        assertFalse(r.controller.holdsIdentity)
        assertFalse(r.discovery.running)
    }

    @Test
    fun waitingForAPortGivesUpAfterTheLimit() = runTest {
        val r = rig(connectAdvertised = false)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        advanceTimeBy(TvSetupController.PORT_WAIT_LIMIT_MS + 1)
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.TIMED_OUT), r.phase)
        assertFalse(r.controller.holdsCasts())
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun theReinstallQuestionGivesUpAfterTheLimit() = runTest {
        val r = rig()
        r.shell.installAnswers.clear()
        r.shell.installAnswers += "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.ConfirmReinstall, r.phase)
        advanceTimeBy(TvSetupController.REINSTALL_ANSWER_LIMIT_MS + 1)
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.TIMED_OUT, wirelessDebuggingOn = true), r.phase)
        assertFalse(r.shell.commands.contains(TvSetupCommands.UNINSTALL))
        assertTrue(r.shell.closed)
        assertFalse(r.controller.holdsCasts())
    }

    @Test
    fun cancelClosesTheConnectionOnIoNotOnTheCaller() = runTest {
        val r = rig()
        r.shell.installAnswers.clear()
        r.shell.installAnswers += "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.ConfirmReinstall, r.phase)
        r.controller.cancel()
        assertFalse("closed inline on the caller", r.shell.closed)
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.CANCELLED, wirelessDebuggingOn = true), r.phase)
        runCurrent()
        assertTrue(r.shell.closed)
        assertEquals(true, r.shell.closedOnIo)
    }

    @Test
    fun cancelWhilePairingClosesTheSocket() = runTest {
        val r = rig()
        var lateSocketRefused = false
        r.backend.duringPair = { onSocket ->
            r.controller.cancel()
            try {
                onSocket(Socket())
            } catch (_: IOException) {
                lateSocketRefused = true
            }
        }
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.CANCELLED), r.phase)
        assertTrue(r.backend.sockets.single().isClosed)
        assertTrue(lateSocketRefused)
        assertTrue(r.backend.connectedAt.isEmpty())
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun unreachableAtConnectAsksForThePort() = runTest {
        val r = rig()
        r.backend.connectError = IOException("refused")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        // Nothing was typed yet, so there is no typed port to call wrong.
        assertEquals(TvSetupPhase.WaitingForConnectPort(), r.phase)
        assertEquals(1, r.backend.connectedAt.size)
        assertEquals(listOf("192.168.1.20"), r.backend.scannedHosts)
        assertTrue(r.controller.holdsIdentity)
        r.controller.cancel()
    }

    @Test
    fun connectionLostMidway() = runTest {
        val r = rig()
        r.shell.openAnswer = "Starting"
        r.shell.duringInstall = { r.shell.closed = true }
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.CONNECTION_LOST, wirelessDebuggingOn = true), r.phase)
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun connectPortFoundLaterOnTheSameHost() = runTest {
        val r = rig(connectAdvertised = false)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(), r.phase)
        assertTrue(r.discovery.running)
        // A connect service on another host is not this TV.
        r.discovery.flow.value = listOf(
            DiscoveredAdbService(DiscoveredAdbService.Kind.CONNECT, "other", AdbEndpoint("192.168.1.30", 5555)),
        )
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(), r.phase)
        r.discovery.flow.value = listOf(connectTv)
        runCurrent()
        assertEquals(listOf(connectTv.endpoint), r.backend.connectedAt)
        assertTrue(r.phase is TvSetupPhase.Done)
    }

    @Test
    fun connectPortNotFoundAsksForIt() = runTest {
        val r = rig(connectAdvertised = false)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(), r.phase)
        assertEquals(TvSetupInputError.PORT, r.controller.enterConnectPort("0"))
        assertEquals(TvSetupInputError.PORT, r.controller.enterConnectPort("70000"))
        assertEquals(TvSetupInputError.PORT, r.controller.enterConnectPort("12a"))
        assertNull(r.controller.enterConnectPort("41001"))
        runCurrent()
        assertEquals(listOf(AdbEndpoint("192.168.1.20", 41001)), r.backend.connectedAt)
        assertTrue(r.phase is TvSetupPhase.Done)
    }

    @Test
    fun cancelMidInstallClosesTheShell() = runTest {
        val r = rig()
        r.shell.duringInstall = { r.controller.cancel() }
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.CANCELLED, wirelessDebuggingOn = true), r.phase)
        assertTrue(r.shell.closed)
        assertFalse(r.shell.commands.contains(TvSetupCommands.ALLOW_INSTALL_PACKAGES))
        assertFalse(r.controller.holdsCasts())
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun cancelWhileWaitingForThePort() = runTest {
        val r = rig(connectAdvertised = false)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        r.controller.cancel()
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.CANCELLED), r.phase)
        r.discovery.flow.value = listOf(connectTv)
        runCurrent()
        assertTrue(r.backend.connectedAt.isEmpty())
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun progressIsPublishedWhileInstalling() = runTest {
        val r = rig()
        val seen = mutableListOf<TvSetupPhase>()
        r.shell.duringInstall = { seen += r.phase }
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertTrue(seen.single() is TvSetupPhase.Installing)
        assertTrue(r.phase is TvSetupPhase.Done)
    }

    @Test
    fun refusedWhileACastIsBusy() = runTest {
        val r = rig()
        r.phone.castBusy = true
        assertNull(r.controller.pairWith(pairingTv, "123456"))
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.BUSY), r.phase)
        assertTrue(r.backend.identities.isEmpty())
        assertFalse(r.controller.holdsCasts())
    }

    @Test
    fun refusedWhileATvUpdateRuns() = runTest {
        val r = rig()
        r.phone.updateBusy = true
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.UPDATING), r.phase)
        assertTrue(r.backend.identities.isEmpty())
    }

    @Test
    fun unavailableWithoutBuildOrPlatform() = runTest {
        val noBuild = rig(build = null)
        assertFalse(noBuild.controller.state.value.available)
        noBuild.controller.pairWith(pairingTv, "123456")
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NO_CARRIED_BUILD), noBuild.phase)

        val old = rig(supported = false)
        assertFalse(old.controller.state.value.available)
        old.controller.pairWith(pairingTv, "123456")
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.UNSUPPORTED), old.phase)
    }

    @Test
    fun manualEntryValidation() = runTest {
        val r = rig()
        assertEquals(TvSetupInputError.ADDRESS, r.controller.pairManually("tv.local", "37000", "123456"))
        assertEquals(TvSetupInputError.ADDRESS, r.controller.pairManually("8.8.8.8", "37000", "123456"))
        assertEquals(TvSetupInputError.ADDRESS, r.controller.pairManually("192.168.1.020", "37000", "123456"))
        assertEquals(TvSetupInputError.PORT, r.controller.pairManually("192.168.1.20", "0", "123456"))
        assertEquals(TvSetupInputError.PORT, r.controller.pairManually("192.168.1.20", "65536", "123456"))
        assertEquals(TvSetupInputError.PORT, r.controller.pairManually("192.168.1.20", "37a", "123456"))
        assertEquals(TvSetupInputError.CODE, r.controller.pairManually("192.168.1.20", "37000", "12345"))
        assertEquals(TvSetupInputError.CODE, r.controller.pairManually("192.168.1.20", "37000", "1234567"))
        assertEquals(TvSetupInputError.CODE, r.controller.pairManually("192.168.1.20", "37000", "12345a"))
        assertEquals(TvSetupInputError.CODE, r.controller.pairWith(pairingTv, ""))
        assertEquals(TvSetupInputError.ADDRESS, r.controller.pairWith(connectTv, "123456"))
        assertEquals(TvSetupPhase.Choosing, r.phase)
        assertTrue(r.backend.identities.isEmpty())

        assertNull(r.controller.pairManually(" 192.168.1.20 ", "37000", "123 456"))
        runCurrent()
        assertEquals(listOf(AdbEndpoint("192.168.1.20", 37000)), r.backend.pairedAt)
        assertEquals(listOf("123456"), r.backend.codes)
        assertTrue(r.phase is TvSetupPhase.Done)
    }

    @Test
    fun secondStartWhileRunningIsIgnored() = runTest {
        val r = rig(connectAdvertised = false)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        r.controller.pairWith(pairingTv, "654321")
        runCurrent()
        assertEquals(listOf("123456"), r.backend.codes)
        r.controller.cancel()
    }

    @Test
    fun discoveryFollowsTheScreenAndARunningSetup() = runTest {
        val r = rig()
        r.shell.installAnswers.clear()
        r.shell.installAnswers += "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"
        assertTrue(r.discovery.running)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.ConfirmReinstall, r.phase)
        r.controller.screenClosed()
        assertTrue(r.discovery.running)
        assertTrue(r.controller.holdsCasts())
        r.controller.cancel()
        assertFalse(r.discovery.running)
        r.controller.openScreen()
        assertFalse(r.discovery.running)
        r.controller.screenShown()
        assertTrue(r.discovery.running)
        r.controller.screenClosed()
        assertFalse(r.discovery.running)
        assertEquals(TvSetupPhase.Choosing, r.phase)
    }

    @Test
    fun aScreenRequestedButNeverShownDoesNotKeepDiscoveryRunning() = runTest {
        val r = rig()
        r.shell.installAnswers.clear()
        r.shell.installAnswers += listOf("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]", "Success")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.ConfirmReinstall, r.phase)
        // Settings leaves composition; then a refused cast asks for the screen while the app is in the background.
        r.controller.screenClosed()
        r.controller.openScreen()
        assertTrue(r.controller.state.value.screenOpen)
        r.controller.confirmReinstall()
        runCurrent()
        assertTrue(r.phase is TvSetupPhase.Done)
        assertFalse(r.discovery.running)
        assertTrue(r.controller.state.value.screenOpen)
    }

    @Test
    fun leavingTheScreenWhileThePortIsAskedForEndsTheSetup() = runTest {
        val r = rig(connectAdvertised = false)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(), r.phase)
        r.controller.screenClosed()
        runCurrent()
        assertFalse(r.controller.holdsCasts())
        assertFalse(r.controller.holdsIdentity)
        assertFalse(r.discovery.running)
        assertEquals(TvSetupPhase.Choosing, r.phase)
    }

    @Test
    fun logsCarryNoCodeOrAddress() = runTest {
        val r = rig()
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        r.controller.reset()
        r.backend.pairOutcome = PairOutcome.WrongCode
        r.controller.pairManually("192.168.1.20", "37000", "987654")
        runCurrent()
        // A search, with ports that fail in ways that name the address.
        r.controller.reset()
        r.shell.closed = false
        r.shell.installAnswers += "Success"
        r.discovery.flow.value = emptyList()
        r.backend.pairOutcome = PairOutcome.Paired
        r.backend.scanOpen = listOf(8009, 41000, 37001)
        r.backend.pairingPorts = setOf(37001)
        r.backend.adbPorts = setOf(41000)
        r.controller.pairManually("192.168.1.20", "", "555555")
        runCurrent()
        assertTrue(r.phase is TvSetupPhase.Done)
        assertTrue(r.logs.any { it.startsWith("pair failed") })
        assertTrue(r.logs.any { it.startsWith("connect failed") })
        assertTrue(r.logs.any { it.startsWith("scan ended") })
        for (line in r.logs) {
            assertFalse(line, line.contains("123456") || line.contains("987654") || line.contains("555555"))
            assertFalse(line, line.contains("192.168.") || line.contains("3700") || line.contains("41000") || line.contains("8009"))
            assertFalse(line, line.contains("tv-pair") || line.contains("tv-connect"))
        }
    }
}

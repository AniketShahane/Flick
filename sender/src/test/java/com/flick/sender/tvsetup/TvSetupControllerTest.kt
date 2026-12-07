package com.flick.sender.tvsetup

import com.flick.sender.update.CarriedTvBuild
import com.flick.sender.update.CarriedTvManifest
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

    /** Answers the fixed commands from a script and records what ran, in order. */
    private class FakeShell : AdbShell {
        val commands = mutableListOf<String>()
        var installed: Long? = null
        val installAnswers = ArrayDeque(listOf("Success"))
        var uninstallAnswer = "Success"
        var appOpsAllowed = true
        var openAnswer = "Starting: Intent { cmp=com.flick.receiver/.MainActivity }"
        var duringInstall: (() -> Unit)? = null
        var closed = false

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

        override fun close() { closed = true }
    }

    private class FakeBackend(val shell: FakeShell) : TvSetupBackend {
        var pairOutcome: PairOutcome = PairOutcome.Paired
        var connectError: IOException? = null
        val identities = mutableListOf<AdbIdentity>()
        val pairedAt = mutableListOf<AdbEndpoint>()
        val connectedAt = mutableListOf<AdbEndpoint>()
        val codes = mutableListOf<String>()

        override fun newIdentity(): AdbIdentity = testIdentity.also { identities += it }

        override fun pair(endpoint: AdbEndpoint, code: String, identity: AdbIdentity): PairOutcome {
            pairedAt += endpoint
            codes += code
            return pairOutcome
        }

        override fun connect(endpoint: AdbEndpoint, identity: AdbIdentity): AdbShell {
            connectedAt += endpoint
            connectError?.let { throw it }
            return shell
        }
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
    ) {
        val phase get() = controller.state.value.phase
    }

    private fun TestScope.rig(
        build: CarriedTvBuild? = FakeBuild(),
        supported: Boolean = true,
        connectAdvertised: Boolean = true,
    ): Rig {
        val shell = FakeShell()
        val backend = FakeBackend(shell)
        val discovery = FakeDiscovery()
        if (connectAdvertised) discovery.flow.value = listOf(pairingTv, connectTv)
        else discovery.flow.value = listOf(pairingTv)
        val phone = FakePhone()
        val logs = mutableListOf<String>()
        val controller = TvSetupController(
            scope = backgroundScope,
            backend = if (supported) backend else null,
            discovery = discovery,
            phone = phone,
            loadCarried = { build },
            io = StandardTestDispatcher(testScheduler),
            log = { logs += it },
        )
        runCurrent()
        controller.screenOpened()
        return Rig(controller, backend, shell, discovery, phone, logs)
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
        assertFalse(r.controller.holdsCasts())
        assertFalse(r.controller.holdsIdentity)
        assertEquals(1, r.backend.identities.size)
        assertTrue(r.phone.holdChanges >= 2)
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
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.TV_NEWER), r.phase)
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
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.TV_NEWER), r.phase)
    }

    @Test
    fun noSpaceAndOtherInstallFailures() = runTest {
        val r = rig()
        r.shell.installAnswers.clear()
        r.shell.installAnswers += "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]"
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NO_SPACE), r.phase)

        r.controller.reset()
        r.shell.closed = false
        r.shell.installAnswers += "Failure [INSTALL_PARSE_FAILED_NO_CERTIFICATES]"
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.INSTALL_FAILED), r.phase)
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
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.SIGNED_DIFFERENTLY), r.phase)
        assertFalse(r.shell.commands.contains(TvSetupCommands.UNINSTALL))
        assertTrue(r.shell.closed)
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
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.INSTALL_FAILED), r.phase)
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
    fun pairingFailures() = runTest {
        val r = rig()
        r.backend.pairOutcome = PairOutcome.Failed("tls")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.PAIRING_FAILED), r.phase)
        r.controller.reset()
        r.backend.pairOutcome = PairOutcome.Failed("connect")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NOT_REACHABLE), r.phase)
        assertEquals(2, r.backend.identities.size)
    }

    @Test
    fun notPairedAndUnreachableAtConnect() = runTest {
        val r = rig()
        r.backend.connectError = AdbNotPairedException("refused")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NOT_PAIRED), r.phase)
        assertFalse(r.controller.holdsIdentity)

        r.controller.reset()
        r.backend.connectError = IOException("refused")
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.NOT_REACHABLE), r.phase)
    }

    @Test
    fun connectionLostMidway() = runTest {
        val r = rig()
        r.shell.openAnswer = "Starting"
        r.shell.duringInstall = { r.shell.closed = true }
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.CONNECTION_LOST), r.phase)
        assertFalse(r.controller.holdsIdentity)
    }

    @Test
    fun connectPortFoundLaterOnTheSameHost() = runTest {
        val r = rig(connectAdvertised = false)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(askPort = false), r.phase)
        assertTrue(r.discovery.running)
        // A connect service on another host is not this TV.
        r.discovery.flow.value = listOf(
            DiscoveredAdbService(DiscoveredAdbService.Kind.CONNECT, "other", AdbEndpoint("192.168.1.30", 5555)),
        )
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(askPort = false), r.phase)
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
        advanceTimeBy(TvSetupController.CONNECT_PORT_WAIT_MS + 1)
        runCurrent()
        assertEquals(TvSetupPhase.WaitingForConnectPort(askPort = true), r.phase)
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
        assertEquals(TvSetupPhase.Failed(TvSetupProblem.CANCELLED), r.phase)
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
        assertEquals(TvSetupInputError.PORT, r.controller.pairManually("192.168.1.20", "", "123456"))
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
        val r = rig(connectAdvertised = false)
        assertTrue(r.discovery.running)
        r.controller.pairWith(pairingTv, "123456")
        runCurrent()
        r.controller.screenClosed()
        assertTrue(r.discovery.running)
        assertTrue(r.controller.holdsCasts())
        r.controller.cancel()
        assertFalse(r.discovery.running)
        r.controller.screenOpened()
        assertTrue(r.discovery.running)
        r.controller.screenClosed()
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
        assertTrue(r.logs.isNotEmpty())
        for (line in r.logs) {
            assertFalse(line, line.contains("123456") || line.contains("987654"))
            assertFalse(line, line.contains("192.168.") || line.contains("37000") || line.contains("41000"))
            assertFalse(line, line.contains("tv-pair") || line.contains("tv-connect"))
        }
    }
}

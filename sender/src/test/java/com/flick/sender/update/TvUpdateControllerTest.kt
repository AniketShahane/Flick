package com.flick.sender.update

import com.flick.sender.library.LibraryLink
import com.flick.sender.net.ControlClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

@OptIn(ExperimentalCoroutinesApi::class)
class TvUpdateControllerTest {

    private val endpoint = ControlClient.AuthenticatedEndpoint(
        Fixture.TV_ID, Fixture.KEY_ID, "Living room", Fixture.PEER_IP, Fixture.HOST, Fixture.PORT,
    )

    private class FakePhone(var endpoint: ControlClient.AuthenticatedEndpoint?) : TvUpdatePhone {
        var key: String? = Fixture.KEY
        var busy = false
        override fun verifiedEndpoint() = endpoint
        override fun pairingKey(endpoint: ControlClient.AuthenticatedEndpoint) = key
        override fun castBusy() = busy
    }

    private class FakeDialer : TvUpdateDialer {
        val statusCalls = mutableListOf<LibraryLink.Target>()
        val installCalls = mutableListOf<LibraryLink.Target>()
        var statusAnswer = CompletableDeferred<UpdateOutcome>()
        var installAnswer = CompletableDeferred<UpdateOutcome>()
        var events: ((InstallEvent) -> Unit)? = null
        var cancelRequested: (() -> Boolean)? = null

        override suspend fun status(target: LibraryLink.Target): UpdateOutcome {
            statusCalls += target
            return statusAnswer.await().also { statusAnswer = CompletableDeferred() }
        }

        override suspend fun install(
            target: LibraryLink.Target,
            build: CarriedTvBuild,
            cancelRequested: () -> Boolean,
            onEvent: (InstallEvent) -> Unit,
        ): UpdateOutcome {
            installCalls += target
            events = onEvent
            this.cancelRequested = cancelRequested
            return installAnswer.await()
        }
    }

    private class FakeBuild(code: Int) : CarriedTvBuild {
        override val manifest = CarriedTvManifest(code, "1.0.$code", 100L, "ab".repeat(32))
        override fun open(): InputStream = ByteArrayInputStream(ByteArray(100))
    }

    private fun status(code: Int) = TvBuildStatus(code, "1.0.$code", installAllowed = true, busy = false)

    private class Rig(val phone: FakePhone, val dialer: FakeDialer, val controller: TvUpdateController) {
        val state get() = controller.state.value
    }

    private fun TestScope.rig(carried: CarriedTvBuild? = FakeBuild(1244), connected: Boolean = true): Rig {
        val phone = FakePhone(if (connected) endpoint else null)
        val dialer = FakeDialer()
        val controller = TvUpdateController(backgroundScope, phone, dialer, { carried })
        runCurrent()
        return Rig(phone, dialer, controller)
    }

    private fun TestScope.openWithTv(rig: Rig, code: Int) {
        rig.controller.panelOpened()
        runCurrent()
        rig.dialer.statusAnswer.complete(UpdateOutcome.Status(status(code)))
        runCurrent()
    }

    @Test
    fun noCarriedBuildHidesEverythingAndNeverDials() = runTest {
        val rig = rig(carried = null)
        rig.controller.panelOpened()
        rig.controller.onControl(true)
        runCurrent()
        assertTrue(rig.state.hidden)
        assertEquals(TvUpdatePhase.Hidden, rig.state.phase)
        assertTrue(rig.dialer.statusCalls.isEmpty())
    }

    @Test
    fun openingThePanelReadsTheStatusOverTheVerifiedEndpoint() = runTest {
        val rig = rig()
        rig.controller.panelOpened()
        runCurrent()
        assertEquals(TvUpdatePhase.Checking, rig.state.phase)
        assertEquals(listOf(Fixture.target), rig.dialer.statusCalls)
        rig.dialer.statusAnswer.complete(UpdateOutcome.Status(status(1240)))
        runCurrent()
        assertEquals(TvUpdatePhase.Available, rig.state.phase)
        assertEquals(1240, rig.state.tv?.versionCode)
        assertTrue(rig.state.canUpdate)
    }

    @Test
    fun withoutAuthenticatedControlNothingIsDialed() = runTest {
        val rig = rig(connected = false)
        rig.controller.panelOpened()
        runCurrent()
        assertEquals(TvUpdatePhase.NotConnected, rig.state.phase)
        assertTrue(rig.dialer.statusCalls.isEmpty())
        assertFalse(rig.state.canUpdate)
    }

    @Test
    fun aTvOnTheSameOrNewerBuildIsUpToDate() = runTest {
        val rig = rig()
        openWithTv(rig, 1244)
        assertEquals(TvUpdatePhase.UpToDate, rig.state.phase)
        assertFalse(rig.state.canUpdate)
    }

    @Test
    fun eachAuthenticationWhileOpenReadsTheStatusAgainButNotWhileClosed() = runTest {
        val rig = rig()
        openWithTv(rig, 1240)
        rig.controller.onControl(false)
        rig.controller.onControl(true)
        runCurrent()
        assertEquals(2, rig.dialer.statusCalls.size)
        rig.dialer.statusAnswer.complete(UpdateOutcome.Status(status(1240)))
        runCurrent()
        rig.controller.panelClosed()
        rig.controller.onControl(false)
        rig.controller.onControl(true)
        runCurrent()
        assertEquals(2, rig.dialer.statusCalls.size)
    }

    @Test
    fun updateTvIsNeverOfferedDuringACast() = runTest {
        val rig = rig()
        rig.phone.busy = true
        openWithTv(rig, 1240)
        assertEquals(TvUpdatePhase.Available, rig.state.phase)
        assertFalse(rig.state.canUpdate)
        assertTrue(rig.state.castBlocked)
        rig.controller.updateTv()
        runCurrent()
        assertTrue(rig.dialer.installCalls.isEmpty())
        rig.phone.busy = false
        rig.controller.onCastActivity()
        assertTrue(rig.state.canUpdate)
        assertFalse(rig.state.castBlocked)
    }

    @Test
    fun aTvTooOldIsLeftAloneUntilTheNextAuthentication() = runTest {
        val rig = rig()
        rig.controller.panelOpened()
        runCurrent()
        rig.dialer.statusAnswer.complete(UpdateOutcome.Unsupported)
        runCurrent()
        assertEquals(TvUpdatePhase.TvTooOld, rig.state.phase)
        rig.controller.panelClosed()
        rig.controller.panelOpened()
        runCurrent()
        assertEquals(1, rig.dialer.statusCalls.size)
        assertEquals(TvUpdatePhase.TvTooOld, rig.state.phase)
        rig.controller.onControl(false)
        rig.controller.onControl(true)
        runCurrent()
        assertEquals(2, rig.dialer.statusCalls.size)
    }

    @Test
    fun aFullUpdateWalksThroughEveryPhaseAndEndsDoneAfterTheRestart() = runTest {
        val rig = rig()
        openWithTv(rig, 1240)
        rig.controller.updateTv()
        runCurrent()
        assertEquals(TvUpdatePhase.Offering, rig.state.phase)
        assertFalse(rig.state.canUpdate)
        val events = rig.dialer.events!!
        events(InstallEvent.Status(status(1240)))
        events(InstallEvent.Accepted(100L))
        assertEquals(TvUpdatePhase.Sending(0L, 100L), rig.state.phase)
        events(InstallEvent.Sent(50L, 100L))
        assertEquals(TvUpdatePhase.Sending(50L, 100L), rig.state.phase)
        events(InstallEvent.Sent(100L, 100L))
        events(InstallEvent.Installing)
        assertEquals(TvUpdatePhase.Installing, rig.state.phase)
        events(InstallEvent.Confirm)
        assertEquals(TvUpdatePhase.ConfirmOnTv, rig.state.phase)
        rig.dialer.installAnswer.complete(UpdateOutcome.Restarting)
        runCurrent()
        assertEquals(TvUpdatePhase.Restarting(1244), rig.state.phase)

        // The TV process died; control drops, and authenticates again with the new build.
        rig.controller.panelClosed()
        rig.controller.onControl(false)
        assertEquals(TvUpdatePhase.Restarting(1244), rig.state.phase)
        rig.controller.onControl(true)
        runCurrent()
        assertEquals(2, rig.dialer.statusCalls.size)
        rig.dialer.statusAnswer.complete(UpdateOutcome.Status(status(1244)))
        runCurrent()
        assertEquals(TvUpdatePhase.Done(status(1244)), rig.state.phase)
        assertFalse(rig.state.canUpdate)
        assertEquals(1, rig.dialer.installCalls.size)
    }

    @Test
    fun aTvBackOnItsOldBuildIsReportedNotRetried() = runTest {
        val rig = rig()
        openWithTv(rig, 1240)
        rig.controller.updateTv()
        runCurrent()
        rig.dialer.installAnswer.complete(UpdateOutcome.Restarting)
        runCurrent()
        rig.controller.onControl(false)
        rig.controller.onControl(true)
        runCurrent()
        rig.dialer.statusAnswer.complete(UpdateOutcome.Status(status(1240)))
        runCurrent()
        assertEquals(TvUpdatePhase.Failed(TvUpdateProblem.NOT_INSTALLED), rig.state.phase)
        assertEquals(1, rig.dialer.installCalls.size)
        assertTrue(rig.state.canUpdate)
    }

    @Test
    fun refusalsAndFailuresAreKeptAndCanBeRetriedByThePersonOnly() = runTest {
        val rig = rig()
        openWithTv(rig, 1240)
        rig.controller.updateTv()
        runCurrent()
        rig.dialer.installAnswer.complete(UpdateOutcome.Refused(UpdateRefusal.INSTALL_BLOCKED))
        runCurrent()
        assertEquals(TvUpdatePhase.Refused(UpdateRefusal.INSTALL_BLOCKED), rig.state.phase)
        assertTrue(rig.state.canUpdate)
        assertEquals(1, rig.dialer.installCalls.size)

        rig.dialer.installAnswer = CompletableDeferred()
        rig.controller.updateTv()
        runCurrent()
        rig.dialer.installAnswer.complete(UpdateOutcome.Failed(UpdateFailure.HASH))
        runCurrent()
        assertEquals(TvUpdatePhase.Failed(TvUpdateProblem.HASH), rig.state.phase)
        assertEquals(2, rig.dialer.installCalls.size)
    }

    @Test
    fun cancelIsPassedToTheSessionOnlyWhileSending() = runTest {
        val rig = rig()
        openWithTv(rig, 1240)
        rig.controller.updateTv()
        runCurrent()
        val asked = rig.dialer.cancelRequested!!
        rig.dialer.events!!(InstallEvent.Accepted(100L))
        rig.controller.cancel()
        assertTrue(asked())
        rig.dialer.installAnswer.complete(UpdateOutcome.Cancelled)
        runCurrent()
        assertEquals(TvUpdatePhase.Failed(TvUpdateProblem.CANCELLED), rig.state.phase)
    }

    @Test
    fun aControlLossDuringAStatusReadAbandonsIt() = runTest {
        val rig = rig()
        rig.controller.panelOpened()
        runCurrent()
        rig.phone.endpoint = null
        rig.controller.onControl(false)
        assertEquals(TvUpdatePhase.NotConnected, rig.state.phase)
        rig.dialer.statusAnswer.complete(UpdateOutcome.Status(status(1240)))
        runCurrent()
        assertEquals(TvUpdatePhase.NotConnected, rig.state.phase)
    }

    @Test
    fun aDeniedOrBrokenSessionMapsToAPlainProblem() = runTest {
        val rig = rig()
        rig.controller.panelOpened()
        runCurrent()
        rig.dialer.statusAnswer.complete(UpdateOutcome.Broken("denied"))
        runCurrent()
        assertEquals(TvUpdatePhase.Failed(TvUpdateProblem.DENIED), rig.state.phase)
        assertEquals(TvUpdateProblem.LOST, TvUpdateProblem.ofBroken("timeout"))
        assertEquals(TvUpdateProblem.ASSET, TvUpdateProblem.ofBroken("asset"))
        for (failure in UpdateFailure.entries) assertEquals(failure.name, TvUpdateProblem.of(failure).name)
    }
}

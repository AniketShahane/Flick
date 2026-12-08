package com.flick.sender.selfupdate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SelfUpdateControllerTest {

    private fun manifest(code: Long) = ReleaseManifest(code, "1.0.$code", "a".repeat(40), 1_000, "b".repeat(64))

    private class FakeBackend(override val runningVersionCode: Long) : SelfUpdateBackend {
        var fetch: ManifestFetch = ManifestFetch.NotPublished
        var fetchGate: CompletableDeferred<Unit>? = null
        var downloadResult: SelfUpdateProblem? = null
        var downloadGate: CompletableDeferred<Unit>? = null
        val downloads = mutableListOf<Long>()
        val files = mutableSetOf<Long>()
        var verifyResult: SelfUpdateProblem? = null
        var stageFails = false
        var onStage: () -> Unit = {}
        val staged = mutableListOf<Int>()
        val committed = mutableListOf<Int>()
        val abandoned = mutableListOf<Int>()
        var discards = 0
        var unmetered = true
        var allowed = true
        private var nextSession = 10

        var fetches = 0

        override suspend fun fetchManifest(): ManifestFetch {
            fetches++
            fetchGate?.await()
            return fetch
        }

        override suspend fun download(manifest: ReleaseManifest, onProgress: (bytes: Long) -> Unit): SelfUpdateProblem? {
            downloads += manifest.versionCode
            files.clear()
            onProgress(manifest.size / 2)
            downloadGate?.await()
            if (downloadResult == null) files += manifest.versionCode
            return downloadResult
        }

        override suspend fun hasDownload(manifest: ReleaseManifest) = manifest.versionCode in files

        override suspend fun verify(manifest: ReleaseManifest) = verifyResult

        override suspend fun stage(manifest: ReleaseManifest): Int {
            if (stageFails) throw java.io.IOException("stage")
            onStage()
            return nextSession++.also { staged += it }
        }

        override fun commit(sessionId: Int, versionCode: Long) {
            committed += sessionId
        }

        override fun abandon(sessionId: Int) {
            abandoned += sessionId
        }

        override suspend fun discard(keep: ReleaseManifest?) {
            discards++
            files.retainAll(setOfNotNull(keep?.versionCode))
        }

        override fun unmetered() = unmetered

        override fun installAllowed() = allowed
    }

    private class FakeStore : SelfUpdateStore {
        override var autoInstall = true
        override var pending: ReleaseManifest? = null
    }

    private class FakePhone : SelfUpdatePhone {
        var busy = false
        var foreground = false
        override fun busy() = busy
        override fun foreground() = foreground
    }

    private class Rig(
        val backend: FakeBackend,
        val store: FakeStore,
        val phone: FakePhone,
        val controller: SelfUpdateController,
        val clock: LongArray,
    ) {
        val state get() = controller.state.value
    }

    private fun TestScope.rig(
        running: Long = 1244,
        pending: ReleaseManifest? = null,
        file: Boolean = pending != null,
        configure: (FakeBackend, FakeStore, FakePhone) -> Unit = { _, _, _ -> },
    ): Rig {
        val backend = FakeBackend(running)
        val store = FakeStore().also { it.pending = pending }
        if (file && pending != null) backend.files += pending.versionCode
        val phone = FakePhone()
        configure(backend, store, phone)
        val clock = longArrayOf(1_000L)
        val controller = SelfUpdateController(this, backend, store, phone, clock = { clock[0] })
        runCurrent()
        return Rig(backend, store, phone, controller, clock)
    }

    // --- Restart ---------------------------------------------------------------

    @Test fun aNewerRunningBuildClearsTheDownloadAndPendingState() = runTest {
        val r = rig(running = 1250, pending = manifest(1250))
        assertNull(r.store.pending)
        assertTrue(r.backend.files.isEmpty())
        assertEquals(SelfUpdatePhase.Idle, r.state.phase)
    }

    @Test fun aPendingNewerBuildSurvivesARestartAsReady() = runTest {
        val r = rig(running = 1244, pending = manifest(1250))
        assertEquals(manifest(1250), r.store.pending)
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        assertEquals(1250L, r.state.latest)
        assertTrue(r.state.canUpdateNow)
    }

    @Test fun aPendingBuildWhoseFileIsGoneIsForgotten() = runTest {
        val r = rig(pending = manifest(1250), file = false)
        assertNull(r.store.pending)
        assertEquals(SelfUpdatePhase.Idle, r.state.phase)
        assertFalse(r.state.canUpdateNow)
    }

    // --- Checking --------------------------------------------------------------

    @Test fun anOlderOrEqualLatestIsUpToDateAndDropsADownload() = runTest {
        val r = rig(running = 1250)
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertEquals(SelfUpdatePhase.UpToDate, r.state.phase)
        assertTrue(r.backend.downloads.isEmpty())
    }

    @Test fun fetchFailuresNameTheirReason() = runTest {
        val r = rig()
        for ((fetch, problem) in listOf(
            ManifestFetch.NotPublished to SelfUpdateProblem.NOT_PUBLISHED,
            ManifestFetch.Malformed to SelfUpdateProblem.MANIFEST,
            ManifestFetch.Unreachable to SelfUpdateProblem.NETWORK,
        )) {
            r.backend.fetch = fetch
            r.controller.checkNow()
            runCurrent()
            assertEquals(SelfUpdatePhase.Failed(problem), r.state.phase)
        }
    }

    @Test fun aScheduledCheckOnAMeteredNetworkDoesNotDownload() = runTest {
        val r = rig()
        r.backend.unmetered = false
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.runScheduled()
        assertEquals(SelfUpdatePhase.Available, r.state.phase)
        assertEquals(1250L, r.state.latest)
        assertTrue(r.backend.downloads.isEmpty())
    }

    @Test fun checkNowDownloadsOnAnyNetwork() = runTest {
        val r = rig()
        r.backend.unmetered = false
        r.phone.foreground = true
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertEquals(listOf(1250L), r.backend.downloads)
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        assertEquals(manifest(1250), r.store.pending)
    }

    @Test fun downloadProgressIsPublishedInWholePercents() = runTest {
        val r = rig()
        r.phone.foreground = true
        r.backend.downloadGate = CompletableDeferred()
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertEquals(SelfUpdatePhase.Downloading(50), r.state.phase)
        assertFalse(r.state.canUpdateNow)
        r.backend.downloadGate!!.complete(Unit)
        runCurrent()
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
    }

    @Test fun aFailedDownloadIsDiscardedAndNamed() = runTest {
        val r = rig()
        r.backend.downloadResult = SelfUpdateProblem.HASH
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.HASH), r.state.phase)
        assertNull(r.store.pending)
        assertTrue(r.backend.files.isEmpty())
        assertFalse(r.state.canUpdateNow)
    }

    @Test fun theSameBuildIsNotDownloadedTwice() = runTest {
        val r = rig(pending = manifest(1250))
        r.phone.foreground = true
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertTrue(r.backend.downloads.isEmpty())
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
    }

    @Test fun aNewerReleaseReplacesAnOlderDownload() = runTest {
        val r = rig(pending = manifest(1250))
        r.phone.foreground = true
        r.backend.fetch = ManifestFetch.Found(manifest(1260))
        r.controller.checkNow()
        runCurrent()
        assertEquals(listOf(1260L), r.backend.downloads)
        assertEquals(manifest(1260), r.store.pending)
        assertEquals(setOf(1260L), r.backend.files)
    }

    @Test fun aNewerReleaseOnAMeteredNetworkDropsTheOlderDownload() = runTest {
        val r = rig(pending = manifest(1250))
        r.backend.unmetered = false
        r.backend.fetch = ManifestFetch.Found(manifest(1260))
        r.controller.runScheduled()
        assertEquals(SelfUpdatePhase.Available, r.state.phase)
        assertNull(r.store.pending)
        assertTrue(r.backend.files.isEmpty())
    }

    @Test fun thePanelChecksAtMostEveryTenMinutes() = runTest {
        val r = rig()
        r.backend.fetch = ManifestFetch.Found(manifest(1244))
        r.controller.panelShown()
        runCurrent()
        assertEquals(1, r.backend.fetches)
        r.clock[0] += SelfUpdatePolicy.PANEL_CHECK_INTERVAL_MS - 1
        r.controller.panelShown()
        runCurrent()
        assertEquals(1, r.backend.fetches)
        r.clock[0] += 1
        r.controller.panelShown()
        runCurrent()
        assertEquals(2, r.backend.fetches)
        r.controller.checkNow()
        runCurrent()
        assertEquals(3, r.backend.fetches)
    }

    @Test fun onlyOneOperationRunsAtATime() = runTest {
        val r = rig()
        r.backend.fetchGate = CompletableDeferred()
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        r.controller.checkNow()
        runCurrent()
        assertEquals(SelfUpdatePhase.Checking, r.state.phase)
        r.backend.fetchGate!!.complete(Unit)
        runCurrent()
        assertEquals(listOf(1250L), r.backend.downloads)
    }

    // --- Automatic install -------------------------------------------------------

    private fun TestScope.readyRig(configure: (FakeBackend, FakeStore, FakePhone) -> Unit = { _, _, _ -> }): Rig {
        val r = rig(configure = configure)
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        return r
    }

    @Test fun theJobInstallsWhenEveryConditionHolds() = runTest {
        val r = readyRig()
        r.controller.runScheduled()
        assertEquals(listOf(10), r.backend.committed)
        assertEquals(SelfUpdatePhase.Installing, r.state.phase)
    }

    @Test fun theJobHoldsWhileFlickIsOpen() = runTest {
        val r = readyRig { _, _, phone -> phone.foreground = true }
        r.controller.runScheduled()
        assertTrue(r.backend.staged.isEmpty())
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
    }

    @Test fun theJobHoldsDuringACastOrTvWork() = runTest {
        val r = readyRig { _, _, phone -> phone.busy = true }
        r.controller.runScheduled()
        assertTrue(r.backend.staged.isEmpty())
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        assertTrue(r.state.busy)
        assertFalse(r.state.canUpdateNow)
    }

    @Test fun theJobHoldsWithoutTheInstallGrantOrWithTheSwitchOff() = runTest {
        val r = readyRig { backend, _, _ -> backend.allowed = false }
        r.controller.runScheduled()
        assertTrue(r.backend.staged.isEmpty())
        assertFalse(r.state.installAllowed)

        val off = readyRig { _, store, _ -> store.autoInstall = false }
        off.controller.runScheduled()
        assertTrue(off.backend.staged.isEmpty())
        assertFalse(off.state.autoInstall)
    }

    @Test fun aHeldInstallIsTriedAgainAtTheNextJobRun() = runTest {
        val r = readyRig { _, _, phone -> phone.busy = true }
        r.controller.runScheduled()
        assertTrue(r.backend.staged.isEmpty())
        r.phone.busy = false
        r.controller.runScheduled()
        assertEquals(listOf(10), r.backend.committed)
        assertEquals(listOf(1250L), r.backend.downloads)
    }

    @Test fun aCastStartingWhileStagingAbandonsTheSession() = runTest {
        val r = readyRig()
        r.backend.onStage = { r.phone.busy = true }
        r.controller.runScheduled()
        assertEquals(listOf(10), r.backend.abandoned)
        assertTrue(r.backend.committed.isEmpty())
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        assertEquals(manifest(1250), r.store.pending)
    }

    @Test fun flickOpeningWhileStagingAbandonsAnAutomaticInstall() = runTest {
        val r = readyRig()
        r.backend.onStage = { r.phone.foreground = true }
        r.controller.runScheduled()
        assertEquals(listOf(10), r.backend.abandoned)
        assertTrue(r.backend.committed.isEmpty())
    }

    @Test fun aFailedVerificationDropsTheDownload() = runTest {
        val r = readyRig()
        r.backend.verifyResult = SelfUpdateProblem.SIGNATURE
        r.controller.runScheduled()
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.SIGNATURE), r.state.phase)
        assertNull(r.store.pending)
        assertTrue(r.backend.staged.isEmpty())
        assertTrue(r.backend.files.isEmpty())
    }

    @Test fun aStagingFailureKeepsTheDownloadForAnotherTry() = runTest {
        val r = readyRig()
        r.backend.stageFails = true
        r.controller.runScheduled()
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.INSTALL), r.state.phase)
        assertEquals(manifest(1250), r.store.pending)
        assertTrue(r.state.canUpdateNow)
    }

    // --- Update now ----------------------------------------------------------------

    @Test fun updateNowInstallsWithFlickOpen() = runTest {
        val r = rig(pending = manifest(1250))
        r.phone.foreground = true
        r.controller.updateNow()
        runCurrent()
        assertEquals(listOf(10), r.backend.committed)
    }

    @Test fun updateNowAsksAndroidEvenWithoutTheGrant() = runTest {
        val r = rig(pending = manifest(1250))
        r.backend.allowed = false
        r.controller.updateNow()
        runCurrent()
        assertEquals(listOf(10), r.backend.committed)
    }

    @Test fun updateNowIsRefusedDuringACastOrTvWork() = runTest {
        val r = rig(pending = manifest(1250))
        r.phone.busy = true
        r.controller.refresh()
        assertFalse(r.state.canUpdateNow)
        r.controller.updateNow()
        runCurrent()
        assertTrue(r.backend.staged.isEmpty())
    }

    @Test fun updateNowNeedsADownload() = runTest {
        val r = rig()
        r.controller.updateNow()
        runCurrent()
        assertTrue(r.backend.staged.isEmpty())
    }

    // --- Android's answers -----------------------------------------------------------

    @Test fun androidAskingForConfirmationShowsConfirm() = runTest {
        val r = readyRig()
        r.controller.runScheduled()
        r.controller.onInstallEvent(SelfInstallEvent.Confirming(10))
        assertEquals(SelfUpdatePhase.Confirm, r.state.phase)
        assertTrue(r.state.canUpdateNow)
    }

    @Test fun androidFailingTheInstallIsNamedAndRetryable() = runTest {
        val r = readyRig()
        r.controller.runScheduled()
        r.controller.onInstallEvent(SelfInstallEvent.Failed(10))
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.INSTALL), r.state.phase)
        assertTrue(r.state.canUpdateNow)
    }

    @Test fun thePanelDoesNotCheckOverACommittedInstall() = runTest {
        val r = readyRig()
        r.controller.runScheduled()
        val fetches = r.backend.fetches
        r.clock[0] += SelfUpdatePolicy.PANEL_CHECK_INTERVAL_MS
        r.controller.panelShown()
        runCurrent()
        assertEquals(fetches, r.backend.fetches)
        assertEquals(SelfUpdatePhase.Installing, r.state.phase)
        assertFalse(r.state.canUpdateNow)
    }

    @Test fun anAnswerForAnotherSessionIsIgnored() = runTest {
        val r = readyRig()
        r.controller.runScheduled()
        r.controller.onInstallEvent(SelfInstallEvent.Failed(99))
        assertEquals(SelfUpdatePhase.Installing, r.state.phase)
    }

    // --- The job's own cancellation ----------------------------------------------------

    @Test fun stoppingTheJobStopsADownload() = runTest {
        val r = readyRig()
        r.backend.downloadGate = CompletableDeferred()
        val run = launch { r.controller.runScheduled() }
        runCurrent()
        assertEquals(SelfUpdatePhase.Downloading(50), r.state.phase)
        run.cancel()
        runCurrent()
        assertEquals(SelfUpdatePhase.Idle, r.state.phase)
        assertNull(r.store.pending)
        r.backend.downloadGate!!.complete(Unit)
        runCurrent()
        assertTrue(r.backend.staged.isEmpty())
    }

    @Test fun autoInstallSwitchIsStored() = runTest {
        val r = rig()
        r.controller.setAutoInstall(false)
        assertFalse(r.store.autoInstall)
        assertFalse(r.state.autoInstall)
        r.controller.setAutoInstall(true)
        assertTrue(r.store.autoInstall)
    }
}

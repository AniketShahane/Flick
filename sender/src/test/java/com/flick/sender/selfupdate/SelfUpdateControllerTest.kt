package com.flick.sender.selfupdate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.flick.sender.util.UpdateResults

@OptIn(ExperimentalCoroutinesApi::class)
class SelfUpdateControllerTest {

    private fun manifest(code: Long, sha: String = "b".repeat(64)) =
        ReleaseManifest(code, "1.0.$code", "a".repeat(40), 1_000, sha, SIGNER)

    private class FakeBackend(override val runningVersionCode: Long) : SelfUpdateBackend {
        var fetch: ManifestFetch = ManifestFetch.NotPublished
        var fetchThrows: Throwable? = null
        var downloadThrows: Throwable? = null
        var signers: Set<String> = setOf(SIGNER)
        var allowedReads = 0
        val discardKeeps = mutableListOf<ReleaseManifest?>()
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
            fetchThrows?.let { throw it }
            return fetch
        }

        override suspend fun download(manifest: ReleaseManifest, onProgress: (bytes: Long) -> Unit): SelfUpdateProblem? {
            downloads += manifest.versionCode
            files.clear()
            onProgress(manifest.size / 2)
            downloadGate?.await()
            downloadThrows?.let { throw it }
            if (downloadResult == null) files += manifest.versionCode
            return downloadResult
        }

        override suspend fun hasDownload(manifest: ReleaseManifest) = manifest.versionCode in files

        override suspend fun verify(manifest: ReleaseManifest) = verifyResult

        override suspend fun installedSigners() = signers

        override suspend fun abandonStale(): Set<Int> {
            val open = staged.filterTo(HashSet()) { it !in abandoned }
            abandoned += open
            return open
        }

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
            discardKeeps += keep
            files.retainAll(setOfNotNull(keep?.versionCode))
        }

        override fun unmetered() = unmetered

        override fun installAllowed(): Boolean {
            allowedReads++
            return allowed
        }

        var readyNotices = 0
        var noticeShown = true

        override fun postReadyNotice(): Boolean {
            readyNotices++
            return noticeShown
        }
    }

    private class FakeStore : SelfUpdateStore {
        override var autoInstall = true
        override var pending: ReleaseManifest? = null
        override var rejected: RejectedBuild? = null
        override var readyNoticeFor: Long? = null
    }

    private class FakePhone : SelfUpdatePhone {
        var busy = false
        var foreground = false
        var tvInUse = false
        override fun busy() = busy
        override fun tvInUse() = tvInUse
        override fun foreground() = foreground
    }

    private class Rig(
        val backend: FakeBackend,
        val store: FakeStore,
        val phone: FakePhone,
        val controller: SelfUpdateController,
        val clock: LongArray,
        val logs: MutableList<String>,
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
        val logs = mutableListOf<String>()
        val controller = SelfUpdateController(this, backend, store, phone, clock = { clock[0] }, log = { logs += it })
        runCurrent()
        return Rig(backend, store, phone, controller, clock, logs)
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

    @Test fun checkNowOnAMeteredNetworkOffersTheDownloadWithItsSize() = runTest {
        val r = rig()
        r.backend.unmetered = false
        r.phone.foreground = true
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertTrue(r.backend.downloads.isEmpty())
        assertEquals(SelfUpdatePhase.Available, r.state.phase)
        assertEquals(1_000L, r.state.downloadSize)
        r.controller.downloadNow()
        runCurrent()
        assertEquals(listOf(1250L), r.backend.downloads)
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        assertEquals(manifest(1250), r.store.pending)
        assertNull(r.state.downloadSize)
    }

    @Test fun checkNowDownloadsOnAnUnmeteredNetwork() = runTest {
        val r = rig()
        r.phone.foreground = true
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertEquals(listOf(1250L), r.backend.downloads)
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
    }

    @Test fun noDownloadIsOfferedOutsideAvailable() = runTest {
        val r = rig(running = 1250)
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertNull(r.state.downloadSize)
        r.controller.downloadNow()
        runCurrent()
        assertTrue(r.backend.downloads.isEmpty())
    }

    @Test fun automaticChecksDoNotDownloadWhileTheTvUsesThePhone() = runTest {
        val r = rig()
        r.phone.tvInUse = true
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.runScheduled()
        assertEquals(SelfUpdatePhase.Available, r.state.phase)
        r.controller.panelShown()
        runCurrent()
        assertEquals(SelfUpdatePhase.Available, r.state.phase)
        assertTrue(r.backend.downloads.isEmpty())
        r.controller.checkNow()
        runCurrent()
        assertEquals(listOf(1250L), r.backend.downloads)
    }

    @Test fun automaticChecksDoNotDownloadDuringACast() = runTest {
        val r = rig()
        r.phone.busy = true
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.runScheduled()
        assertEquals(SelfUpdatePhase.Available, r.state.phase)
        assertTrue(r.backend.downloads.isEmpty())
    }

    // --- Signed with another key ------------------------------------------------

    @Test fun aBuildSignedWithAnotherKeyIsNeverDownloaded() = runTest {
        val r = rig(pending = manifest(1250))
        r.backend.signers = setOf("d".repeat(64))
        r.backend.fetch = ManifestFetch.Found(manifest(1260))
        r.controller.runScheduled()
        r.controller.checkNow()
        runCurrent()
        assertEquals(SelfUpdatePhase.SignedDifferently, r.state.phase)
        assertTrue(r.backend.downloads.isEmpty())
        assertNull(r.store.pending)
        assertTrue(r.backend.files.isEmpty())
        assertFalse(r.state.canUpdateNow)
        assertNull(r.state.downloadSize)
        assertEquals(1, r.logs.count { it.startsWith("signed differently") })
    }

    @Test fun anInstalledCopyWithSeveralSignersIsSignedDifferently() = runTest {
        val r = rig()
        r.backend.signers = setOf(SIGNER, "d".repeat(64))
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertEquals(SelfUpdatePhase.SignedDifferently, r.state.phase)
    }

    @Test fun unknownInstalledSignersLeaveTheDecisionToVerification() = runTest {
        val r = rig()
        r.phone.foreground = true
        r.backend.signers = emptySet()
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.checkNow()
        runCurrent()
        assertEquals(listOf(1250L), r.backend.downloads)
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

    @Test fun theJobHoldsWhileTheTvUsesThePhoneButUpdateNowStillWorks() = runTest {
        val r = rig(pending = manifest(1250))
        r.phone.tvInUse = true
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.controller.runScheduled()
        assertTrue(r.backend.staged.isEmpty())
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        assertTrue(r.state.tvInUse)
        assertTrue(r.state.canUpdateNow)
    }

    @Test fun theTvStartingToUseThePhoneWhileStagingAbandonsAnAutomaticInstall() = runTest {
        val r = readyRig()
        r.backend.onStage = { r.phone.tvInUse = true }
        r.controller.runScheduled()
        assertEquals(listOf(10), r.backend.abandoned)
        assertTrue(r.backend.committed.isEmpty())
    }

    @Test fun theJobHoldsDuringACastOrTvWork() = runTest {
        val r = rig(pending = manifest(1250))
        r.phone.busy = true
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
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

    @Test fun verificationRunsRightAfterTheDownloadBeforeReady() = runTest {
        val r = rig()
        r.phone.foreground = true
        r.backend.verifyResult = SelfUpdateProblem.PACKAGE
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        val phases = mutableListOf<SelfUpdatePhase>()
        val watch = launch { r.controller.state.collect { phases += it.phase } }
        r.controller.checkNow()
        runCurrent()
        watch.cancel()
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.PACKAGE), r.state.phase)
        assertFalse(SelfUpdatePhase.Ready in phases)
        assertFalse(r.state.canUpdateNow)
    }

    @Test fun aRejectedBuildIsNotDownloadedAgainByAutomaticChecks() = runTest {
        val r = readyRig()
        r.backend.verifyResult = SelfUpdateProblem.SIGNATURE
        r.controller.runScheduled()
        assertEquals(RejectedBuild(1250, "b".repeat(64), SelfUpdateProblem.SIGNATURE), r.store.rejected)
        r.backend.verifyResult = null
        r.controller.runScheduled()
        r.clock[0] += SelfUpdatePolicy.PANEL_CHECK_INTERVAL_MS
        r.controller.panelShown()
        runCurrent()
        assertEquals(listOf(1250L), r.backend.downloads)
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.SIGNATURE), r.state.phase)

        r.phone.foreground = true
        r.controller.checkNow()
        runCurrent()
        assertEquals(listOf(1250L, 1250L), r.backend.downloads)
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        assertNull(r.store.rejected)
    }

    @Test fun aRejectionHoldsOnlyThoseExactBytes() = runTest {
        val r = readyRig { _, store, _ ->
            store.rejected = RejectedBuild(1250, "e".repeat(64), SelfUpdateProblem.VERSION)
        }
        r.controller.runScheduled()
        assertEquals(listOf(1250L), r.backend.downloads)
    }

    @Test fun aDamagedDownloadIsNotRemembered() = runTest {
        val r = readyRig()
        r.backend.downloadResult = SelfUpdateProblem.HASH
        r.controller.runScheduled()
        assertNull(r.store.rejected)
        r.backend.downloadResult = null
        r.controller.runScheduled()
        assertEquals(listOf(1250L, 1250L), r.backend.downloads)
    }

    @Test fun aRejectionForAnInstalledBuildIsForgottenOnRestart() = runTest {
        val r = rig(running = 1250) { _, store, _ ->
            store.rejected = RejectedBuild(1250, "b".repeat(64), SelfUpdateProblem.SIGNATURE)
        }
        assertNull(r.store.rejected)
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

    @Test fun noCheckRestagesACommittedInstall() = runTest {
        val r = readyRig()
        r.controller.runScheduled()
        val fetches = r.backend.fetches
        r.controller.checkNow()
        runCurrent()
        r.controller.runScheduled()
        assertEquals(fetches, r.backend.fetches)
        assertEquals(listOf(10), r.backend.staged)
        assertEquals(SelfUpdatePhase.Installing, r.state.phase)
    }

    @Test fun castsAreHeldOnlyWhileInstalling() = runTest {
        val r = readyRig { _, _, phone -> phone.foreground = true }
        r.controller.runScheduled()
        assertFalse(r.controller.holdsCasts())
        r.controller.updateNow()
        runCurrent()
        assertTrue(r.controller.holdsCasts())
        r.controller.onInstallEvent(SelfInstallEvent.Failed(10))
        assertFalse(r.controller.holdsCasts())
    }

    @Test fun theAbandonedSessionsLateFailureDoesNotEndTheNewInstall() = runTest {
        val r = readyRig()
        r.controller.runScheduled()
        r.controller.onInstallEvent(SelfInstallEvent.Confirming(10))
        assertEquals(SelfUpdatePhase.Confirm, r.state.phase)
        r.controller.updateNow()
        runCurrent()
        assertEquals(listOf(10, 11), r.backend.staged)
        assertEquals(listOf(10, 11), r.backend.committed)
        assertTrue(10 in r.backend.abandoned)
        r.controller.onInstallEvent(SelfInstallEvent.Failed(10))
        assertEquals(SelfUpdatePhase.Installing, r.state.phase)
        r.controller.onInstallEvent(SelfInstallEvent.Failed(11))
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.INSTALL), r.state.phase)
    }

    @Test fun anAnswerForAnotherSessionIsIgnored() = runTest {
        val r = readyRig()
        r.controller.runScheduled()
        r.controller.onInstallEvent(SelfInstallEvent.Failed(99))
        assertEquals(SelfUpdatePhase.Installing, r.state.phase)
    }

    // --- A commit Android never answers -------------------------------------------------

    @Test fun anUnansweredCommitIsAbandonedAfterTheWatchdogAndReleasesCasts() = runTest {
        val r = readyRig { _, _, phone -> phone.foreground = true }
        r.controller.runScheduled()
        r.controller.updateNow()
        runCurrent()
        assertEquals(listOf(10), r.backend.committed)
        assertTrue(r.controller.holdsCasts())

        advanceTimeBy(SelfUpdateController.INSTALL_WATCHDOG_MS - 1)
        runCurrent()
        assertEquals(SelfUpdatePhase.Installing, r.state.phase)
        assertTrue(r.controller.holdsCasts())
        assertTrue(r.backend.abandoned.isEmpty())

        advanceTimeBy(2)
        runCurrent()
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.INSTALL), r.state.phase)
        assertFalse(r.controller.holdsCasts())
        assertEquals(listOf(10), r.backend.abandoned)
        assertTrue("the download stays for another try", r.state.canUpdateNow)

        // Its late answer is ignored like any abandoned session's.
        r.controller.onInstallEvent(SelfInstallEvent.Confirming(10))
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.INSTALL), r.state.phase)
    }

    @Test fun acceptsRefusesAbandonedSessionsSoTheReceiverShowsNothingForThem() = runTest {
        val r = readyRig()
        assertTrue("nothing committed yet", r.controller.accepts(10))
        r.controller.runScheduled()
        assertTrue(r.controller.accepts(10))
        assertTrue("an answer without a session id", r.controller.accepts(-1))
        assertFalse("another session", r.controller.accepts(99))

        advanceTimeBy(SelfUpdateController.INSTALL_WATCHDOG_MS + 1)
        runCurrent()
        assertEquals(listOf(10), r.backend.abandoned)
        assertFalse("the watchdog abandoned it", r.controller.accepts(10))

        r.controller.updateNow()
        runCurrent()
        assertEquals(listOf(10, 11), r.backend.committed)
        assertTrue(r.controller.accepts(11))
        assertFalse(r.controller.accepts(10))
    }

    @Test fun theWatchdogLeavesAnAnsweredOrNewerInstallAlone() = runTest {
        val r = readyRig()
        r.controller.runScheduled()
        r.controller.onInstallEvent(SelfInstallEvent.Confirming(10))
        advanceTimeBy(SelfUpdateController.INSTALL_WATCHDOG_MS + 1)
        runCurrent()
        assertEquals(SelfUpdatePhase.Confirm, r.state.phase)
        assertTrue(r.backend.abandoned.isEmpty())

        // A second commit gets its own full window.
        advanceTimeBy(1)
        r.controller.updateNow()
        runCurrent()
        assertEquals(listOf(10, 11), r.backend.committed)
        advanceTimeBy(SelfUpdateController.INSTALL_WATCHDOG_MS - 1)
        runCurrent()
        assertEquals(SelfUpdatePhase.Installing, r.state.phase)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.INSTALL), r.state.phase)
        assertTrue(11 in r.backend.abandoned)
    }

    // --- The "update is ready" notice --------------------------------------------------

    @Test fun aBuildHeldForTheInstallGrantIsAnnouncedOncePerBuild() = runTest {
        val r = readyRig { backend, _, _ -> backend.allowed = false }
        r.controller.runScheduled()
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        assertEquals(1, r.backend.readyNotices)
        assertEquals(1250L, r.store.readyNoticeFor)

        r.controller.runScheduled()
        r.controller.runScheduled()
        assertEquals("not again for the same build", 1, r.backend.readyNotices)

        r.backend.fetch = ManifestFetch.Found(manifest(1260))
        r.controller.runScheduled()
        assertEquals(listOf(1250L, 1260L), r.backend.downloads)
        assertEquals("a new build is announced", 2, r.backend.readyNotices)
        assertEquals(1260L, r.store.readyNoticeFor)
    }

    @Test fun aNoticeThatCouldNotBeShownIsTriedAgain() = runTest {
        val r = readyRig { backend, _, _ ->
            backend.allowed = false
            backend.noticeShown = false
        }
        r.controller.runScheduled()
        assertNull(r.store.readyNoticeFor)
        r.backend.noticeShown = true
        r.controller.runScheduled()
        assertEquals(2, r.backend.readyNotices)
        assertEquals(1250L, r.store.readyNoticeFor)
    }

    private fun TestScope.downloadedRig(configure: (FakeBackend, FakeStore, FakePhone) -> Unit): Rig {
        val r = rig(pending = manifest(1250), configure = configure)
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        return r
    }

    @Test fun aBusyPhoneWithTheGrantPostsNoNoticeAndInstallsNothing() = runTest {
        val r = downloadedRig { _, _, phone -> phone.busy = true }
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        r.controller.runScheduled()
        assertEquals(SelfUpdatePhase.Ready, r.state.phase)
        assertTrue(r.backend.staged.isEmpty())
        assertEquals(0, r.backend.readyNotices)
        assertNull(r.store.readyNoticeFor)
    }

    @Test fun aBusyPhoneMissingTheGrantStillPostsTheNoticeBecauseItIsAboutTheGrant() = runTest {
        val r = downloadedRig { backend, _, phone ->
            backend.allowed = false
            phone.busy = true
        }
        r.controller.runScheduled()
        assertTrue(r.backend.staged.isEmpty())
        assertEquals(1, r.backend.readyNotices)
        assertEquals(1250L, r.store.readyNoticeFor)
    }

    @Test fun theSwitchOffOrFlickOpenPostNoNotice() = runTest {
        val off = readyRig { backend, store, _ ->
            backend.allowed = false
            store.autoInstall = false
        }
        off.controller.runScheduled()
        val open = readyRig { backend, _, phone ->
            backend.allowed = false
            phone.foreground = true
        }
        open.controller.runScheduled()
        assertEquals(SelfUpdatePhase.Ready, off.state.phase)
        assertEquals(SelfUpdatePhase.Ready, open.state.phase)
        assertEquals(0, off.backend.readyNotices + open.backend.readyNotices)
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

    @Test fun aCancelledCallInAnOperationNobodyCancelledEndsAsAFailure() = runTest {
        val r = rig()
        r.backend.fetchThrows = kotlinx.coroutines.CancellationException("call cancelled")
        r.controller.checkNow()
        runCurrent()
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.NETWORK), r.state.phase)

        r.backend.fetchThrows = null
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.backend.downloadThrows = kotlinx.coroutines.CancellationException("call cancelled")
        r.controller.checkNow()
        runCurrent()
        assertEquals(SelfUpdatePhase.Failed(SelfUpdateProblem.DOWNLOAD), r.state.phase)
        assertNull(r.store.pending)
        r.backend.downloadThrows = null
        r.controller.checkNow()
        runCurrent()
        assertEquals(listOf(1250L, 1250L), r.backend.downloads)
    }

    @Test fun theInstallGrantIsReadOnResumeAndNotOnEveryUpdate() = runTest {
        val r = rig()
        r.backend.downloadGate = CompletableDeferred()
        r.backend.fetch = ManifestFetch.Found(manifest(1250))
        r.phone.foreground = true
        r.controller.checkNow()
        runCurrent()
        val reads = r.backend.allowedReads
        r.controller.refresh()
        r.controller.refresh()
        assertEquals(reads, r.backend.allowedReads)
        r.backend.allowed = false
        r.controller.refresh()
        assertTrue(r.state.installAllowed)
        r.controller.onForeground()
        assertFalse(r.state.installAllowed)
        r.backend.downloadGate!!.complete(Unit)
        runCurrent()
    }

    @Test fun aRestartWithAPendingBuildKeepsItsFileAndNotice() = runTest {
        val r = rig(pending = manifest(1250))
        assertEquals(listOf<ReleaseManifest?>(manifest(1250)), r.backend.discardKeeps)
    }

    @Test fun autoInstallSwitchIsStored() = runTest {
        val r = rig()
        r.controller.setAutoInstall(false)
        assertFalse(r.store.autoInstall)
        assertFalse(r.state.autoInstall)
        r.controller.setAutoInstall(true)
        assertTrue(r.store.autoInstall)
    }

    // --- update_result -----------------------------------------------------------------

    private suspend fun TestScope.results(block: suspend TestScope.() -> Unit): List<Map<String, Any?>> {
        val lines = mutableListOf<Map<String, Any?>>()
        val original = UpdateResults.sink
        UpdateResults.sink = { event, fields ->
            assertEquals(UpdateResults.EVENT, event)
            lines += fields.toMap()
        }
        try {
            block()
        } finally {
            UpdateResults.sink = original
        }
        return lines
    }

    @Test fun eachFinishedOrFailedStepRecordsOneResult() = runTest {
        val lines = results {
            val r = rig()
            r.backend.fetch = ManifestFetch.Unreachable
            r.controller.checkNow()
            runCurrent()
            r.backend.fetch = ManifestFetch.Found(manifest(1250))
            r.backend.downloadResult = SelfUpdateProblem.HASH
            r.controller.checkNow()
            runCurrent()
        }
        assertEquals(
            listOf(
                mapOf("kind" to "phone_self", "step" to "check", "result" to "fail", "from_code" to 1244L, "to_code" to -1L, "cause" to "network"),
                mapOf("kind" to "phone_self", "step" to "download", "result" to "fail", "from_code" to 1244L, "to_code" to 1250L, "cause" to "hash"),
            ),
            lines,
        )
    }

    @Test fun anInstallIsCommittedThenFinishedByTheNextProcess() = runTest {
        val lines = results {
            val r = readyRig()
            r.controller.runScheduled()
            runCurrent()
            r.controller.onInstallEvent(SelfInstallEvent.Failed(10))
            rig(running = 1250, pending = manifest(1250))
        }
        assertEquals(
            listOf("download" to "ok", "install" to "committed", "install" to "fail", "install" to "ok"),
            lines.map { it["step"] to it["result"] },
        )
        assertEquals(1250L, lines.last()["to_code"])
    }

    @Test fun aRunningBuildNewerThanTheDownloadIsNotItsInstall() = runTest {
        val lines = results { rig(running = 1260, pending = manifest(1250)) }
        assertEquals(listOf("superseded"), lines.map { it["result"] })
        assertEquals(1250L, lines.single()["to_code"])
        assertEquals(1260L, lines.single()["running_code"])
    }

    @Test fun anUpToDateCheckSaysSoOnce() = runTest {
        val lines = results {
            val r = rig(running = 1250)
            r.backend.fetch = ManifestFetch.Found(manifest(1250))
            r.controller.checkNow()
            runCurrent()
        }
        assertEquals(listOf("none"), lines.map { it["result"] })
        assertEquals("up_to_date", lines.single()["cause"])
        assertEquals("manual", lines.single()["trigger"])
    }

    private companion object {
        val SIGNER = "c".repeat(64)
    }
}

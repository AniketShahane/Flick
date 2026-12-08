package com.flick.sender.selfupdate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfUpdatePolicyTest {

    @Test fun autoInstallNeedsEveryConditionAndNamesTheFirstMissing() {
        assertNull(SelfUpdatePolicy.autoInstallHold(autoInstall = true, installAllowed = true, busy = false, foreground = false))
        assertEquals(AutoInstallHold.OFF, SelfUpdatePolicy.autoInstallHold(false, false, true, true))
        assertEquals(AutoInstallHold.NOT_ALLOWED, SelfUpdatePolicy.autoInstallHold(true, false, true, true))
        assertEquals(AutoInstallHold.BUSY, SelfUpdatePolicy.autoInstallHold(true, true, true, true))
        assertEquals(AutoInstallHold.FOREGROUND, SelfUpdatePolicy.autoInstallHold(true, true, false, true))
    }

    @Test fun manualInstallIsStoppedOnlyByBusy() {
        assertTrue(SelfUpdatePolicy.manualInstallAllowed(busy = false))
        assertFalse(SelfUpdatePolicy.manualInstallAllowed(busy = true))
    }

    @Test fun nothingDownloadsByItselfOnAMeteredNetwork() {
        for (trigger in SelfUpdateTrigger.entries) {
            assertFalse(SelfUpdatePolicy.mayDownload(trigger, unmetered = false, busy = false))
            assertTrue(SelfUpdatePolicy.mayDownload(trigger, unmetered = true, busy = false))
        }
    }

    @Test fun onlyCheckNowDownloadsWhileBusy() {
        assertTrue(SelfUpdatePolicy.mayDownload(SelfUpdateTrigger.MANUAL, unmetered = true, busy = true))
        assertFalse(SelfUpdatePolicy.mayDownload(SelfUpdateTrigger.PANEL, unmetered = true, busy = true))
        assertFalse(SelfUpdatePolicy.mayDownload(SelfUpdateTrigger.SCHEDULED, unmetered = true, busy = true))
    }

    @Test fun onlyFailuresARedownloadWouldRepeatAreRemembered() {
        val lasting = setOf(SelfUpdateProblem.PARSE, SelfUpdateProblem.PACKAGE, SelfUpdateProblem.SIGNATURE, SelfUpdateProblem.VERSION)
        for (problem in SelfUpdateProblem.entries) assertEquals(problem.name, problem in lasting, SelfUpdatePolicy.rejects(problem))
    }

    @Test fun automaticChecksSkipTheRejectedBytesOnly() {
        val rejected = RejectedBuild(1250, "b".repeat(64), SelfUpdateProblem.SIGNATURE)
        assertTrue(SelfUpdatePolicy.skipsRejected(SelfUpdateTrigger.SCHEDULED, rejected, manifest))
        assertTrue(SelfUpdatePolicy.skipsRejected(SelfUpdateTrigger.PANEL, rejected, manifest))
        assertFalse(SelfUpdatePolicy.skipsRejected(SelfUpdateTrigger.MANUAL, rejected, manifest))
        assertFalse(SelfUpdatePolicy.skipsRejected(SelfUpdateTrigger.SCHEDULED, null, manifest))
        assertFalse(SelfUpdatePolicy.skipsRejected(SelfUpdateTrigger.SCHEDULED, rejected.copy(versionCode = 1251), manifest))
        assertFalse(SelfUpdatePolicy.skipsRejected(SelfUpdateTrigger.SCHEDULED, rejected.copy(sha256 = "d".repeat(64)), manifest))
    }

    @Test fun signedDifferentlyNeedsAKnownInstalledSignerThatIsNotTheManifestsAlone() {
        val signer = "c".repeat(64)
        assertFalse(SelfUpdateVerification.signedDifferently(signer, setOf(signer)))
        assertTrue(SelfUpdateVerification.signedDifferently(signer, setOf("d".repeat(64))))
        assertTrue(SelfUpdateVerification.signedDifferently(signer, setOf(signer, "d".repeat(64))))
        assertFalse(SelfUpdateVerification.signedDifferently(signer, emptySet()))
    }

    @Test fun panelChecksAtMostEveryTenMinutes() {
        val ten = SelfUpdatePolicy.PANEL_CHECK_INTERVAL_MS
        assertTrue(SelfUpdatePolicy.panelCheckDue(null, 5))
        assertFalse(SelfUpdatePolicy.panelCheckDue(1_000, 1_000))
        assertFalse(SelfUpdatePolicy.panelCheckDue(1_000, 1_000 + ten - 1))
        assertTrue(SelfUpdatePolicy.panelCheckDue(1_000, 1_000 + ten))
        // A clock that went backwards cannot hold checks off forever.
        assertTrue(SelfUpdatePolicy.panelCheckDue(1_000, 500))
    }

    @Test fun storageNeedsTwoCopiesAndHeadroom() {
        assertEquals(2 * 100L + 64L * 1024 * 1024, SelfUpdatePolicy.storageNeeded(100))
    }

    private val manifest = ReleaseManifest(1250, "1.0.1250", "a".repeat(40), 1_000, "b".repeat(64), "c".repeat(64))
    private val signers = setOf("c".repeat(64))
    private val running = RunningFacts("com.flick.sender", 1244, signers)
    private val good = ArchiveFacts("com.flick.sender", 1250, signers)

    private fun verify(
        size: Long = 1_000,
        sha: String? = "b".repeat(64),
        running: RunningFacts = this.running,
        archive: ArchiveFacts? = good,
        onInspect: () -> Unit = {},
    ) = SelfUpdateVerification.verify(manifest, size, sha, running) { onInspect(); archive }

    @Test fun aMatchingNewerBuildSignedTheSameWayPasses() {
        assertNull(verify())
    }

    @Test fun theHashIsCheckedBeforeAndroidReadsTheFile() {
        var inspected = false
        assertEquals(SelfUpdateProblem.HASH, verify(sha = "d".repeat(64)) { inspected = true })
        assertEquals(SelfUpdateProblem.HASH, verify(size = 999) { inspected = true })
        assertEquals(SelfUpdateProblem.HASH, verify(sha = null) { inspected = true })
        assertFalse(inspected)
    }

    @Test fun anUnreadableArchiveOrOneWithoutCertificatesFails() {
        assertEquals(SelfUpdateProblem.PARSE, verify(archive = null))
        assertEquals(SelfUpdateProblem.PARSE, verify(archive = good.copy(certificateDigests = emptySet())))
    }

    @Test fun anotherPackageFails() {
        assertEquals(SelfUpdateProblem.PACKAGE, verify(archive = good.copy(packageName = "com.flick.receiver")))
    }

    @Test fun signerSetsMustBeEqualAndKnown() {
        assertEquals(SelfUpdateProblem.SIGNATURE, verify(archive = good.copy(certificateDigests = setOf("e".repeat(64)))))
        assertEquals(SelfUpdateProblem.SIGNATURE, verify(archive = good.copy(certificateDigests = signers + "e".repeat(64))))
        assertEquals(SelfUpdateProblem.SIGNATURE, verify(running = running.copy(certificateDigests = emptySet())))
        assertFalse(SelfUpdateVerification.sameSigners(emptySet(), emptySet()))
        assertTrue(SelfUpdateVerification.sameSigners(setOf("a", "b"), setOf("b", "a")))
    }

    @Test fun theArchiveMustBeTheAnnouncedBuildAndNewer() {
        assertEquals(SelfUpdateProblem.VERSION, verify(archive = good.copy(versionCode = 1251)))
        assertEquals(SelfUpdateProblem.VERSION, verify(running = running.copy(versionCode = 1250)))
        assertEquals(SelfUpdateProblem.VERSION, verify(running = running.copy(versionCode = 1300)))
    }

    @Test fun theReadyNoticeIsDueOnlyForAMissingGrantWithFlickClosedAndOncePerBuild() {
        assertTrue(SelfUpdatePolicy.readyNoticeDue(AutoInstallHold.NOT_ALLOWED, foreground = false, noticedFor = null, versionCode = 1250))
        assertTrue(SelfUpdatePolicy.readyNoticeDue(AutoInstallHold.NOT_ALLOWED, false, 1244, 1250))
        assertFalse(SelfUpdatePolicy.readyNoticeDue(AutoInstallHold.NOT_ALLOWED, false, 1250, 1250))
        assertFalse(SelfUpdatePolicy.readyNoticeDue(AutoInstallHold.NOT_ALLOWED, true, null, 1250))
        for (other in listOf(null, AutoInstallHold.OFF, AutoInstallHold.BUSY, AutoInstallHold.FOREGROUND)) {
            assertFalse(other.toString(), SelfUpdatePolicy.readyNoticeDue(other, false, null, 1250))
        }
    }
}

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

    @Test fun onlyAPersonMayDownloadOnAMeteredNetwork() {
        assertTrue(SelfUpdatePolicy.mayDownload(SelfUpdateTrigger.MANUAL, unmetered = false))
        assertFalse(SelfUpdatePolicy.mayDownload(SelfUpdateTrigger.PANEL, unmetered = false))
        assertFalse(SelfUpdatePolicy.mayDownload(SelfUpdateTrigger.SCHEDULED, unmetered = false))
        for (trigger in SelfUpdateTrigger.entries) assertTrue(SelfUpdatePolicy.mayDownload(trigger, unmetered = true))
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

    private val manifest = ReleaseManifest(1250, "1.0.1250", "a".repeat(40), 1_000, "b".repeat(64))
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
}

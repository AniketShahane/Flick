package com.flick.sender.tvsetup

import com.flick.sender.tvsetup.TvSetupCommands as C
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TvSetupCommandsTest {

    @Test fun commandsAreExactlyTheFixedSet() {
        assertEquals("cmd package list packages --show-versioncode com.flick.receiver", C.INSTALLED_VERSION)
        assertEquals("cmd package install -r -S 123456789012", C.install(123_456_789_012L))
        assertEquals("cmd package uninstall com.flick.receiver", C.UNINSTALL)
        assertEquals("appops set com.flick.receiver REQUEST_INSTALL_PACKAGES allow", C.ALLOW_INSTALL_PACKAGES)
        assertEquals("appops set com.flick.receiver SYSTEM_ALERT_WINDOW allow", C.ALLOW_OVERLAY)
        assertEquals("appops get com.flick.receiver REQUEST_INSTALL_PACKAGES", C.GET_INSTALL_PACKAGES)
        assertEquals("appops get com.flick.receiver SYSTEM_ALERT_WINDOW", C.GET_OVERLAY)
        assertEquals("am start -n com.flick.receiver/.MainActivity", C.OPEN_FLICK)
        assertEquals("settings put global adb_wifi_enabled 0", C.DISABLE_WIRELESS_DEBUGGING)
    }

    @Test fun installRefusesNonPositiveSizes() {
        for (size in listOf(0L, -1L, Long.MIN_VALUE)) {
            try {
                C.install(size)
                fail("accepted $size")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun installedVersionReadsOnlyTheExactPackage() {
        assertEquals(42L, C.parseInstalledVersion("package:com.flick.receiver versionCode:42\n"))
        assertEquals(
            7L,
            C.parseInstalledVersion(
                "package:com.flick.receiver.debug versionCode:99\r\npackage:com.flick.receiver versionCode:7\r\n",
            ),
        )
        assertNull(C.parseInstalledVersion("package:com.flick.receiver.debug versionCode:99\n"))
        assertNull(C.parseInstalledVersion(""))
        assertNull(C.parseInstalledVersion("package:com.flick.receiverx versionCode:3"))
        assertNull(C.parseInstalledVersion("xpackage:com.flick.receiver versionCode:3"))
        assertNull(C.parseInstalledVersion("package:com.flick.receiver versionCode:3 extra"))
        assertNull(C.parseInstalledVersion("package:com.flick.receiver versionCode:-3"))
        assertNull(C.parseInstalledVersion("package:com.flick.receiver versionCode:99999999999999999999"))
        assertNull(C.parseInstalledVersion("package:comXflickXreceiver versionCode:3"))
        assertEquals(Long.MAX_VALUE, C.parseInstalledVersion("package:com.flick.receiver versionCode:${Long.MAX_VALUE}"))
        assertNull(C.parseInstalledVersion("garbage\u0000".repeat(100_000)))
    }

    @Test fun installResultsMapToTypedOutcomes() {
        assertEquals(InstallResult.Installed, C.parseInstall("Success\n"))
        assertEquals(InstallResult.Installed, C.parseInstall("Performing Streamed Install\r\nSuccess\r\n"))
        assertEquals(
            InstallResult.TvNewer,
            C.parseInstall("Failure [INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected: Update version code 3 is older than current 4]\n"),
        )
        assertEquals(
            InstallResult.SignedDifferently,
            C.parseInstall("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package com.flick.receiver signatures do not match newer version; ignoring!]"),
        )
        assertEquals(InstallResult.NoSpace, C.parseInstall("Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]"))
        assertEquals(
            InstallResult.Failed("INSTALL_PARSE_FAILED_NOT_APK"),
            C.parseInstall("Failure [INSTALL_PARSE_FAILED_NOT_APK: Failed to parse /data/app/vmdl.tmp/base.apk]"),
        )
        assertEquals(InstallResult.Failed("INSTALL_FAILED_ABORTED"), C.parseInstall("Failure [INSTALL_FAILED_ABORTED]"))
    }

    @Test fun hostileInstallOutputNeverLeaksPeerText() {
        val hostile = listOf(
            "",
            "Successful? no",
            "Success!",
            "Error: java.lang.IllegalArgumentException",
            "Failure [lowercase_code]",
            "Failure [INSTALL_FAILED_<script>]",
            "Failure [" + "A".repeat(65) + "]",
            "Failure [SOME_PEER_TOKEN]",
            "Failure [INSTALL_]",
            "Failure [INSTALL_" + "A".repeat(57) + "]",
            "Failure [-110]",
            "Failure INSTALL_FAILED_ABORTED",
            "Exception occurred while executing 'install':\njava.lang.SecurityException: Failure [x]",
            "x".repeat(1_000_000),
        )
        for (output in hostile) {
            val result = C.parseInstall(output)
            assertEquals(output.take(40), InstallResult.Failed("unknown"), result)
        }
        // Text after the code never ends up in the token.
        assertEquals(InstallResult.Failed("INSTALL_X"), C.parseInstall("Failure [INSTALL_X evil text]"))
    }

    @Test fun uninstallNeedsASuccessLine() {
        assertTrue(C.parseUninstall("Success\n"))
        assertFalse(C.parseUninstall("Failure [DELETE_FAILED_INTERNAL_ERROR]\n"))
        assertFalse(C.parseUninstall("NotSuccess\n"))
        assertFalse(C.parseUninstall(""))
    }

    @Test fun appOpsReadBackIsStrict() {
        val op = C.OP_INSTALL_PACKAGES
        assertTrue(C.parseAppOpAllowed("REQUEST_INSTALL_PACKAGES: allow\n", op))
        assertTrue(C.parseAppOpAllowed("REQUEST_INSTALL_PACKAGES: allow; time=+1m2s ago\n", op))
        assertTrue(C.parseAppOpAllowed("Uid mode: REQUEST_INSTALL_PACKAGES: default\nREQUEST_INSTALL_PACKAGES: allow\n", op))
        assertFalse(C.parseAppOpAllowed("REQUEST_INSTALL_PACKAGES: default\n", op))
        assertFalse(C.parseAppOpAllowed("REQUEST_INSTALL_PACKAGES: deny\n", op))
        assertFalse(C.parseAppOpAllowed("REQUEST_INSTALL_PACKAGES: allowance\n", op))
        assertFalse(C.parseAppOpAllowed("SYSTEM_ALERT_WINDOW: allow\n", op))
        assertFalse(C.parseAppOpAllowed("No operations.\n", op))
        assertFalse(C.parseAppOpAllowed("Error: Unknown operation string: REQUEST_INSTALL_PACKAGES: allow?", op))
        assertTrue(C.parseAppOpAllowed("SYSTEM_ALERT_WINDOW: allow\n", C.OP_OVERLAY))
    }

    @Test fun aUidLevelRefusalOverridesAPackageAllow() {
        val op = C.OP_INSTALL_PACKAGES
        // Android 14 prints the uid mode first, then the package mode with its access times.
        for (mode in listOf("deny", "ignore", "errored")) {
            assertFalse(mode, C.parseAppOpAllowed("Uid mode: REQUEST_INSTALL_PACKAGES: $mode\nREQUEST_INSTALL_PACKAGES: allow; time=+3m12s ago\n", op))
            assertFalse(mode, C.parseAppOpAllowed("REQUEST_INSTALL_PACKAGES: allow\nUid mode: REQUEST_INSTALL_PACKAGES: $mode\n", op))
            assertFalse(mode, C.parseAppOpAllowed("Uid mode: REQUEST_INSTALL_PACKAGES: allow\nREQUEST_INSTALL_PACKAGES: $mode; rejectTime=+1d2h ago\n", op))
        }
        assertTrue(C.parseAppOpAllowed("Uid mode: REQUEST_INSTALL_PACKAGES: allow\nREQUEST_INSTALL_PACKAGES: allow; time=+1s ago\n", op))
        assertTrue(C.parseAppOpAllowed("Uid mode: SYSTEM_ALERT_WINDOW: allow\n", C.OP_OVERLAY))
        assertFalse(C.parseAppOpAllowed("Uid mode: SYSTEM_ALERT_WINDOW: deny\nSYSTEM_ALERT_WINDOW: allow\n", C.OP_OVERLAY))
        assertFalse(C.parseAppOpAllowed("Uid mode: REQUEST_INSTALL_PACKAGES: deny\n", op))
    }

    @Test fun openFlickFailsOnAnyError() {
        assertTrue(C.parseOpenFlick("Starting: Intent { cmp=com.flick.receiver/.MainActivity }\n"))
        assertFalse(
            C.parseOpenFlick(
                "Starting: Intent { cmp=com.flick.receiver/.MainActivity }\n" +
                    "Error type 3\nError: Activity class {com.flick.receiver/com.flick.receiver.MainActivity} does not exist.\n",
            ),
        )
    }

    /** An [AdbShell] answering from a script and recording every command it was asked to run. */
    private class ScriptedShell(private val answers: Map<String, String>, private val failOn: String? = null) : AdbShell {
        val ran = mutableListOf<String>()
        var streamed = 0L

        override fun exec(command: String, limitBytes: Int): String {
            ran += command
            if (command == failOn) throw IOException("connection dropped")
            return answers[command] ?: ""
        }

        override fun execWithInput(command: String, source: InputStream, size: Long, onSent: (Long) -> Unit): String {
            ran += command
            val buffer = ByteArray(1000)
            while (true) {
                val n = source.read(buffer)
                if (n < 0) break
                streamed += n
                onSent(streamed)
            }
            return answers[command] ?: ""
        }

        override fun close() = Unit
    }

    @Test fun stepsRunOnlyTheirCommandsAndTypeTheirResults() {
        val apk = ByteArray(2500)
        val shell = ScriptedShell(
            mapOf(
                C.INSTALLED_VERSION to "package:com.flick.receiver versionCode:5\n",
                C.install(2500) to "Success\n",
                C.UNINSTALL to "Success\n",
                C.GET_INSTALL_PACKAGES to "REQUEST_INSTALL_PACKAGES: allow\n",
                C.GET_OVERLAY to "SYSTEM_ALERT_WINDOW: allow\n",
                C.OPEN_FLICK to "Starting: Intent { cmp=com.flick.receiver/.MainActivity }\n",
            ),
        )
        assertEquals(5L, TvSetupSteps.installedVersion(shell))
        var closed = false
        val progress = mutableListOf<Long>()
        val source = { object : ByteArrayInputStream(apk) { override fun close() { closed = true } } }
        assertEquals(InstallResult.Installed, TvSetupSteps.install(shell, source, 2500, progress::add))
        assertTrue(closed)
        assertEquals(listOf(1000L, 2000L, 2500L), progress)
        assertTrue(TvSetupSteps.uninstall(shell))
        assertTrue(TvSetupSteps.grantPermissions(shell))
        assertTrue(TvSetupSteps.openFlick(shell))
        assertTrue(TvSetupSteps.disableWirelessDebugging(shell))
        assertEquals(
            listOf(
                C.INSTALLED_VERSION, C.install(2500), C.UNINSTALL,
                C.ALLOW_INSTALL_PACKAGES, C.ALLOW_OVERLAY, C.GET_INSTALL_PACKAGES, C.GET_OVERLAY,
                C.OPEN_FLICK, C.DISABLE_WIRELESS_DEBUGGING,
            ),
            shell.ran,
        )
    }

    @Test fun permissionsNeedBothReadBacks() {
        val shell = ScriptedShell(mapOf(C.GET_INSTALL_PACKAGES to "REQUEST_INSTALL_PACKAGES: allow\n"))
        assertFalse(TvSetupSteps.grantPermissions(shell))
    }

    @Test fun droppingTheConnectionWhileDisablingWirelessDebuggingIsSuccess() {
        assertTrue(TvSetupSteps.disableWirelessDebugging(ScriptedShell(emptyMap(), failOn = C.DISABLE_WIRELESS_DEBUGGING)))
        assertFalse(
            TvSetupSteps.disableWirelessDebugging(
                ScriptedShell(mapOf(C.DISABLE_WIRELESS_DEBUGGING to "Security exception: no\n")),
            ),
        )
    }

    @Test fun otherStepsPropagateConnectionLoss() {
        try {
            TvSetupSteps.installedVersion(ScriptedShell(emptyMap(), failOn = C.INSTALLED_VERSION))
            fail("swallowed the IOException")
        } catch (_: IOException) {
        }
    }
}

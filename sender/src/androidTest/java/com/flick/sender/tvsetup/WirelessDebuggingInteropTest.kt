package com.flick.sender.tvsetup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.flick.sender.update.AssetCarriedTvBuild
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Inet4Address
import java.util.regex.Pattern

/**
 * TV setup against a real adbd: this device sets itself up through its own Wireless debugging,
 * given only its address and the pairing code, over the platform's TLS stack and NsdManager,
 * which the JVM tests replace with fakes. Runs only with `-e flickWirelessDebugging true`,
 * because it drives the Settings app, installs Flick TV on this device, turns Wireless debugging
 * off and leaves a paired "flick-phone" key behind.
 */
@RunWith(AndroidJUnit4::class)
class WirelessDebuggingInteropTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context: Context = instrumentation.targetContext
    private val report = ArrayList<String>()
    private val failures = ArrayList<String>()
    private var discovery: NsdAdbDiscovery? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun tidy() {
        scope.cancel()
        discovery?.stop()
        device.pressHome()
    }

    @Test
    fun pairsWithAndConnectsToThisDevicesOwnWirelessDebugging() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("flickWirelessDebugging") == "true")
        // Wireless debugging arrived with Android 11.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        try {
            run()
        } catch (e: Throwable) {
            // What Settings was showing, for a failure in the steps that drive it.
            Log.w(TAG, "on screen: " + screenTexts().joinToString(" | "))
            throw e
        }
    }

    private fun run() {
        note("device sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL}")

        val wifi = awaitNotNull("Wi-Fi address", 90_000) { wifiAddress() }
        note("wifi address=$wifi")
        enableWirelessDebugging()
        openWirelessDebuggingScreen()

        val browse = NsdAdbDiscovery(context).also { discovery = it }
        browse.start()

        val shownConnect = awaitNotNull("connect address on the Wireless debugging screen", 20_000) { shownEndpoints().firstOrNull() }
        note("settings shows connect=${shownConnect.host}:${shownConnect.port}")

        val code = openPairingDialog()
        val shownPairing = awaitNotNull("pairing address in the dialog", 10_000) { shownEndpoints().firstOrNull { it != shownConnect } }
        note("settings shows pairing=${shownPairing.host}:${shownPairing.port} codeLength=${code.length}")

        // What a TV answers at its connect port to a key it was never paired with. Only a locked
        // image shows that: a debuggable one with ro.adb.secure off takes any key, and its adbd
        // can abort when a connection it accepted that way is closed at once.
        if (InstrumentationRegistry.getArguments().getString("flickAdbAuth") == "required") {
            val backend = PlatformTvSetupBackend()
            val turnedAway = runCatching { backend.connect(shownConnect, backend.newIdentity()) {}.close() }.exceptionOrNull()
            note("unpaired key at the connect port: ${turnedAway?.javaClass?.simpleName ?: "accepted"} build=${Build.TYPE} secure=${shell("getprop ro.adb.secure").trim()}")
            check("a key the device was never paired with is turned down as not paired", turnedAway is AdbNotPairedException)
        }

        val foundPairing = awaitService(browse, DiscoveredAdbService.Kind.PAIRING, shownPairing)
        check("discovery finds the pairing service", foundPairing != null)

        // Setup finds both ports itself where discovery does not; the probes must leave the dialog up.
        val scanStarted = System.currentTimeMillis()
        val scan = AdbPortScan.scan(wifi) {}
        note("scan open=${scan.open} answered=${scan.answered} ms=${System.currentTimeMillis() - scanStarted}")
        check("the scan finds the pairing port", shownPairing.port in scan.open)
        check("the scan finds the connect port", shownConnect.port in scan.open)

        // The whole setup as the phone runs it when nothing names a port: this address and the code.
        val controller = onMain {
            TvSetupController(
                scope = scope,
                backend = PlatformTvSetupBackend(),
                // Discovery is checked above; here it says nothing, so the search has to find both ports.
                discovery = object : AdbServiceDiscovery {
                    override val services = MutableStateFlow<List<DiscoveredAdbService>>(emptyList())
                    override fun start() = Unit
                    override fun stop() = Unit
                },
                phone = object : TvSetupPhone {
                    override fun castBusy() = false
                    override fun tvUpdateBusy() = false
                },
                loadCarried = { withContext(Dispatchers.IO) { AssetCarriedTvBuild.load(context.assets) } },
                log = { note("setup: $it") },
            )
        }
        val carried = awaitOrNull(15_000) { controller.state.value.takeIf { it.available } }
        check("this build carries a TV build to install", carried != null)
        if (carried != null) {
            onMain {
                controller.openScreen()
                controller.screenShown()
                controller.setOpenWhenDone(false)
            }

            val wrongCode = if (code == "000000") "111111" else "000000"
            check("the wrong code is accepted as input", onMain { controller.pairManually(wifi, "", wrongCode) } == null)
            val afterWrong = awaitOrNull(180_000) { controller.state.value.phase.takeIf { !isRunning(it) && it != TvSetupPhase.Choosing } }
            note("after a wrong code: $afterWrong")
            check("a wrong code is told apart, with no port given", afterWrong == TvSetupPhase.Failed(TvSetupProblem.WRONG_CODE))

            onMain { controller.reset() }
            check("the right code is accepted as input", onMain { controller.pairManually(wifi, "", code) } == null)
            // Nobody is here to type a port, so that prompt is an end too.
            val end = awaitOrNull(600_000) {
                controller.state.value.phase.takeIf { (!isRunning(it) && it != TvSetupPhase.Choosing) || it is TvSetupPhase.WaitingForConnectPort }
            }
            note("after the right code: $end")
            val result = (end as? TvSetupPhase.Done)?.result
            check("setup finishes with only the address and the code", result != null)
            if (result != null) {
                check("the TV build was installed", result.installed)
                check("both permissions read back as allowed", result.permissionsGranted)
                check("Wireless debugging was turned off at the end", result.wirelessDebuggingOff == true && !wirelessDebuggingOn())
                check("the TV app is on the device", shell("pm list packages ${TvSetupCommands.PACKAGE}").contains(TvSetupCommands.PACKAGE))
            }
        }

        assertTrue("\n" + report.joinToString("\n"), failures.isEmpty())
    }

    /**
     * The service of [kind] on [expected]'s port, or null when the browse never reports one. The
     * emulator has two addresses and Settings does not always show the one discovery resolves.
     */
    private fun awaitService(browse: NsdAdbDiscovery, kind: DiscoveredAdbService.Kind, expected: AdbEndpoint): AdbEndpoint? {
        val started = System.currentTimeMillis()
        var seen: List<DiscoveredAdbService> = emptyList()
        while (System.currentTimeMillis() - started < DISCOVERY_WAIT_MS) {
            seen = browse.services.value
            seen.firstOrNull { it.kind == kind && it.endpoint.port == expected.port }?.let {
                note("discovery ${kind.name.lowercase()}=${it.endpoint.host}:${it.endpoint.port} after ${System.currentTimeMillis() - started} ms (settings shows ${expected.port})")
                return it.endpoint
            }
            Thread.sleep(250)
        }
        note("discovery ${kind.name.lowercase()}=none after $DISCOVERY_WAIT_MS ms; saw ${seen.map { "${it.kind.name.lowercase()}@${it.endpoint.host}:${it.endpoint.port}" }}")
        return null
    }

    private fun enableWirelessDebugging() {
        shell("settings put global development_settings_enabled 1")
        repeat(3) {
            if (wirelessDebuggingOn()) return
            shell("settings put global adb_wifi_enabled 1")
            // A network not yet trusted asks first, and the setting falls back to 0 until allowed.
            if (device.wait(Until.hasObject(By.res("android:id/button1")), 8_000) == true) {
                device.findObject(By.checkable(true))?.takeIf { !it.isChecked }?.click()
                device.findObject(By.res("android:id/button1"))?.click()
            }
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
                if (wirelessDebuggingOn()) return
                Thread.sleep(300)
            }
        }
        fail("Wireless debugging did not turn on")
    }

    private fun wirelessDebuggingOn() = shell("settings get global adb_wifi_enabled").trim() == "1"

    private fun openWirelessDebuggingScreen() {
        shell("cmd statusbar collapse")
        showDeveloperOptions()
        // No Home press first: up to Android 14 that holds back every other activity start for five seconds.
        shell("am start -a $DEVELOPER_OPTIONS")
        awaitOrNull(20_000) { resumedActivities().takeIf { DEVELOPER_OPTIONS_SCREEN in it && NO_DEVELOPER_OPTIONS !in it } }
        val row = scrollTo(WIRELESS_DEBUGGING)
        if (row == null) fail("no '$WIRELESS_DEBUGGING' row; resumed=${resumedActivities()}")
        row!!.click()
        if (device.wait(Until.hasObject(By.text(PAIR_WITH_CODE)), 15_000) != true) fail("Wireless debugging screen did not open")
    }

    /**
     * Opens Settings' pairing dialog and returns the code it shows. The code reaches the dialog
     * by broadcast, seen 14 s late on a freshly booted Play Store image; cancelling a dialog that
     * is still empty only queues a failure for the next one.
     */
    private fun openPairingDialog(): String {
        device.wait(Until.findObject(By.text(PAIR_WITH_CODE)), 10_000)?.click() ?: fail("no '$PAIR_WITH_CODE' row")
        val started = System.currentTimeMillis()
        val code = awaitOrNull(90_000) { device.findObject(By.text(CODE))?.text }
        note("pairing code shown=${code != null} after ${System.currentTimeMillis() - started} ms")
        return code ?: throw AssertionError("no pairing code in the dialog: ${screenNodes()}\n" + report.joinToString("\n"))
    }

    /** What the screen's nodes are called and say, for a dialog that shows nothing readable. */
    private fun screenNodes(): String {
        val dump = java.io.ByteArrayOutputStream()
        runCatching { device.dumpWindowHierarchy(dump) }
        return Regex("""<node [^>]*?text="([^"]*)"[^>]*?resource-id="([^"]*)"[^>]*?content-desc="([^"]*)"""")
            .findAll(dump.toString("UTF-8"))
            .filter { it.groupValues[2].startsWith(SETTINGS_PACKAGE) || it.groupValues[2].startsWith("android:id/") }
            .map { "${it.groupValues[2].substringAfter('/')}='${it.groupValues[1]}'/'${it.groupValues[3]}'" }
            .take(40).joinToString(" ")
    }

    /**
     * Settings keeps its Developer options screen disabled, with a no-op one answering the same
     * action, until the setting is on and one of its own screens has resumed since. On a fresh
     * emulator image neither need have happened.
     */
    private fun showDeveloperOptions() {
        var resolved = resolvedDeveloperOptions()
        note("developer options setting=${shell("settings get global development_settings_enabled").trim()} screen=${resolved.substringAfterLast('.')}")
        if (NO_DEVELOPER_OPTIONS !in resolved) return
        shell("settings put global development_settings_enabled 1")
        val deadline = System.currentTimeMillis() + 60_000
        var nudgedAt = 0L
        while (System.currentTimeMillis() < deadline) {
            if (System.currentTimeMillis() - nudgedAt > 15_000) {
                shell("am start -a android.settings.DEVICE_INFO_SETTINGS")
                nudgedAt = System.currentTimeMillis()
            }
            Thread.sleep(500)
            resolved = resolvedDeveloperOptions()
            if (resolved.isNotEmpty() && NO_DEVELOPER_OPTIONS !in resolved) {
                note("developer options screen=${resolved.substringAfterLast('.')}")
                return
            }
        }
        fail("Developer options stayed off: $resolved")
    }

    /** The component that answers the Developer options action, or empty when none does. */
    private fun resolvedDeveloperOptions(): String =
        shell("cmd package resolve-activity --brief -a $DEVELOPER_OPTIONS").lineSequence()
            .map { it.trim() }.lastOrNull { it.startsWith("$SETTINGS_PACKAGE/") }.orEmpty()

    private fun resumedActivities(): String =
        shell("dumpsys activity activities").lineSequence().filter { "esumedActivity" in it }.joinToString(" ") { it.trim() }

    /**
     * Drags the list up until [text] shows. Mid-screen and upward only: a downward drag from the
     * top of a full-screen list pulls the notification shade over Settings, and a fling would
     * carry the row past.
     */
    private fun scrollTo(text: String): UiObject2? {
        val x = device.displayWidth / 2
        repeat(40) {
            device.findObject(By.text(text))?.let { return it }
            device.swipe(x, device.displayHeight * 7 / 10, x, device.displayHeight * 3 / 10, 60)
            device.waitForIdle(1_500)
        }
        return device.findObject(By.text(text))
    }

    private fun shownEndpoints(): List<AdbEndpoint> =
        device.findObjects(By.text(ENDPOINT)).mapNotNull { node ->
            val text = runCatching { node.text }.getOrNull() ?: return@mapNotNull null
            val (host, port) = text.trim().split(':')
            AdbEndpoint(host, port.toInt())
        }

    private fun screenTexts(): List<String> {
        val dump = java.io.ByteArrayOutputStream()
        runCatching { device.dumpWindowHierarchy(dump) }
        return Regex("""text="([^"]+)"""").findAll(dump.toString("UTF-8")).map { it.groupValues[1] }.take(80).toList()
    }

    private fun wifiAddress(): String? {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        for (network in connectivity.allNetworks) {
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            connectivity.getLinkProperties(network)?.linkAddresses
                ?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull()?.hostAddress
                ?.let { return it }
        }
        return null
    }

    private fun <T : Any> awaitNotNull(what: String, timeoutMs: Long, read: () -> T?): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            read()?.let { return it }
            Thread.sleep(300)
        }
        throw AssertionError("no $what after $timeoutMs ms\n" + report.joinToString("\n"))
    }

    private fun <T : Any> awaitOrNull(timeoutMs: Long, read: () -> T?): T? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            read()?.let { return it }
            Thread.sleep(250)
        }
        return null
    }

    /** The controller is main-confined. */
    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private fun check(what: String, ok: Boolean) {
        note("${if (ok) "PASS" else "FAIL"}: $what")
        if (!ok) failures += what
    }

    private fun note(line: String) {
        report += line
        Log.i(TAG, line)
    }

    private fun shell(command: String): String = device.executeShellCommand(command)

    private companion object {
        const val TAG = "FlickInterop"
        const val SETTINGS_PACKAGE = "com.android.settings"
        const val DEVELOPER_OPTIONS = "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
        // Settings$DevelopmentSettingsDashboardActivity up to Android 15, Settings$DevelopmentSettingsActivity from 16.
        const val DEVELOPER_OPTIONS_SCREEN = "Settings\$DevelopmentSettings"
        const val NO_DEVELOPER_OPTIONS = "DevelopmentSettingsDisabledActivity"
        const val WIRELESS_DEBUGGING = "Wireless debugging"
        const val PAIR_WITH_CODE = "Pair device with pairing code"
        const val DISCOVERY_WAIT_MS = 20_000L
        val CODE: Pattern = Pattern.compile("[0-9]{6}")
        val ENDPOINT: Pattern = Pattern.compile("\\s*[0-9]{1,3}(\\.[0-9]{1,3}){3}:[0-9]{1,5}\\s*")
    }
}

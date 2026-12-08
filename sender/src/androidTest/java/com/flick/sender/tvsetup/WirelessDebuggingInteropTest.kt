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
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Inet4Address
import java.util.regex.Pattern

/**
 * The phone's adb client against a real adbd: this device pairs with its own Wireless debugging
 * and connects to it, through the platform's TLS stack and NsdManager, which the JVM tests replace
 * with fakes. Runs only with `-e flickWirelessDebugging true`, because it drives the Settings app
 * and leaves a paired "flick-phone" key behind.
 */
@RunWith(AndroidJUnit4::class)
class WirelessDebuggingInteropTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context: Context = instrumentation.targetContext
    private val report = ArrayList<String>()
    private val failures = ArrayList<String>()
    private var discovery: NsdAdbDiscovery? = null

    @After
    fun tidy() {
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

        device.wait(Until.findObject(By.text(PAIR_WITH_CODE)), 10_000)?.click() ?: fail("no '$PAIR_WITH_CODE' row")
        val code = awaitNotNull("pairing code", 15_000) { device.findObject(By.text(CODE))?.text }
        val shownPairing = awaitNotNull("pairing address in the dialog", 10_000) { shownEndpoints().firstOrNull { it != shownConnect } }
        note("settings shows pairing=${shownPairing.host}:${shownPairing.port} codeLength=${code.length}")

        val foundPairing = awaitService(browse, DiscoveredAdbService.Kind.PAIRING, shownPairing)
        check("discovery finds the pairing service", foundPairing != null)

        // Setup finds both ports itself where discovery does not; the probes must leave the dialog up.
        val scanStarted = System.currentTimeMillis()
        val scan = AdbPortScan.scan(wifi) {}
        note("scan open=${scan.open} answered=${scan.answered} ms=${System.currentTimeMillis() - scanStarted}")
        check("the scan finds the pairing port", shownPairing.port in scan.open)
        check("the scan finds the connect port", shownConnect.port in scan.open)

        val backend = PlatformTvSetupBackend()
        val identity = backend.newIdentity()
        val wrong = backend.pair(shownPairing, if (code == "000000") "111111" else "000000", identity) {}
        note("wrong code outcome=$wrong cause=${(wrong as? PairOutcome.Failed)?.cause}")
        check("a wrong code is told apart", wrong == PairOutcome.WrongCode)

        // As setup pairs when nothing names the port: every open port in turn, until one is the pairing server.
        var pairedAt: Int? = null
        for (port in scan.open) {
            val started = System.currentTimeMillis()
            val outcome = backend.pair(AdbEndpoint(wifi, port), code, identity) {}
            note("pair at open port ${scan.open.indexOf(port) + 1}/${scan.open.size} pairing=${port == shownPairing.port} outcome=$outcome cause=${(outcome as? PairOutcome.Failed)?.cause} ms=${System.currentTimeMillis() - started}")
            if (outcome == PairOutcome.Paired) {
                pairedAt = port
                break
            }
            check("a port that is not the pairing server does not look like a wrong code", outcome != PairOutcome.WrongCode)
        }
        check("pairing succeeds at the pairing port after probes and a wrong code", pairedAt == shownPairing.port)

        val foundConnect = awaitService(browse, DiscoveredAdbService.Kind.CONNECT, shownConnect)
        check("discovery finds the connect service", foundConnect != null)

        if (pairedAt != null) {
            // As setup connects when nothing names the port: every other open port in turn, until one is adbd.
            var connectedAt: Int? = null
            for (port in scan.open - pairedAt) {
                val started = System.currentTimeMillis()
                try {
                    connectPatiently(backend, AdbEndpoint(wifi, port), identity).use { shell ->
                        val sdk = shell.exec("getprop ro.build.version.sdk").trim()
                        note("connected at the connect port=${port == shownConnect.port} ms=${System.currentTimeMillis() - started} exec getprop sdk=$sdk")
                        check("a command runs over the connection", sdk == Build.VERSION.SDK_INT.toString())
                        note("installed receiver=${TvSetupSteps.installedVersion(shell)}")
                    }
                    connectedAt = port
                    break
                } catch (e: Exception) {
                    note("connect at another open port failed ms=${System.currentTimeMillis() - started}: $e")
                }
            }
            check("connecting succeeds at the connect port", connectedAt == shownConnect.port)
        }

        assertTrue("\n" + report.joinToString("\n"), failures.isEmpty())
    }

    private fun connectPatiently(backend: TvSetupBackend, endpoint: AdbEndpoint, identity: AdbIdentity): AdbShell {
        var last: AdbNotPairedException? = null
        repeat(4) { attempt ->
            try {
                return backend.connect(endpoint, identity) {}
            } catch (e: AdbNotPairedException) {
                note("connect attempt ${attempt + 1} refused: $e")
                last = e
                Thread.sleep(700)
            }
        }
        throw last!!
    }

    /** The service of [kind] at [expected]'s host, or null when the browse never reports one. */
    private fun awaitService(browse: NsdAdbDiscovery, kind: DiscoveredAdbService.Kind, expected: AdbEndpoint): AdbEndpoint? {
        val started = System.currentTimeMillis()
        var seen: List<DiscoveredAdbService> = emptyList()
        while (System.currentTimeMillis() - started < DISCOVERY_WAIT_MS) {
            seen = browse.services.value
            seen.firstOrNull { it.kind == kind && it.endpoint.host == expected.host }?.let {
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
        shell("am start -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS")
        val list = UiScrollable(UiSelector().scrollable(true))
        list.setMaxSearchSwipes(60)
        list.scrollTextIntoView(WIRELESS_DEBUGGING)
        device.wait(Until.findObject(By.text(WIRELESS_DEBUGGING)), 5_000)?.click() ?: fail("no '$WIRELESS_DEBUGGING' row")
        if (device.wait(Until.hasObject(By.text(PAIR_WITH_CODE)), 15_000) != true) fail("Wireless debugging screen did not open")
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
        const val WIRELESS_DEBUGGING = "Wireless debugging"
        const val PAIR_WITH_CODE = "Pair device with pairing code"
        const val DISCOVERY_WAIT_MS = 20_000L
        val CODE: Pattern = Pattern.compile("[0-9]{6}")
        val ENDPOINT: Pattern = Pattern.compile("\\s*[0-9]{1,3}(\\.[0-9]{1,3}){3}:[0-9]{1,5}\\s*")
    }
}

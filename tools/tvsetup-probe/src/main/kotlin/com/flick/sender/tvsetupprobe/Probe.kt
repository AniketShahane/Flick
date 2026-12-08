package com.flick.sender.tvsetupprobe

import com.flick.sender.tvsetup.AdbConnector
import com.flick.sender.tvsetup.AdbEndpoint
import com.flick.sender.tvsetup.AdbIdentity
import com.flick.sender.tvsetup.AdbNotPairedException
import com.flick.sender.tvsetup.AdbPairing
import com.flick.sender.tvsetup.AdbPortScan
import com.flick.sender.tvsetup.AdbShell
import com.flick.sender.tvsetup.AdbTls
import com.flick.sender.tvsetup.AdbTlsConnection
import com.flick.sender.tvsetup.PairOutcome
import com.flick.sender.tvsetup.TvSetupCommands
import com.flick.sender.tvsetup.TvSetupSteps
import com.flick.sender.tvsetup.newAdbIdentity
import com.flick.sender.tvsetup.openAdbSocket
import java.io.File
import java.net.Socket
import kotlin.system.exitProcess

private const val USAGE = """usage:
  scan <tv-ip>
  pair <tv-ip> <pairing-port> <code> [--connect-port N] [--apk FILE] [--grant] [--exec CMD]...

scan lists the TCP ports the TV has open, as the phone looks for them.

Pairs a fresh, in-memory identity with the TV's "Pair device with pairing code" dialog, exactly
as the phone does. With --connect-port it then connects as that identity and reads what Flick
the TV has. --apk installs that file with the phone's own install step; --grant runs the phone's
permission step; each --exec runs one command. Nothing is opened and nothing is turned off."""

fun main(args: Array<String>) {
    if (args.size == 2 && args[0] == "scan") {
        val started = System.nanoTime()
        val result = AdbPortScan.scan(args[1]) { port -> println("[${(System.nanoTime() - started) / 1_000_000} ms] open $port") }
        println("[${(System.nanoTime() - started) / 1_000_000} ms] scan done: open=${result.open} answered=${result.answered}")
        return
    }
    if (args.size < 4 || args[0] != "pair") {
        System.err.println(USAGE)
        exitProcess(2)
    }
    val host = args[1]
    val pairingPort = args[2].toInt()
    val code = args[3]
    var connectPort: Int? = null
    var apk: File? = null
    var grant = false
    val commands = ArrayList<String>()
    var i = 4
    while (i < args.size) {
        when (args[i]) {
            "--connect-port" -> connectPort = args[++i].toInt()
            "--apk" -> apk = File(args[++i])
            "--grant" -> grant = true
            "--exec" -> commands += args[++i]
            else -> { System.err.println(USAGE); exitProcess(2) }
        }
        i++
    }

    val started = System.nanoTime()
    fun ms() = (System.nanoTime() - started) / 1_000_000
    fun say(line: String) = println("[${ms()} ms] $line")

    val tls = LoggingTls(BcAdbTls(), ::say)
    val identity: AdbIdentity = newAdbIdentity("flick-probe")
    say("identity ready")

    val outcome = AdbPairing.pair(AdbEndpoint(host, pairingPort), code, identity, tls) { endpoint ->
        try {
            openAdbSocket(endpoint, AdbPairing.CONNECT_TIMEOUT_MS, AdbPairing.READ_TIMEOUT_MS).also { say("pairing tcp connected") }
        } catch (e: Exception) {
            say("pairing tcp failed: $e")
            throw e
        }
    }
    say("pair outcome: $outcome")
    if (outcome != PairOutcome.Paired) exitProcess(1)
    val port = connectPort ?: return

    var shell: AdbShell? = null
    for (attempt in 1..4) {
        try {
            shell = AdbConnector.connect(AdbEndpoint(host, port), identity, tls) { endpoint ->
                openAdbSocket(endpoint, AdbConnector.CONNECT_TIMEOUT_MS, AdbConnector.HANDSHAKE_TIMEOUT_MS)
            }
            break
        } catch (e: AdbNotPairedException) {
            say("connect attempt $attempt refused: $e")
            Thread.sleep(700)
        } catch (e: Exception) {
            say("connect attempt $attempt failed: $e")
            exitProcess(1)
        }
    }
    val adb = shell ?: exitProcess(1)
    say("connected")
    adb.use {
        say("installed versionCode: ${TvSetupSteps.installedVersion(it)}")
        say("android: ${it.exec("getprop ro.build.version.release").trim()} sdk ${it.exec("getprop ro.build.version.sdk").trim()}")
        apk?.let { file ->
            val size = file.length()
            var lastPercent = -1L
            val result = TvSetupSteps.install(it, { file.inputStream() }, size) { sent ->
                val percent = sent * 100 / size
                if (percent / 10 != lastPercent / 10) say("install sent $percent%")
                lastPercent = percent
            }
            say("install result: $result")
            say("installed versionCode now: ${TvSetupSteps.installedVersion(it)}")
        }
        if (grant) say("permissions granted: ${TvSetupSteps.grantPermissions(it)}")
        for (command in commands) {
            require(command != TvSetupCommands.OPEN_FLICK) { "this probe never opens Flick on the TV" }
            say("exec `$command`:\n${it.exec(command)}")
        }
    }
    say("done")
}

/** Reports what the TLS layer did, which the adb client reduces to a token. */
private class LoggingTls(private val inner: AdbTls, private val say: (String) -> Unit) : AdbTls {
    override fun upgrade(socket: Socket, identity: AdbIdentity): AdbTlsConnection =
        try {
            inner.upgrade(socket, identity).also { say("tls handshake done") }
        } catch (e: Exception) {
            say("tls handshake failed: $e")
            generateSequence(e.cause) { it.cause }.forEach { say("  caused by: $it") }
            if (System.getenv("PROBE_TRACE") != null) e.printStackTrace()
            throw e
        }
}

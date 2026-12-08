package com.flick.sender.tvsetup

import java.io.IOException
import java.io.InputStream

/**
 * Every shell command TV setup may run. Nothing here takes free text: the package is a
 * constant and the only variable is a size this code formats itself.
 */
object TvSetupCommands {
    const val PACKAGE = "com.flick.receiver"
    const val OP_INSTALL_PACKAGES = "REQUEST_INSTALL_PACKAGES"
    const val OP_OVERLAY = "SYSTEM_ALERT_WINDOW"

    const val INSTALLED_VERSION = "cmd package list packages --show-versioncode $PACKAGE"
    const val UNINSTALL = "cmd package uninstall $PACKAGE"
    const val ALLOW_INSTALL_PACKAGES = "appops set $PACKAGE $OP_INSTALL_PACKAGES allow"
    const val ALLOW_OVERLAY = "appops set $PACKAGE $OP_OVERLAY allow"
    const val GET_INSTALL_PACKAGES = "appops get $PACKAGE $OP_INSTALL_PACKAGES"
    const val GET_OVERLAY = "appops get $PACKAGE $OP_OVERLAY"
    const val OPEN_FLICK = "am start -n $PACKAGE/.MainActivity"
    const val DISABLE_WIRELESS_DEBUGGING = "settings put global adb_wifi_enabled 0"

    /** `cmd package install` reading exactly [size] APK bytes from stdin; -r keeps data on update. */
    fun install(size: Long): String {
        require(size > 0) { "empty APK" }
        return "cmd package install -r -S $size"
    }

    private val VERSION_LINE = Regex("""package:${Regex.escape(PACKAGE)} versionCode:([0-9]{1,19})""")
    private val INSTALL_CODE = Regex("""\[([^\]:\s]*)""")
    private val TOKEN = Regex("INSTALL_[A-Z_]{1,56}")

    /** The receiver's versionCode, or null when it is not installed (or the output is unreadable). */
    fun parseInstalledVersion(output: String): Long? =
        output.lineSequence().firstNotNullOfOrNull { line ->
            VERSION_LINE.matchEntire(line.trim())?.groupValues?.get(1)?.toLongOrNull()
        }

    fun parseInstall(output: String): InstallResult {
        if (hasSuccessLine(output)) return InstallResult.Installed
        val failure = output.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("Failure") }
        val token = failure?.let { INSTALL_CODE.find(it)?.groupValues?.get(1) }
            ?.takeIf { TOKEN.matches(it) }
        return when {
            token == null -> InstallResult.Failed("unknown")
            token.startsWith("INSTALL_FAILED_VERSION_DOWNGRADE") -> InstallResult.TvNewer
            token == "INSTALL_FAILED_UPDATE_INCOMPATIBLE" -> InstallResult.SignedDifferently
            token == "INSTALL_FAILED_INSUFFICIENT_STORAGE" -> InstallResult.NoSpace
            else -> InstallResult.Failed(token)
        }
    }

    fun parseUninstall(output: String): Boolean = hasSuccessLine(output)

    /**
     * True only when `appops get` reports [op] as allowed and no line for it, package or
     * `Uid mode:`, denies it: a uid-level deny overrides a package allow.
     */
    fun parseAppOpAllowed(output: String, op: String): Boolean {
        val prefix = "$op:"
        var allowed = false
        for (raw in output.lineSequence()) {
            val line = raw.trim().removePrefix(UID_MODE).trim()
            if (!line.startsWith(prefix)) continue
            when (line.substring(prefix.length).trim().takeWhile { it != ';' && !it.isWhitespace() }) {
                "allow" -> allowed = true
                "deny", "ignore", "errored" -> return false
            }
        }
        return allowed
    }

    private const val UID_MODE = "Uid mode:"

    fun parseOpenFlick(output: String): Boolean = !output.contains("Error")

    private fun hasSuccessLine(output: String): Boolean = output.lineSequence().any { it.trim() == "Success" }
}

/** How `cmd package install` ended; [Failed.code] is a validated `INSTALL_*`-style token or "unknown". */
sealed interface InstallResult {
    data object Installed : InstallResult
    data object TvNewer : InstallResult
    data object SignedDifferently : InstallResult
    data object NoSpace : InstallResult
    data class Failed(val code: String) : InstallResult
}

/** Single setup steps over a connected [AdbShell]; the controller decides their order. */
object TvSetupSteps {
    /** The receiver's installed versionCode, or null when absent. */
    @Throws(IOException::class)
    fun installedVersion(shell: AdbShell): Long? =
        TvSetupCommands.parseInstalledVersion(shell.exec(TvSetupCommands.INSTALLED_VERSION))

    /** Streams [size] bytes from [apk] into `cmd package install`; [onProgress] gets bytes sent. */
    @Throws(IOException::class)
    fun install(shell: AdbShell, apk: () -> InputStream, size: Long, onProgress: (Long) -> Unit): InstallResult {
        val command = TvSetupCommands.install(size)
        val output = apk().use { shell.execWithInput(command, it, size, onProgress) }
        return TvSetupCommands.parseInstall(output)
    }

    @Throws(IOException::class)
    fun uninstall(shell: AdbShell): Boolean = TvSetupCommands.parseUninstall(shell.exec(TvSetupCommands.UNINSTALL))

    /** Allows "install unknown apps" and "display over other apps" for the receiver, then reads both back. */
    @Throws(IOException::class)
    fun grantPermissions(shell: AdbShell): Boolean {
        shell.exec(TvSetupCommands.ALLOW_INSTALL_PACKAGES)
        shell.exec(TvSetupCommands.ALLOW_OVERLAY)
        val install = TvSetupCommands.parseAppOpAllowed(
            shell.exec(TvSetupCommands.GET_INSTALL_PACKAGES), TvSetupCommands.OP_INSTALL_PACKAGES,
        )
        val overlay = TvSetupCommands.parseAppOpAllowed(
            shell.exec(TvSetupCommands.GET_OVERLAY), TvSetupCommands.OP_OVERLAY,
        )
        return install && overlay
    }

    @Throws(IOException::class)
    fun openFlick(shell: AdbShell): Boolean = TvSetupCommands.parseOpenFlick(shell.exec(TvSetupCommands.OPEN_FLICK))

    /**
     * Turns Wireless debugging off. adbd drops this very connection as it does, so a broken
     * connection after sending counts as success; [shell] is unusable afterwards.
     */
    fun disableWirelessDebugging(shell: AdbShell): Boolean =
        try {
            shell.exec(TvSetupCommands.DISABLE_WIRELESS_DEBUGGING).isBlank()
        } catch (_: AdbStreamRefusedException) {
            false
        } catch (_: IOException) {
            true
        }
}

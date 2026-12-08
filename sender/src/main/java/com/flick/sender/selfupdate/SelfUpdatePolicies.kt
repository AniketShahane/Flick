package com.flick.sender.selfupdate

/** What started a check. */
enum class SelfUpdateTrigger {
    /** The 12-hourly job; JobScheduler already waited for an unmetered network. */
    SCHEDULED,

    /** The Settings section came on screen. */
    PANEL,

    /** "Check now". */
    MANUAL,
}

/** Every way a check, download or install can fail, each with one fixed message. */
enum class SelfUpdateProblem {
    /** GitHub could not be reached, or answered with an error. */
    NETWORK,

    /** No release with a phone build has been published yet. */
    NOT_PUBLISHED,

    /** The release manifest broke a rule of phone-updates.md §2. */
    MANIFEST,

    /** The download ended early or broke off. */
    DOWNLOAD,

    /** More bytes arrived than the manifest names. */
    TOO_LARGE,
    HASH,
    STORAGE,
    PARSE,
    PACKAGE,
    SIGNATURE,
    VERSION,

    /** Android refused or failed the install. */
    INSTALL,
}

/** Why an automatic install waits for the next job run. */
enum class AutoInstallHold { OFF, NOT_ALLOWED, BUSY, FOREGROUND }

object SelfUpdatePolicy {
    const val PANEL_CHECK_INTERVAL_MS = 10L * 60 * 1000

    /** Free space needed before a download: the file and Android's staged copy, plus headroom. */
    const val STORAGE_HEADROOM_BYTES = 64L * 1024 * 1024

    fun storageNeeded(size: Long): Long = 2 * size + STORAGE_HEADROOM_BYTES

    /** Downloads ride only unmetered networks unless the person asked. */
    fun mayDownload(trigger: SelfUpdateTrigger, unmetered: Boolean): Boolean =
        trigger == SelfUpdateTrigger.MANUAL || unmetered

    /** At most one check per [PANEL_CHECK_INTERVAL_MS] from the section coming on screen; [nowMs] is monotonic. */
    fun panelCheckDue(lastCheckAtMs: Long?, nowMs: Long): Boolean =
        lastCheckAtMs == null || nowMs - lastCheckAtMs !in 0 until PANEL_CHECK_INTERVAL_MS

    /** In order; null installs now. */
    fun autoInstallHold(autoInstall: Boolean, installAllowed: Boolean, busy: Boolean, foreground: Boolean): AutoInstallHold? = when {
        !autoInstall -> AutoInstallHold.OFF
        !installAllowed -> AutoInstallHold.NOT_ALLOWED
        busy -> AutoInstallHold.BUSY
        foreground -> AutoInstallHold.FOREGROUND
        else -> null
    }

    /** "Update now" with Flick open: only a cast, a TV update or a TV setup stops it. Android asks for any grant missing. */
    fun manualInstallAllowed(busy: Boolean): Boolean = !busy
}

/** What Android read from a downloaded file. Digests are lowercase hex SHA-256 of each certificate's encoding. */
data class ArchiveFacts(val packageName: String, val versionCode: Long, val certificateDigests: Set<String>)

/** The installed app. */
data class RunningFacts(val packageName: String, val versionCode: Long, val certificateDigests: Set<String>)

object SelfUpdateVerification {
    /** The TV's rule (receiver UpdateVerification): an unknown set on either side never matches, and the sets must be equal. */
    fun sameSigners(archive: Set<String>, running: Set<String>): Boolean =
        archive.isNotEmpty() && running.isNotEmpty() && archive == running

    /**
     * Right before every install, in order; null passes. The hash guards against a damaged
     * file only; the signer set is what makes the build Flick's. [inspect] runs only once the
     * bytes on disk match.
     */
    fun verify(
        manifest: ReleaseManifest,
        fileSize: Long,
        fileSha256: String?,
        running: RunningFacts,
        inspect: () -> ArchiveFacts?,
    ): SelfUpdateProblem? {
        if (fileSize != manifest.size || fileSha256 != manifest.sha256) return SelfUpdateProblem.HASH
        val archive = inspect() ?: return SelfUpdateProblem.PARSE
        if (archive.certificateDigests.isEmpty()) return SelfUpdateProblem.PARSE
        if (archive.packageName != running.packageName) return SelfUpdateProblem.PACKAGE
        if (!sameSigners(archive.certificateDigests, running.certificateDigests)) return SelfUpdateProblem.SIGNATURE
        if (archive.versionCode != manifest.versionCode || archive.versionCode <= running.versionCode) {
            return SelfUpdateProblem.VERSION
        }
        return null
    }
}

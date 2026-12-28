package com.flick.receiver.update

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import com.flick.receiver.util.AppStart
import com.flick.receiver.BuildConfig
import com.flick.receiver.MainActivity
import com.flick.receiver.util.CrashRecorder
import com.flick.receiver.util.FlickLog
import com.flick.receiver.util.IncidentJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** §12 journal lines. Never carries a key, nonce, proof, address or name. */
object UpdateJournal {
    fun offer(versionCode: Long, outcome: String) {
        IncidentJournal.record("update", "offer" to versionCode, "outcome" to outcome)
    }

    fun replaced(versionCode: Long, relaunch: String) {
        IncidentJournal.record("update replaced", "version" to versionCode, "relaunch" to relaunch)
    }

    /** log-upload §3 `update_result kind=tv_install`; a code this TV cannot know (negative) is left out. */
    fun resultFields(step: String, result: String, fromCode: Long, toCode: Long, cause: String = "none"): List<Pair<String, Any?>> {
        val out = mutableListOf<Pair<String, Any?>>("kind" to "tv_install", "step" to step, "result" to result)
        if (fromCode >= 0) out += "from_code" to fromCode
        if (toCode >= 0) out += "to_code" to toCode
        out += "cause" to cause
        return out
    }

    fun result(fields: List<Pair<String, Any?>>) {
        IncidentJournal.record("update_result", *fields.toTypedArray())
    }

    /** Where in the TV's half a failure happened. */
    fun stepOf(reason: UpdateFailure): String = when (reason) {
        UpdateFailure.HASH, UpdateFailure.PARSE, UpdateFailure.PACKAGE, UpdateFailure.SIGNATURE, UpdateFailure.VERSION -> "verify"
        UpdateFailure.STORAGE, UpdateFailure.TIMEOUT, UpdateFailure.CANCELLED -> "transfer"
        UpdateFailure.INSTALL -> "install"
    }
}

/** Transfer files, one per offer, under the app's private cache. */
object UpdateFiles {
    private const val DIR = "update"
    private val swept = AtomicBoolean(false)
    private val active: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun dir(context: Context): File = File(context.cacheDir, DIR)

    /** A name no other offer of this process uses, held from the sweep until [release]. */
    fun newTransferFile(context: Context): File {
        val file = File(dir(context), "incoming-${UUID.randomUUID()}.apk")
        active.add(file.name)
        return file
    }

    fun release(file: File) {
        active.remove(file.name)
    }

    /** §8: once per process; never a file an offer of this process holds. */
    fun sweepOnce(context: Context) {
        if (!swept.compareAndSet(false, true)) return
        val leftovers = dir(context).listFiles().orEmpty().filter { it.name !in active }
        var deleted = 0
        for (file in leftovers) if (file.deleteRecursively()) deleted++
        if (leftovers.isNotEmpty()) FlickLog.i("update", "sweep leftovers=${leftovers.size} deleted=$deleted")
    }
}

/**
 * The §8 install marker. Device-protected storage so the new build can read it however
 * early it starts; excluded from backup and device transfer.
 */
class InstallMarkerStore(context: Context) : InstallMarkerWriter {
    private val prefs = context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** False when the write did not reach disk. */
    override fun write(marker: InstallMarker): Boolean =
        prefs.edit().putLong(KEY_VERSION, marker.versionCode).putLong(KEY_AT, marker.atWallMs).commit()

    /** Reads and clears. */
    fun take(): InstallMarker? {
        val marker = if (prefs.contains(KEY_VERSION) && prefs.contains(KEY_AT)) {
            InstallMarker(prefs.getLong(KEY_VERSION, -1L), prefs.getLong(KEY_AT, 0L))
        } else {
            null
        }
        clear()
        return marker
    }

    override fun clear() {
        prefs.edit().clear().commit()
    }

    private companion object {
        const val PREFS = "flick_update"
        const val KEY_VERSION = "version_code"
        const val KEY_AT = "at_wall_ms"
    }
}

/**
 * The TV app as the update server sees it. [castBusyOnMain] runs on the main thread, where
 * the session's stage is written.
 */
class ReceiverUpdateHost(
    context: Context,
    private val lifecycle: Lifecycle,
    private val requestFront: suspend (timeoutMs: Long) -> Boolean,
    private val castBusyOnMain: () -> Boolean,
) : UpdateHost {
    private val appContext = context.applicationContext

    override val versionCode: Long = BuildConfig.VERSION_CODE.toLong()
    override val versionName: String = BuildConfig.VERSION_NAME

    override suspend fun castBusy(): Boolean = withContext(Dispatchers.Main) { castBusyOnMain() }

    /**
     * The path a cast takes for "Open when you cast" (§5), never scored against it: only the
     * Lifecycle reaching STARTED counts.
     */
    override suspend fun bringToFront(timeoutMs: Long): Boolean = withContext(Dispatchers.Main) {
        started() || (requestFront(timeoutMs) && started())
    }

    override fun installAllowed(): Boolean = appContext.packageManager.canRequestPackageInstalls()

    override fun freeCacheBytes(): Long = appContext.cacheDir.usableSpace

    override fun newTransferFile(): File = UpdateFiles.newTransferFile(appContext)

    override fun releaseTransferFile(file: File) = UpdateFiles.release(file)

    private fun started(): Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
}

/** Signing certificates as lowercase hex SHA-256 of each certificate's encoding. */
internal object SigningCertificates {
    /**
     * The current signer set. On API 28+ that is `apkContentsSigners`, which never carries
     * the rotation history (whose order would otherwise matter); the legacy `signatures`
     * answer only where that is missing. Null or empty is unknown.
     */
    fun of(info: PackageInfo): Set<String>? {
        val current: Array<Signature>? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.signingInfo?.apkContentsSigners else null
        @Suppress("DEPRECATION")
        val signatures = choose(current, info.signatures)
        if (signatures.isNullOrEmpty()) return null
        return signatures.mapTo(HashSet()) { digest(it.toByteArray()) }
    }

    fun <T> choose(current: Array<T>?, legacy: Array<T>?): Array<T>? = current?.takeIf { it.isNotEmpty() } ?: legacy

    /** An installed package: signing certificates are reported on every API level that has them. */
    @Suppress("DEPRECATION")
    fun installedFlags(sdkInt: Int = Build.VERSION.SDK_INT): Int =
        if (sdkInt >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    /** An archive: on API 28–30 `getPackageArchiveInfo` collects certificates only when GET_SIGNATURES is also set. */
    @Suppress("DEPRECATION")
    fun archiveFlags(sdkInt: Int = Build.VERSION.SDK_INT): Int = when {
        sdkInt >= Build.VERSION_CODES.S -> PackageManager.GET_SIGNING_CERTIFICATES
        sdkInt >= Build.VERSION_CODES.P -> PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        else -> PackageManager.GET_SIGNATURES
    }

    fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

class AndroidApkInspector(context: Context) : ApkInspector {
    private val packageManager = context.applicationContext.packageManager

    override fun inspect(path: String): ArchiveFacts? {
        val info = runCatching { packageManager.getPackageArchiveInfo(path, SigningCertificates.archiveFlags()) }.getOrNull() ?: return null
        val certificates = SigningCertificates.of(info) ?: return null
        return ArchiveFacts(info.packageName, SigningCertificates.versionCode(info), certificates)
    }
}

/** The running build. An unreadable signer set is empty, which no archive can match. */
fun runningFacts(context: Context): RunningFacts {
    val packageName = context.packageName
    val info = runCatching { context.packageManager.getPackageInfo(packageName, SigningCertificates.installedFlags()) }.getOrNull()
    val certificates = info?.let(SigningCertificates::of).orEmpty()
    return RunningFacts(packageName, BuildConfig.VERSION_CODE.toLong(), certificates)
}

/** Hands a verified file to Android in two steps, so the TV can look again between them (§7). */
interface SelfInstaller {
    /** Opens a session for this package, copies [file] in and deletes it. Returns the session id; throws (session abandoned) when nothing was staged. */
    fun stage(file: File, size: Long): Int

    /** Throws (session abandoned) when Android did not take the commit. */
    fun commit(sessionId: Int, offeredVersionCode: Long)

    fun abandon(sessionId: Int)
}

class AndroidSelfInstaller(context: Context) : SelfInstaller {
    private val appContext = context.applicationContext

    override fun stage(file: File, size: Long): Int {
        val installer = appContext.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(appContext.packageName)
            setSize(size)
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite(SESSION_ENTRY, 0, size).use { out ->
                    file.inputStream().use { it.copyTo(out, COPY_BUFFER) }
                    session.fsync(out)
                }
            }
            file.delete()
        } catch (failure: Throwable) {
            abandon(sessionId)
            throw failure
        }
        return sessionId
    }

    override fun commit(sessionId: Int, offeredVersionCode: Long) {
        val installer = appContext.packageManager.packageInstaller
        try {
            installer.openSession(sessionId).use { session ->
                val intent = Intent(appContext, UpdateInstallReceiver::class.java)
                    .setAction(UpdateInstallReceiver.ACTION)
                    .putExtra(UpdateInstallReceiver.EXTRA_OFFER, offeredVersionCode)
                // Mutable so PackageInstaller can fill in the status extras; explicit, so
                // nothing else can receive it.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(appContext, sessionId, intent, flags)
                session.commit(pending.intentSender)
            }
        } catch (failure: Throwable) {
            abandon(sessionId)
            throw failure
        }
    }

    override fun abandon(sessionId: Int) {
        runCatching { appContext.packageManager.packageInstaller.abandonSession(sessionId) }
    }

    private companion object {
        const val SESSION_ENTRY = "flick-tv.apk"
        const val COPY_BUFFER = 64 * 1024
    }
}

/** What the install-status receiver tells a live update session. */
sealed interface InstallEvent {
    val sessionId: Int

    data class Confirming(override val sessionId: Int) : InstallEvent
    data class Failed(override val sessionId: Int) : InstallEvent
}

object UpdateInstallEvents {
    private val flow = MutableSharedFlow<InstallEvent>(replay = 4, extraBufferCapacity = 8)
    val events: SharedFlow<InstallEvent> = flow

    fun emit(event: InstallEvent) {
        flow.tryEmit(event)
    }
}

/** PackageInstaller's answer for a commit made by [AndroidSelfInstaller]. Success is never seen: Android stops this process. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        AppStart.entered(AppStart.INSTALL_RECEIVER)
        IncidentJournal.install(context)
        CrashRecorder.install(context)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val offer = intent.getLongExtra(EXTRA_OFFER, -1L)
        FlickLog.i("update", "install status=$status session=$sessionId offer=$offer")
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Flick may no longer be in front, and Android then drops this start silently:
                // "confirm" says only that the screen was asked for.
                if (startConfirmation(context, intent)) {
                    if (answers.take(sessionId)) UpdateJournal.offer(offer, UpdateOutcome.CONFIRM)
                    UpdateJournal.result(UpdateJournal.resultFields("confirm", "ok", BuildConfig.VERSION_CODE.toLong(), offer))
                    UpdateInstallEvents.emit(InstallEvent.Confirming(sessionId))
                } else {
                    fail(context, sessionId, offer, "no_confirmation")
                }
            }
            else -> fail(context, sessionId, offer, "status_$status")
        }
    }

    private fun fail(context: Context, sessionId: Int, offer: Long, cause: String) {
        UpdateJournal.result(UpdateJournal.resultFields("install", "fail", BuildConfig.VERSION_CODE.toLong(), offer, cause))
        InstallMarkerStore(context).clear()
        if (answers.take(sessionId)) UpdateJournal.offer(offer, UpdateOutcome.failed(UpdateFailure.INSTALL))
        UpdateInstallEvents.emit(InstallEvent.Failed(sessionId))
        if (sessionId >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
    }

    // The intent comes from PackageInstaller through this app's own explicit, non-exported
    // receiver; it is Android's install confirmation screen.
    @SuppressLint("UnsafeIntentLaunch")
    private fun startConfirmation(context: Context, intent: Intent): Boolean {
        val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        } ?: return false
        return runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { FlickLog.w("update", "confirmation did not start", it) }
            .isSuccess
    }

    companion object {
        private val answers = FirstAnswers()

        const val ACTION = "com.flick.receiver.update.INSTALL_STATUS"
        const val EXTRA_OFFER = "com.flick.receiver.update.extra.OFFER"
    }
}

/** §8: the new build's first start after an update. */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        AppStart.entered(AppStart.REPLACED_RECEIVER)
        IncidentJournal.install(context)
        CrashRecorder.install(context)
        UpdateFiles.sweepOnce(context)
        val own = BuildConfig.VERSION_CODE.toLong()
        val marker = runCatching { InstallMarkerStore(context).take() }.getOrNull()
        val relaunch = when {
            !InstallMarkerPolicy.fresh(marker, own, System.currentTimeMillis()) -> RELAUNCH_SKIPPED
            !Settings.canDrawOverlays(context) -> RELAUNCH_BLOCKED
            else -> {
                // Android drops a blocked background start silently, so "sent" says only that it was asked.
                val started = runCatching {
                    context.startActivity(
                        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.isSuccess
                if (started) RELAUNCH_SENT else RELAUNCH_BLOCKED
            }
        }
        UpdateJournal.replaced(own, relaunch)
        if (marker != null) {
            val fresh = InstallMarkerPolicy.fresh(marker, own, System.currentTimeMillis())
            UpdateJournal.result(UpdateJournal.resultFields("installed", if (fresh) "ok" else "stale", -1L, own))
        }
    }

    private companion object {
        const val RELAUNCH_SENT = "sent"
        const val RELAUNCH_BLOCKED = "blocked"
        const val RELAUNCH_SKIPPED = "skipped"
    }
}

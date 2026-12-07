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
import com.flick.receiver.BuildConfig
import com.flick.receiver.MainActivity
import com.flick.receiver.session.ForegroundRequest
import com.flick.receiver.util.FlickLog
import com.flick.receiver.util.IncidentJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** §12 journal lines. Never carries a key, nonce, proof, address or name. */
object UpdateJournal {
    fun offer(versionCode: Long, outcome: String) {
        IncidentJournal.record("update", "offer" to versionCode, "outcome" to outcome)
    }

    fun replaced(versionCode: Long, relaunch: String) {
        IncidentJournal.record("update replaced", "version" to versionCode, "relaunch" to relaunch)
    }
}

/** The one transfer file, under the app's private cache. */
object UpdateFiles {
    private const val DIR = "update"
    private const val FILE = "incoming.apk"
    private val swept = AtomicBoolean(false)

    fun dir(context: Context): File = File(context.cacheDir, DIR)

    fun transferFile(context: Context): File = File(dir(context), FILE)

    /** §8: once per process, before any transfer of this process can have begun. */
    fun sweepOnce(context: Context) {
        if (!swept.compareAndSet(false, true)) return
        val leftovers = dir(context).listFiles().orEmpty()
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
    private val foreground: ForegroundRequest,
    private val castBusyOnMain: () -> Boolean,
) : UpdateHost {
    private val appContext = context.applicationContext

    override val versionCode: Long = BuildConfig.VERSION_CODE.toLong()
    override val versionName: String = BuildConfig.VERSION_NAME

    override suspend fun castBusy(): Boolean = withContext(Dispatchers.Main) { castBusyOnMain() }

    /** The path a cast takes for "Open when you cast" (§5): only the Lifecycle reaching STARTED counts. */
    override suspend fun bringToFront(timeoutMs: Long): Boolean = withContext(Dispatchers.Main) {
        if (started()) return@withContext true
        if (!foreground.request()) return@withContext false
        foreground.awaitStarted(timeoutMs)
        if (started()) {
            true
        } else {
            foreground.missed()
            false
        }
    }

    override fun installAllowed(): Boolean = appContext.packageManager.canRequestPackageInstalls()

    override fun freeCacheBytes(): Long = appContext.cacheDir.usableSpace

    override fun transferFile(): File = UpdateFiles.transferFile(appContext)

    private fun started(): Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
}

/** Signing certificates as lowercase hex SHA-256 of each certificate's encoding. */
internal object SigningCertificates {
    /**
     * The current signer set. On API 28+ that is `apkContentsSigners`, which never carries
     * the rotation history (whose order would otherwise matter). Null or empty is unknown.
     */
    fun of(info: PackageInfo): Set<String>? {
        val signatures: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        if (signatures.isNullOrEmpty()) return null
        return signatures.mapTo(HashSet()) { digest(it.toByteArray()) }
    }

    @Suppress("DEPRECATION")
    fun flags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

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
        val info = runCatching { packageManager.getPackageArchiveInfo(path, SigningCertificates.flags()) }.getOrNull() ?: return null
        val certificates = SigningCertificates.of(info) ?: return null
        return ArchiveFacts(info.packageName, SigningCertificates.versionCode(info), certificates)
    }
}

/** The running build. An unreadable signer set is empty, which no archive can match. */
fun runningFacts(context: Context): RunningFacts {
    val packageName = context.packageName
    val info = runCatching { context.packageManager.getPackageInfo(packageName, SigningCertificates.flags()) }.getOrNull()
    val certificates = info?.let(SigningCertificates::of).orEmpty()
    return RunningFacts(packageName, BuildConfig.VERSION_CODE.toLong(), certificates)
}

/** Hands a verified file to Android. Returns the PackageInstaller session id; throws when nothing was committed. */
fun interface SelfInstaller {
    fun install(file: File, size: Long, offeredVersionCode: Long): Int
}

class AndroidSelfInstaller(context: Context) : SelfInstaller {
    private val appContext = context.applicationContext

    override fun install(file: File, size: Long, offeredVersionCode: Long): Int {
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
                file.delete()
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
            runCatching { installer.abandonSession(sessionId) }
            throw failure
        }
        return sessionId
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
        IncidentJournal.install(context)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val offer = intent.getLongExtra(EXTRA_OFFER, -1L)
        FlickLog.i("update", "install status=$status session=$sessionId offer=$offer")
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (startConfirmation(context, intent)) {
                    UpdateJournal.offer(offer, UpdateOutcome.CONFIRM)
                    UpdateInstallEvents.emit(InstallEvent.Confirming(sessionId))
                } else {
                    fail(context, sessionId, offer)
                }
            }
            else -> fail(context, sessionId, offer)
        }
    }

    private fun fail(context: Context, sessionId: Int, offer: Long) {
        InstallMarkerStore(context).clear()
        UpdateJournal.offer(offer, UpdateOutcome.failed(UpdateFailure.INSTALL))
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
        const val ACTION = "com.flick.receiver.update.INSTALL_STATUS"
        const val EXTRA_OFFER = "com.flick.receiver.update.extra.OFFER"
    }
}

/** §8: the new build's first start after an update. */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        IncidentJournal.install(context)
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
    }

    private companion object {
        const val RELAUNCH_SENT = "sent"
        const val RELAUNCH_BLOCKED = "blocked"
        const val RELAUNCH_SKIPPED = "skipped"
    }
}

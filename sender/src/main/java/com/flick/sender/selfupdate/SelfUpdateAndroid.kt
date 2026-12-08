package com.flick.sender.selfupdate

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.flick.sender.BuildConfig
import com.flick.sender.FlickApplication
import com.flick.sender.R
import com.flick.sender.util.FlickLog
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.contentLength
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

private const val AREA = "selfupdate"

/** Builds the controller for a SELF_UPDATE build and keeps the periodic check scheduled. */
internal object SelfUpdates {
    fun create(context: Context, scope: CoroutineScope, phone: SelfUpdatePhone): SelfUpdateController {
        val app = context.applicationContext
        SelfUpdateSchedule.ensure(app)
        return SelfUpdateController(
            scope = scope,
            backend = AndroidSelfUpdateBackend(app, BuildConfig.UPDATE_REPO),
            store = PrefsSelfUpdateStore(app),
            phone = phone,
            clock = SystemClock::elapsedRealtime,
            log = { FlickLog.i(AREA, it) },
        )
    }

    fun controller(context: Context): SelfUpdateController? =
        (context.applicationContext as? FlickApplication)?.coordinator?.selfUpdate
}

/** Excluded from backup and device transfer: [pending] names a file on this phone only. */
internal class PrefsSelfUpdateStore(context: Context) : SelfUpdateStore {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override var autoInstall: Boolean
        get() = prefs.getBoolean(KEY_AUTO, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO, value).apply()
        }

    override var pending: ReleaseManifest?
        get() {
            val code = prefs.getLong(KEY_CODE, -1L)
            val name = prefs.getString(KEY_NAME, null)
            val commit = prefs.getString(KEY_COMMIT, null)
            val size = prefs.getLong(KEY_SIZE, -1L)
            val sha256 = prefs.getString(KEY_SHA, null)
            if (code <= 0L || name == null || commit == null || size <= 0L || sha256 == null) return null
            return ReleaseManifest(code, name, commit, size, sha256)
        }
        set(value) {
            val edit = prefs.edit()
            if (value == null) {
                edit.remove(KEY_CODE).remove(KEY_NAME).remove(KEY_COMMIT).remove(KEY_SIZE).remove(KEY_SHA)
            } else {
                edit.putLong(KEY_CODE, value.versionCode).putString(KEY_NAME, value.versionName)
                    .putString(KEY_COMMIT, value.commit).putLong(KEY_SIZE, value.size).putString(KEY_SHA, value.sha256)
            }
            edit.commit()
        }

    private companion object {
        const val PREFS = "flick_selfupdate"
        const val KEY_AUTO = "auto_install"
        const val KEY_CODE = "pending_version_code"
        const val KEY_NAME = "pending_version_name"
        const val KEY_COMMIT = "pending_commit"
        const val KEY_SIZE = "pending_size"
        const val KEY_SHA = "pending_sha256"
    }
}

internal class AndroidSelfUpdateBackend(
    private val context: Context,
    private val repo: String,
) : SelfUpdateBackend {
    override val runningVersionCode: Long = BuildConfig.VERSION_CODE.toLong()

    private val http: HttpClient by lazy {
        HttpClient(CIO) {
            // HttpRedirect refuses an https-to-http hop by default; the final URL is checked too.
            followRedirects = true
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                socketTimeoutMillis = SOCKET_TIMEOUT_MS
            }
        }
    }

    private val dir: File get() = File(context.noBackupFilesDir, DIR)

    private fun fileFor(manifest: ReleaseManifest) = File(dir, "flick-phone-${manifest.versionCode}.apk")

    override suspend fun fetchManifest(): ManifestFetch = withContext(Dispatchers.IO) {
        try {
            http.prepareGet(SelfUpdateUrls.manifest(repo)) {
                header(HttpHeaders.UserAgent, USER_AGENT)
                timeout { requestTimeoutMillis = MANIFEST_TIMEOUT_MS }
            }.execute { response ->
                when {
                    !response.landedOnHttps() -> ManifestFetch.Unreachable
                    response.status == HttpStatusCode.NotFound -> ManifestFetch.NotPublished
                    response.status != HttpStatusCode.OK -> ManifestFetch.Unreachable
                    else -> {
                        val bytes = response.bodyAsChannel().readCapped(ReleaseManifestFormat.MAX_MANIFEST_BYTES)
                        bytes?.let(ReleaseManifestFormat::parse)?.let(ManifestFetch::Found) ?: ManifestFetch.Malformed
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FlickLog.w(AREA, "manifest fetch failed error=${e.javaClass.simpleName}")
            ManifestFetch.Unreachable
        }
    }

    override suspend fun download(manifest: ReleaseManifest, onProgress: (bytes: Long) -> Unit): SelfUpdateProblem? {
        val target = fileFor(manifest)
        val part = File(dir, target.name + ".part")
        return withContext(Dispatchers.IO) {
            clear(keep = null)
            if (!dir.isDirectory && !dir.mkdirs()) return@withContext SelfUpdateProblem.STORAGE
            if (dir.usableSpace < SelfUpdatePolicy.storageNeeded(manifest.size)) return@withContext SelfUpdateProblem.STORAGE
            var done = false
            try {
                val problem = http.prepareGet(SelfUpdateUrls.apk(repo, manifest.versionCode)) {
                    header(HttpHeaders.UserAgent, USER_AGENT)
                    timeout { requestTimeoutMillis = DOWNLOAD_TIMEOUT_MS }
                }.execute { response ->
                    when {
                        !response.landedOnHttps() || response.status != HttpStatusCode.OK -> SelfUpdateProblem.DOWNLOAD
                        (response.contentLength() ?: manifest.size) > manifest.size -> SelfUpdateProblem.TOO_LARGE
                        else -> receive(response.bodyAsChannel(), part, manifest, onProgress)
                    }
                }
                if (problem != null) return@withContext problem
                if (!part.renameTo(target)) return@withContext SelfUpdateProblem.STORAGE
                done = true
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                FlickLog.w(AREA, "download failed error=${e.javaClass.simpleName}")
                SelfUpdateProblem.DOWNLOAD
            } catch (e: Exception) {
                FlickLog.w(AREA, "download failed error=${e.javaClass.simpleName}")
                SelfUpdateProblem.DOWNLOAD
            } finally {
                part.delete()
                if (!done) target.delete()
            }
        }
    }

    /** Writes at most [ReleaseManifest.size] bytes, hashing as it goes; null when the file is whole and matches. */
    private suspend fun receive(
        channel: ByteReadChannel,
        part: File,
        manifest: ReleaseManifest,
        onProgress: (Long) -> Unit,
    ): SelfUpdateProblem? {
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var reported = -1L
        FileOutputStream(part).use { out ->
            val buffer = ByteArray(COPY_BUFFER)
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read < 0) break
                if (read == 0) {
                    if (channel.isClosedForRead) break else continue
                }
                if (written + read > manifest.size) return SelfUpdateProblem.TOO_LARGE
                out.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                written += read
                if (written - reported >= PROGRESS_STEP || written == manifest.size) {
                    reported = written
                    withContext(Dispatchers.Main) { onProgress(written) }
                }
            }
            out.fd.sync()
        }
        if (written != manifest.size) return SelfUpdateProblem.DOWNLOAD
        if (hex(digest.digest()) != manifest.sha256) return SelfUpdateProblem.HASH
        return null
    }

    override suspend fun hasDownload(manifest: ReleaseManifest): Boolean = withContext(Dispatchers.IO) {
        fileFor(manifest).let { it.isFile && it.length() == manifest.size }
    }

    override suspend fun verify(manifest: ReleaseManifest): SelfUpdateProblem? = withContext(Dispatchers.IO) {
        val file = fileFor(manifest)
        if (!file.isFile) return@withContext SelfUpdateProblem.HASH
        val sha256 = runCatching { sha256Of(file) }.getOrNull()
        SelfUpdateVerification.verify(manifest, file.length(), sha256, runningFacts()) { inspect(file) }
    }

    private fun inspect(file: File): ArchiveFacts? {
        val info = runCatching {
            context.packageManager.getPackageArchiveInfo(file.path, SigningCertificates.archiveFlags())
        }.getOrNull() ?: return null
        val certificates = SigningCertificates.of(info) ?: return null
        return ArchiveFacts(info.packageName, SigningCertificates.versionCode(info), certificates)
    }

    private fun runningFacts(): RunningFacts {
        val info = runCatching {
            context.packageManager.getPackageInfo(context.packageName, SigningCertificates.installedFlags())
        }.getOrNull()
        return RunningFacts(context.packageName, runningVersionCode, info?.let(SigningCertificates::of).orEmpty())
    }

    override suspend fun stage(manifest: ReleaseManifest): Int = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        // A session left waiting for a confirmation nobody gave would otherwise outlive this one.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val file = fileFor(manifest)
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(manifest.size)
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite(SESSION_ENTRY, 0, manifest.size).use { out ->
                    file.inputStream().use { it.copyTo(out, COPY_BUFFER) }
                    session.fsync(out)
                }
            }
        } catch (failure: Throwable) {
            abandon(sessionId)
            throw failure
        }
        sessionId
    }

    override fun commit(sessionId: Int, versionCode: Long) {
        val installer = context.packageManager.packageInstaller
        try {
            installer.openSession(sessionId).use { session ->
                val intent = Intent(context, SelfUpdateInstallReceiver::class.java)
                    .setAction(SelfUpdateInstallReceiver.ACTION)
                    .putExtra(SelfUpdateInstallReceiver.EXTRA_VERSION, versionCode)
                // Mutable so PackageInstaller can fill in the status extras; explicit, so
                // nothing else can receive it.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pending.intentSender)
            }
        } catch (failure: Throwable) {
            abandon(sessionId)
            throw failure
        }
    }

    override fun abandon(sessionId: Int) {
        runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
    }

    override suspend fun discard(keep: ReleaseManifest?) {
        withContext(Dispatchers.IO) { clear(keep) }
        SelfUpdateNotice.cancel(context)
    }

    private fun clear(keep: ReleaseManifest?) {
        val kept = keep?.let(::fileFor)?.name
        val leftovers = dir.listFiles().orEmpty().filter { it.name != kept }
        var deleted = 0
        for (file in leftovers) if (file.deleteRecursively()) deleted++
        if (leftovers.isNotEmpty()) FlickLog.i(AREA, "sweep leftovers=${leftovers.size} deleted=$deleted")
    }

    override fun unmetered(): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager?.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }.getOrDefault(false)

    override fun installAllowed(): Boolean = context.packageManager.canRequestPackageInstalls()

    private fun HttpResponse.landedOnHttps(): Boolean = call.request.url.protocol == URLProtocol.HTTPS

    private suspend fun ByteReadChannel.readCapped(limit: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(1_024)
        while (true) {
            val read = readAvailable(chunk, 0, chunk.size)
            if (read < 0) break
            if (read == 0) {
                if (isClosedForRead) break else continue
            }
            if (out.size() + read > limit) return null
            out.write(chunk, 0, read)
        }
        return out.toByteArray()
    }

    private companion object {
        const val DIR = "selfupdate"
        const val SESSION_ENTRY = "flick-phone.apk"
        const val USER_AGENT = "Flick-Android"
        const val COPY_BUFFER = 64 * 1024
        const val PROGRESS_STEP = 256L * 1024
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val SOCKET_TIMEOUT_MS = 30_000L
        const val MANIFEST_TIMEOUT_MS = 30_000L
        const val DOWNLOAD_TIMEOUT_MS = 20L * 60 * 1000
    }
}

private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return hex(digest.digest())
}

/** Signing certificates as the TV reads them (receiver SigningCertificates). */
internal object SigningCertificates {
    /** On API 28+ `apkContentsSigners`, which never carries rotation history; legacy `signatures` only where that is missing. */
    fun of(info: PackageInfo): Set<String>? {
        val current: Array<Signature>? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.signingInfo?.apkContentsSigners else null
        @Suppress("DEPRECATION")
        val signatures = current?.takeIf { it.isNotEmpty() } ?: info.signatures
        if (signatures.isNullOrEmpty()) return null
        return signatures.mapTo(HashSet()) { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }
    }

    @Suppress("DEPRECATION")
    fun installedFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    /** On API 28–30 `getPackageArchiveInfo` collects certificates only when GET_SIGNATURES is also set. */
    @Suppress("DEPRECATION")
    fun archiveFlags(): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> PackageManager.GET_SIGNING_CERTIFICATES
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        else -> PackageManager.GET_SIGNATURES
    }

    fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
}

/** PackageInstaller's answer for a commit. Success is never seen: Android stops this process. */
class SelfUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val version = intent.getLongExtra(EXTRA_VERSION, -1L)
        FlickLog.i(AREA, "install status=$status session=$sessionId version=$version")
        val controller = SelfUpdates.controller(context)
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = confirmation(intent)
                val shown = when {
                    confirm == null -> false
                    controller?.inForeground == true -> startConfirmation(context, confirm) ||
                        SelfUpdateNotice.post(context, confirm)
                    else -> SelfUpdateNotice.post(context, confirm)
                }
                controller?.onInstallEvent(
                    if (shown) SelfInstallEvent.Confirming(sessionId) else SelfInstallEvent.Failed(sessionId),
                )
                if (!shown && sessionId >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
            }
            else -> {
                controller?.onInstallEvent(SelfInstallEvent.Failed(sessionId))
                if (sessionId >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
            }
        }
    }

    private fun confirmation(intent: Intent): Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
    } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(Intent.EXTRA_INTENT)
    }

    // The intent comes from PackageInstaller through this app's own explicit, non-exported
    // receiver; it is Android's install confirmation screen.
    @SuppressLint("UnsafeIntentLaunch")
    private fun startConfirmation(context: Context, confirm: Intent): Boolean =
        runCatching { context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { FlickLog.w(AREA, "confirmation did not start error=${it.javaClass.simpleName}") }
            .isSuccess

    companion object {
        const val ACTION = "com.flick.sender.selfupdate.INSTALL_STATUS"
        const val EXTRA_VERSION = "com.flick.sender.selfupdate.extra.VERSION"
    }
}

/** "Tap to finish updating Flick", when Android wants a confirmation while Flick is not in front. */
internal object SelfUpdateNotice {
    private const val CHANNEL_ID = "flick_updates"
    private const val NOTIFICATION_ID = 7_301
    private const val REQUEST_CODE = 7_301

    /** False when it could not be shown. */
    @SuppressLint("UnsafeIntentLaunch")
    fun post(context: Context, confirm: Intent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.self_update_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.self_update_channel_desc)
                setShowBadge(false)
            },
        )
        val open = PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(context.getString(R.string.self_update_notice_title))
            .setContentText(context.getString(R.string.self_update_notice_text))
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        return try {
            manager.notify(NOTIFICATION_ID, notification)
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }
}

/** The periodic check: every 12 hours on an unmetered network with the battery not low. */
internal object SelfUpdateSchedule {
    private const val JOB_ID = 7_301
    private const val PERIOD_MS = 12L * 60 * 60 * 1000

    fun ensure(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, SelfUpdateJobService::class.java))
            .setPeriodic(PERIOD_MS)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresBatteryNotLow(true)
            .setPersisted(true)
            .build()
        val result = runCatching { scheduler.schedule(job) }.getOrDefault(JobScheduler.RESULT_FAILURE)
        FlickLog.i(AREA, "schedule result=${if (result == JobScheduler.RESULT_SUCCESS) "ok" else "failed"}")
    }
}

class SelfUpdateJobService : JobService() {
    private var run: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? FlickApplication ?: return false
        val controller = app.coordinator.selfUpdate ?: return false
        // Not called after onStopJob cancels the run: Android has already let the job go.
        run = app.applicationScope.launch {
            controller.runScheduled()
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        run?.cancel()
        run = null
        return true
    }
}

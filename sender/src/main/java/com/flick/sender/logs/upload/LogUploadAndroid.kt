package com.flick.sender.logs.upload

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.flick.sender.BuildConfig
import com.flick.sender.FlickApplication
import com.flick.sender.logs.LogBundle
import com.flick.sender.logs.LogMasker
import com.flick.sender.logs.PhoneLogs
import com.flick.sender.logs.TvLogs
import com.flick.sender.util.FlickLog
import com.flick.sender.util.IncidentJournal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference

private const val AREA = "upload"

/** What the upload needs of the coordinator. Main-confined. */
internal interface LogUploadPhone {
    /** The same predicate the TV-logs refresh waits on: casting or starting, TV update, TV setup, phone self-update. */
    fun busy(): Boolean
}

/** Builds the controller of a LOG_UPLOAD build. */
internal object LogUploads {
    const val DIR = "log-upload"

    fun create(context: Context, scope: CoroutineScope, phone: LogUploadPhone, tvLogs: TvLogs): LogUploadController {
        val app = context.applicationContext
        val dir = File(app.noBackupFilesDir, DIR)
        val vault = KeystoreTokenVault(dir)
        val api = GitHubApi(KtorTransport(), userAgent())
        val uploader = LogUploader(dir, vault, api, AndroidUploadHost(app, phone, tvLogs), System::currentTimeMillis)
        return LogUploadController(
            scope = scope,
            vault = vault,
            uploader = uploader,
            api = api,
            schedule = JobUploadSchedule(app),
            clock = System::currentTimeMillis,
            log = { FlickLog.i(AREA, it) },
        )
    }

    fun controller(context: Context): LogUploadController? =
        (context.applicationContext as? FlickApplication)?.coordinator?.logUpload

    fun userAgent() = "Flick/${BuildConfig.VERSION_NAME}"

    /** Unknown counts as metered. */
    fun metered(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager?.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
    }.getOrDefault(true)

    /** Unknown counts as roaming. */
    fun roaming(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager?.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) != true
    }.getOrDefault(true)
}

/** A run's sources on the phone: its own report sections and each paired TV's copy, live where it can be. */
internal class AndroidUploadHost(
    private val context: Context,
    private val phone: LogUploadPhone,
    private val tvLogs: TvLogs,
) : UploadHost {

    override suspend fun busy(): Boolean = withContext(Dispatchers.Main) { phone.busy() }

    override suspend fun collect(): UploadCollection {
        // Main only for the TV logs' own state; their copies are read on IO inside.
        val collected = withContext(Dispatchers.Main) { tvLogs.collect(live = !phone.busy()) }
        val now = System.currentTimeMillis()
        // The block always finishes, but withContext drops its result when the caller is cancelled
        // on the way back, so the segments are held here to be closed then.
        val opened = AtomicReference<PhoneLogs.UploadSections?>(null)
        val own = try {
            withContext(NonCancellable + Dispatchers.IO) {
                PhoneLogs.uploadSections(context, collected.app).also { opened.set(it) }
            }
        } catch (e: Throwable) {
            opened.getAndSet(null)?.close()
            throw e
        }
        try {
            currentCoroutineContext().ensureActive()
            return withContext(Dispatchers.Default) {
                val devices = ArrayList<BatchDevice>()
                devices += BatchDevice("phone", "phone", own.sections)
                collected.tvs.forEachIndexed { index, (tvId, tv) ->
                    val text = when (tv) {
                        is LogBundle.Tv.Live -> tv.logs.text
                        is LogBundle.Tv.Copy -> tv.copy.text
                        is LogBundle.Tv.TooOld -> tv.copy?.text
                        LogBundle.Tv.NoCopy -> null
                    } ?: return@forEachIndexed
                    devices += BatchDevice(tvId, "TV ${index + 1}", ReportSections.parse(text))
                }
                UploadCollection(
                    phone = PhoneLogs.bundlePhone(),
                    zone = LogBundle.offset(ZoneId.systemDefault(), now),
                    tvStatus = collected.tvs.map { LogBundle.status(it.second, now) },
                    devices = devices,
                    masker = LogMasker(collected.names, collected.formerNames),
                    close = own.close,
                )
            }
        } catch (e: Throwable) {
            own.close()
            throw e
        }
    }

    override fun metered(): Boolean = LogUploads.metered(context)

    override fun roaming(): Boolean = LogUploads.roaming(context)

    override fun journal(fields: Array<Pair<String, Any?>>) = IncidentJournal.record("log_upload", *fields)

    override fun log(message: String) = FlickLog.i(AREA, message)
}

/**
 * Every 24 h (flex 4 h) on any network but a roaming one, with the battery not low, kept
 * across reboots; busy runs back off 30 min, linearly. Not "unmetered": Android counts a VPN
 * as metered for this app, and a metered run sends at most 1 MiB instead.
 */
internal class JobUploadSchedule(private val context: Context) : UploadSchedule {

    override fun ensure() {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val job = job(context)
        val existing = runCatching { scheduler.getPendingJob(JOB_ID) }.getOrNull()
        if (existing != null && sameShape(existing, job)) return
        val result = runCatching { scheduler.schedule(job) }.getOrDefault(JobScheduler.RESULT_FAILURE)
        FlickLog.i(AREA, "schedule result=${if (result == JobScheduler.RESULT_SUCCESS) "ok" else "failed"} replaced=${existing != null}")
    }

    override fun cancel() {
        runCatching { context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
    }

    companion object {
        const val JOB_ID = 7_302
        const val PERIOD_MS = 24L * 60 * 60 * 1000
        const val FLEX_MS = 4L * 60 * 60 * 1000
        const val BACKOFF_MS = 30L * 60 * 1000

        fun job(context: Context): JobInfo = JobInfo.Builder(JOB_ID, ComponentName(context, LogUploadJobService::class.java))
            .setPeriodic(PERIOD_MS, FLEX_MS)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NOT_ROAMING)
            .setRequiresBatteryNotLow(true)
            .setPersisted(true)
            .setBackoffCriteria(BACKOFF_MS, JobInfo.BACKOFF_POLICY_LINEAR)
            .build()

        @Suppress("DEPRECATION")
        private fun sameShape(a: JobInfo, b: JobInfo): Boolean =
            a.service == b.service && a.isPeriodic == b.isPeriodic && a.intervalMillis == b.intervalMillis &&
                a.flexMillis == b.flexMillis && a.networkType == b.networkType &&
                a.isRequireBatteryNotLow == b.isRequireBatteryNotLow && a.isPersisted == b.isPersisted &&
                a.initialBackoffMillis == b.initialBackoffMillis && a.backoffPolicy == b.backoffPolicy
    }
}

class LogUploadJobService : JobService() {
    private var run: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!BuildConfig.LOG_UPLOAD) return false
        val app = application as? FlickApplication ?: return false
        val controller = app.coordinator.logUpload ?: return false
        // Not called after onStopJob cancels the run: Android has already let the job go.
        run = app.applicationScope.launch {
            val again = controller.runScheduled()
            jobFinished(params, again)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        run?.cancel()
        run = null
        LogUploads.controller(this)?.interrupt()
        return true
    }
}

package com.flick.sender.logs

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationManagerCompat
import com.flick.sender.BuildConfig
import com.flick.sender.NetworkUtils
import com.flick.sender.WifiBand
import com.flick.sender.logs.upload.BatchSection
import com.flick.sender.util.FlickLog
import com.flick.sender.util.IncidentJournal
import java.io.File
import java.time.ZoneId

/** The phone's own logs: what it keeps (contract §2) and its device report (§3–4). */
internal object PhoneLogs {

    const val DIR = "flick-log"
    private const val CRASH_FLUSH_MS = 500L
    private const val CRASH_JOURNAL_MS = 250L
    private const val READ_WAIT_MS = 2_000L

    /** Starts the detailed log on disk and the crash recorder. Call once, at process start. */
    fun install(context: Context) {
        val dir = runCatching { File(context.applicationContext.noBackupFilesDir, DIR) }.getOrNull() ?: return
        val disk = DiskLog(dir)
        FlickLog.persistTo(disk)
        installCrashRecorder(disk)
    }

    /** Chains the crash recorder, writing to [disk], in front of the current default handler. */
    @VisibleForTesting
    internal fun installCrashRecorder(disk: DiskLog) {
        CrashRecorder.install(
            record = { main, error ->
                val thread = if (main) "main" else "other"
                val type = CrashRecorder.typeName(error)
                IncidentJournal.record("crash", "thread" to thread, "type" to type)
                disk.appendAll(CrashRecorder.diskLines(System.currentTimeMillis(), main, error), urgent = true)
                disk.flushSync(CRASH_FLUSH_MS)
                // The journal writes on its own thread; a read queued behind the crash line
                // returns only once that line is on disk.
                IncidentJournal.lines(CRASH_JOURNAL_MS)
            },
            isMain = { it === Looper.getMainLooper().thread },
        )
    }

    /** The phone's device report. Blocking: call off the main thread. [app] are the coordinator's snapshot keys. */
    fun report(context: Context, app: List<Pair<String, Any?>>): String {
        val journal = IncidentJournal.lines(READ_WAIT_MS)
        // Newest segments only: the report keeps at most its own cap, so the rest would be cut anyway.
        val log = FlickLog.diskLog()?.readNewest(DeviceReport.MAX_BYTES.toLong(), READ_WAIT_MS)
        val system = SystemLog.read()
        return DeviceReport.build(
            listOf(
                DeviceReport.Section("snapshot", snapshotLines(context, app)),
                DeviceReport.Section("journal", journal.orEmpty(), unavailable = if (journal == null) "journal busy" else null),
                DeviceReport.Section("log", log.orEmpty(), unavailable = if (log == null) "log busy" else null),
                exits(context),
                systemSection(system),
            ),
        )
    }

    /**
     * The phone's sections for a log upload (log-upload contract §6.1), in report order. The
     * log is read from its segments as the batch walks it; [UploadSections.close] releases them.
     * Blocking: call off the main thread.
     */
    fun uploadSections(context: Context, app: List<Pair<String, Any?>>): UploadSections {
        val snapshot = snapshotLines(context, app)
        val journal = IncidentJournal.lines(READ_WAIT_MS)
        val exits = exits(context)
        val system = systemSection(SystemLog.read())
        // Opened last, so nothing between opening and handing them over can fail.
        val segments = FlickLog.diskLog()?.segments(READ_WAIT_MS)
        val sections = listOf(
            BatchSection("snapshot", snapshot.asSequence()),
            BatchSection("journal", journal.orEmpty().asSequence(), if (journal == null) "journal busy" else null),
            BatchSection("log", segments?.lines() ?: emptySequence(), if (segments == null) "log busy" else null),
            BatchSection("exits", exits.lines.asSequence(), exits.unavailable),
            BatchSection("system", system.lines.asSequence(), system.unavailable),
        )
        return UploadSections(sections) { segments?.close() }
    }

    class UploadSections(val sections: List<BatchSection>, val close: () -> Unit)

    private fun snapshotLines(context: Context, app: List<Pair<String, Any?>>): List<String> =
        Snapshot.lines(snapshot(context) + phoneKeys(context) + app)

    private fun systemSection(system: SystemLog.Result): DeviceReport.Section = when (system) {
        is SystemLog.Result.Lines -> DeviceReport.Section("system", system.lines)
        is SystemLog.Result.Unavailable -> DeviceReport.Section("system", emptyList(), unavailable = system.why)
    }

    fun bundlePhone(): LogBundle.Phone = LogBundle.Phone(
        BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), Build.VERSION.RELEASE.orEmpty(),
        Build.MANUFACTURER.orEmpty(), Build.MODEL.orEmpty(),
    )

    /** §4's keys both apps write. */
    private fun snapshot(context: Context): List<Pair<String, Any?>> {
        val now = System.currentTimeMillis()
        val link = runCatching { NetworkUtils.getWifiLinkInfo(context) }.getOrNull()
        val band = when (link?.band) {
            WifiBand.GHZ_24 -> "2.4"
            WifiBand.GHZ_5 -> "5"
            WifiBand.GHZ_6 -> "6"
            null -> "none"
        }
        return listOf(
            "app" to BuildConfig.VERSION_NAME,
            "version_code" to BuildConfig.VERSION_CODE,
            "build" to BuildConfig.BUILD_TYPE,
            "android" to Build.VERSION.RELEASE,
            "sdk" to Build.VERSION.SDK_INT,
            "device" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "uptime_min" to SystemClock.elapsedRealtime() / 60_000L,
            "now" to DiskLog.iso(now),
            "zone" to LogBundle.offset(ZoneId.systemDefault(), now),
            "wifi_band" to band,
            "wifi_mhz" to link?.frequencyMhz,
            "wifi_rssi_dbm" to link?.rssiDbm,
            "wifi_link_mbps" to link?.linkSpeedMbps,
            "vpn" to runCatching { vpn(context) }.getOrNull(),
        )
    }

    private fun phoneKeys(context: Context): List<Pair<String, Any?>> {
        val power = context.getSystemService(PowerManager::class.java)
        return listOf(
            "battery_unrestricted" to runCatching { power?.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull(),
            "battery_saver" to runCatching { power?.isPowerSaveMode }.getOrNull(),
            "notifications" to runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrNull(),
        )
    }

    private fun vpn(context: Context): Boolean? {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun exits(context: Context): DeviceReport.Section {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return DeviceReport.Section("exits", emptyList(), unavailable = "needs Android 11", oldestFirst = false)
        }
        return runCatching { DeviceReport.Section("exits", exitLines(context), oldestFirst = false) }
            .getOrElse { DeviceReport.Section("exits", emptyList(), unavailable = it.javaClass.simpleName, oldestFirst = false) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun exitLines(context: Context): List<String> {
        val activity = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val records = activity.getHistoricalProcessExitReasons(context.packageName, 0, ExitLines.MAX_RECORDS)
        val lines = ArrayList<String>()
        for (record in records) {
            lines += ExitLines.format(
                record.timestamp, record.reason, record.status, record.importance, record.pss, record.rss, record.description,
            )
            if (record.reason == ApplicationExitInfo.REASON_ANR) {
                runCatching { record.traceInputStream?.let { lines += ExitLines.trace(it) } }
            }
        }
        return lines
    }
}

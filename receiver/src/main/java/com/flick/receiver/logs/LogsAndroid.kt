package com.flick.receiver.logs

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import androidx.annotation.VisibleForTesting
import com.flick.receiver.BuildConfig
import com.flick.receiver.summon.OpenForCastsStore
import com.flick.receiver.util.DetailedLog
import com.flick.receiver.util.IncidentJournal
import com.flick.receiver.util.LogStamp
import com.flick.receiver.util.WifiTelemetry
import java.io.InputStream
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Builds this TV's §3 device report from Android. Every read is best-effort. */
class ReceiverLogsHost(
    context: Context,
    private val pairedCount: () -> Int,
) : LogsHost {
    private val context = context.applicationContext

    override val versionCode: Long = BuildConfig.VERSION_CODE.toLong()
    override val versionName: String = BuildConfig.VERSION_NAME

    override fun report(): String {
        val snapshot = ReportSection("snapshot", Snapshot.lines(snapshot()))
        val journal = IncidentJournal.lines(SOURCE_WAIT_MS)?.let { ReportSection("journal", it) }
            ?: ReportSection("journal", emptyList(), unavailable = "journal not readable")
        val exits = exits()
        val system = OwnLogcat.read()
        // The log is read last, to the room the rest leave it: anything more would only be cut.
        val room = DeviceReport.roomFor("log", listOf(snapshot, journal, exits, system))
        val log = DetailedLog.read(SOURCE_WAIT_MS, room)?.let { ReportSection("log", it.section()) }
            ?: ReportSection("log", emptyList(), unavailable = "log not readable")
        return DeviceReport.assemble(listOf(snapshot, journal, log, exits, system))
    }

    private fun snapshot(): List<Pair<String, String?>> {
        val pairs = ArrayList<Pair<String, String?>>()
        fun put(key: String, read: () -> Any?) {
            pairs += key to runCatching { read()?.toString() }.getOrNull()
        }
        val now = System.currentTimeMillis()
        put("app") { BuildConfig.VERSION_NAME }
        put("version_code") { BuildConfig.VERSION_CODE }
        put("build") { BuildConfig.BUILD_TYPE }
        put("android") { Build.VERSION.RELEASE }
        put("sdk") { Build.VERSION.SDK_INT }
        put("device") { "${Build.MANUFACTURER} ${Build.MODEL}" }
        put("uptime_min") { SystemClock.elapsedRealtime() / 60_000 }
        put("now") { LogStamp.utc(now) }
        put("zone") { Snapshot.zone(TimeZone.getDefault().getOffset(now) / 1000) }
        val wifi = runCatching { WifiTelemetry.read(context) }
        put("wifi_band") { wifi.getOrThrow().let { Snapshot.wifiBand(it?.frequencyMhz) } }
        put("wifi_mhz") { wifi.getOrThrow()?.frequencyMhz ?: "none" }
        put("wifi_rssi_dbm") { wifi.getOrThrow()?.rssiDbm ?: "none" }
        put("wifi_link_mbps") { wifi.getOrThrow()?.linkSpeedMbps ?: "none" }
        put("vpn") {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ?: false
        }
        put("open_when_cast") { OpenForCastsStore(context).enabled }
        put("overlay_allowed") { Settings.canDrawOverlays(context) }
        put("install_allowed") { context.packageManager.canRequestPackageInstalls() }
        put("paired_phones") { pairedCount() }
        val display = runCatching { context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) }.getOrNull()
        put("display") { display?.mode?.let { Snapshot.display(it.physicalWidth, it.physicalHeight, it.refreshRate) } }
        put("hdr") {
            @Suppress("DEPRECATION")
            display?.hdrCapabilities?.supportedHdrTypes.let(Snapshot::hdr)
        }
        put("dv_decoder") {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals(DV_MIME, ignoreCase = true) }
            }
        }
        put("free_storage_mb") { StatFs(context.filesDir.path).availableBytes / (1024 * 1024) }
        return pairs
    }

    private fun exits(): ReportSection {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ReportSection("exits", emptyList(), unavailable = "needs Android 11, this is sdk ${Build.VERSION.SDK_INT}")
        }
        val infos = runCatching {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, ExitLines.MAX_RECORDS)
        }.getOrElse { return ReportSection("exits", emptyList(), unavailable = "exit history not readable") }
        val lines = infos.sortedByDescending { it.timestamp }.take(ExitLines.MAX_RECORDS).flatMap { info ->
            val trace = if (info.reason == ExitLines.REASON_ANR) {
                runCatching { info.traceInputStream?.use { ExitLines.traceLines(readAtMost(it, ExitLines.MAX_TRACE_BYTES)) } }
                    .getOrNull().orEmpty()
            } else {
                emptyList()
            }
            ExitLines.format(
                ExitRecord(info.timestamp, info.reason, info.status, info.importance, info.pss, info.rss, info.description, trace),
            )
        }
        return ReportSection("exits", lines, newestFirst = true)
    }

    private companion object {
        const val SOURCE_WAIT_MS = 2_000L
        const val DV_MIME = "video/dolby-vision"

        fun readAtMost(input: InputStream, limit: Int): ByteArray {
            val out = ByteArray(limit)
            var got = 0
            while (got < limit) {
                val count = input.read(out, got, limit - got)
                if (count < 0) break
                got += count
            }
            return out.copyOf(got)
        }
    }
}

/** §2.5: this app's own lines from Android's log; an app without `READ_LOGS` sees only its UID's. */
internal object OwnLogcat {
    const val BUDGET_MS = 3_000L
    const val MAX_BYTES = 512 * 1024

    private val BASE = listOf("logcat", "-d", "-v", "threadtime", "-v", "UTC", "-v", "year", "-t", "3000")
    private val BUFFERS = listOf("-b", "main", "-b", "system", "-b", "crash")
    private val FILTER = listOf("FlickPhone:S", "FlickTV:S", "FlickJournal:S", "*:W")

    @VisibleForTesting
    internal val PRIMARY = BASE + BUFFERS + FILTER

    @VisibleForTesting
    internal val FALLBACK = BASE + FILTER

    @VisibleForTesting
    internal class Attempt(val exit: Int?, val text: String)

    fun read(): ReportSection {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BUDGET_MS)
        var attempt = run(PRIMARY, deadline)
        if (attempt != null && attempt.exit != null && attempt.exit != 0 && remainingMs(deadline) > 0) {
            attempt = run(FALLBACK, deadline)
        }
        return when {
            attempt == null -> ReportSection("system", emptyList(), unavailable = "logcat did not start")
            attempt.exit == 0 || (attempt.exit == null && attempt.text.isNotEmpty()) ->
                ReportSection("system", attempt.text.split('\n').dropLastWhile { it.isEmpty() })
            attempt.exit == null -> ReportSection("system", emptyList(), unavailable = "logcat timed out")
            else -> ReportSection("system", emptyList(), unavailable = "logcat exit=${attempt.exit}")
        }
    }

    /** Null when the process could not be started; [Attempt.exit] null when it ran past [deadline]. */
    @VisibleForTesting
    internal fun run(command: List<String>, deadline: Long): Attempt? {
        val process = runCatching { ProcessBuilder(command).redirectErrorStream(true).start() }.getOrNull() ?: return null
        val sink = NewestBytes(MAX_BYTES)
        val reader = thread(isDaemon = true, name = "flick-logcat") {
            runCatching {
                process.inputStream.use { input ->
                    val buffer = ByteArray(8 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        synchronized(sink) { sink.write(buffer, 0, count) }
                    }
                }
            }
        }
        val finished = runCatching { process.waitFor(remainingMs(deadline).coerceAtLeast(1L), TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) process.destroyForcibly()
        reader.join(READER_JOIN_MS)
        val exit = if (finished) runCatching { process.exitValue() }.getOrNull() else null
        return Attempt(exit, synchronized(sink) { sink.text() })
    }

    private const val READER_JOIN_MS = 250L

    private fun remainingMs(deadline: Long): Long = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
}

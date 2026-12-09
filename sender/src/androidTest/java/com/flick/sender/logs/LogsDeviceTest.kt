package com.flick.sender.logs

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flick.sender.FlickApplication
import com.flick.sender.util.FlickLog
import com.flick.sender.util.IncidentJournal
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * The parts of the logs contract (docs/design/logs-channel.md) that only a real Android build
 * can answer: logcat without READ_LOGS, exit history, the crash handler writing to storage, and
 * the FileProvider grant another uid reads through.
 */
@RunWith(AndroidJUnit4::class)
class LogsDeviceTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val run = UUID.randomUUID().toString().replace("-", "").take(12)
    private var originalHandler: Thread.UncaughtExceptionHandler? = null

    @Before
    fun saveHandler() {
        originalHandler = Thread.getDefaultUncaughtExceptionHandler()
    }

    @After
    fun restoreHandler() {
        Thread.setDefaultUncaughtExceptionHandler(originalHandler)
    }

    @Test
    fun systemLogReadsOwnLinesWithoutReadLogs() {
        val marker = "logs-probe-$run"
        val silenced = "silenced-$run"
        Log.w(TEST_TAG, marker)
        FlickLog.w("test", silenced)

        var used: List<String>? = null
        var lines: List<String> = emptyList()
        // logd takes a moment to make a just-written line visible to a reader.
        for (attempt in 1..5) {
            val result = SystemLog.read(run = { command, timeoutMs ->
                SystemLog.run(command, timeoutMs).also { if (it is SystemLog.Result.Lines) used = command }
            })
            if (result is SystemLog.Result.Lines) {
                lines = result.lines
                if (lines.any { marker in it }) break
            } else {
                Log.i(PROBE_TAG, "attempt=$attempt unavailable=${(result as SystemLog.Result.Unavailable).why}")
            }
            Thread.sleep(500)
        }
        val primary = SystemLog.run(SystemLog.PRIMARY)
        val buffers = when (used) {
            SystemLog.PRIMARY -> "primary"
            SystemLog.FALLBACK -> "fallback"
            else -> "none"
        }
        val primaryAlone = if (primary is SystemLog.Result.Unavailable) primary.why else "ok"
        val probe = "buffers=$buffers primary_alone=$primaryAlone sdk=${Build.VERSION.SDK_INT} lines=${lines.size}"
        Log.i(PROBE_TAG, probe)

        assertTrue("no logcat command succeeded: $probe", buffers != "none")
        assertTrue("own Log.w line missing from the system section: $probe", lines.any { marker in it })
        assertFalse("a ${FlickLog.TAG} line was not silenced: $probe", lines.any { silenced in it })
    }

    @Test
    fun exitHistoryReadsOrSaysUnavailable() {
        val exits = sections(PhoneLogs.report(context, emptyList())).getValue("exits")
        assertTrue("exits section is empty", exits.isNotEmpty())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val records = exits.filterNot { it.startsWith("  ") }
            assertTrue(
                "exit history did not read: $exits",
                records == listOf("(none)") || records.all { RECORD.matches(it) },
            )
        } else {
            assertEquals(listOf("(unavailable: needs Android 11)"), exits)
        }
        Log.i(PROBE_TAG, "exits sdk=${Build.VERSION.SDK_INT} first=${exits.first().take(60)}")
    }

    @Test
    fun crashHandlerWritesJournalAndStackThenChains() {
        val disk = assertNotNullOf("FlickApplication did not start the detailed log", FlickLog.diskLog())
        val calls = ArrayList<Pair<Thread, Throwable>>()
        val fake = Thread.UncaughtExceptionHandler { thread, error -> synchronized(calls) { calls += thread to error } }
        Thread.setDefaultUncaughtExceptionHandler(fake)
        PhoneLogs.installCrashRecorder(disk)
        val installed = Thread.getDefaultUncaughtExceptionHandler()
        assertNotNull(installed)
        assertNotSame("the recorder did not chain itself in front", fake, installed)

        val crashLine = Regex("""^\S+ crash thread=other type=IllegalStateException$""")
        val before = IncidentJournal.lines(JOURNAL_WAIT_MS).orEmpty().count { crashLine.matches(it) }
        val error = IllegalStateException("logs-crash-$run", RuntimeException("logs-cause-$run"))
        installed!!.uncaughtException(Thread.currentThread(), error)

        synchronized(calls) {
            assertEquals("previous handler calls", 1, calls.size)
            assertSame(Thread.currentThread(), calls[0].first)
            assertSame(error, calls[0].second)
        }

        // Read the files themselves: the handler must already have flushed them.
        val dir = File(context.noBackupFilesDir, PhoneLogs.DIR)
        val onDisk = listOf(DiskLog.PREVIOUS, DiskLog.CURRENT).flatMap { name ->
            File(dir, name).takeIf { it.exists() }?.readLines().orEmpty()
        }
        val crash = onDisk.filter { CRASH_LINE.matches(it) }
        assertTrue(
            "crash head line not on disk",
            crash.any { it.endsWith("E [crash] uncaught thread=other type=IllegalStateException") },
        )
        assertTrue(
            "exception line not on disk",
            crash.any { it.endsWith("E [crash] java.lang.IllegalStateException: logs-crash-$run") },
        )
        assertTrue(
            "cause line not on disk",
            crash.any { it.endsWith("E [crash] Caused by: java.lang.RuntimeException: logs-cause-$run") },
        )
        assertTrue("no frame lines on disk", crash.any { it.contains("E [crash]     at ") })

        val after = IncidentJournal.lines(JOURNAL_WAIT_MS).orEmpty().count { crashLine.matches(it) }
        assertEquals("journal crash lines", before + 1, after)
    }

    @Test
    fun phoneReportHasEverySectionInOrderAndTheSnapshotKeys() {
        val report = PhoneLogs.report(context, emptyList())
        val headers = report.lines().filter { it in HEADERS }
        assertEquals(HEADERS, headers)
        assertTrue("report does not start with its first section", report.startsWith("== snapshot\n"))
        val keys = sections(report).getValue("snapshot").map { it.substringBefore(": ") }
        val missing = BOTH_KEYS + PHONE_OWN_KEYS - keys.toSet()
        assertTrue("snapshot keys missing: $missing", missing.isEmpty())
    }

    @Test
    fun shareWritesAMaskedBundleAnotherUidCanReadOnceGranted() {
        val masked = "logs-mask-$run"
        FlickLog.w("test", "peer=192.168.1.20 port=8080 $masked")

        val tvLogs = (context.applicationContext as FlickApplication).coordinator.tvLogs
        val chooser = runBlocking {
            val shared = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                withTimeout(SHARE_WAIT_MS) { tvLogs.shares.first() }
            }
            withContext(Dispatchers.Main) { tvLogs.share() }
            shared.await()
        }

        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = assertNotNullOf(
            "chooser has no target intent",
            IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java),
        )
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertFalse("EXTRA_TEXT must not be set", send.hasExtra(Intent.EXTRA_TEXT))
        assertTrue("read grant flag missing", (send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        val uri = assertNotNullOf("no EXTRA_STREAM", IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
        val clip: ClipData = assertNotNullOf("no ClipData", send.clipData)
        assertEquals(uri, clip.getItemAt(0).uri)
        assertEquals("content", uri.scheme)
        assertEquals(context.packageName + TvLogs.AUTHORITY_SUFFIX, uri.authority)
        assertEquals("text/plain", context.contentResolver.getType(uri))

        val shareDir = File(context.cacheDir, TvLogs.SHARE_DIR)
        val files = shareDir.listFiles().orEmpty().toList()
        assertEquals("exactly one bundle in ${shareDir.name}: ${files.map { it.name }}", 1, files.size)
        val file = files.single()
        assertTrue("file name ${file.name}", Regex("""flick-logs-\d{8}-\d{4}\.txt""").matches(file.name))
        assertEquals(uri, FileProvider.getUriForFile(context, context.packageName + TvLogs.AUTHORITY_SUFFIX, file))

        val text = file.readText()
        assertTrue("bundle does not start with its title", text.startsWith("Flick logs\n"))
        assertTrue("phone section missing", text.contains("\n#### phone\n== snapshot\n"))
        val phoneSection = text.substringAfter("\n#### phone\n").substringBefore("\n#### TV ")
        val phoneHeaders = phoneSection.lines().filter { it in HEADERS }
        assertEquals(HEADERS, phoneHeaders)
        val keys = sections(phoneSection).getValue("snapshot").map { it.substringBefore(": ") }.toSet()
        val missing = BOTH_KEYS + PHONE_OWN_KEYS + COORDINATOR_KEYS - keys
        assertTrue("bundle snapshot keys missing: $missing", missing.isEmpty())

        assertTrue("injected detailed-log line is not in the bundle", text.contains("peer=*.*.1.20 port=8080 $masked"))
        assertFalse("an unmasked 192.168 address reached the file", PRIVATE_QUAD.containsMatchIn(text))

        // Another uid, granted the way the share sheet's pick is, reads the same bytes.
        context.grantUriPermission(SHELL, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            val read = shell("content read --uri $uri")
            assertEquals("shell read: ${read.take(200)}", "Flick logs", read.lineSequence().firstOrNull())
        } finally {
            context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    @Test
    fun pathsOutsideTheShareFolderGetNoUri() {
        val authority = context.packageName + TvLogs.AUTHORITY_SUFFIX
        val outside = listOf(
            File(context.cacheDir, "flick-logs-elsewhere.txt"),
            File(context.filesDir, "${TvLogs.SHARE_DIR}/flick-logs-x.txt"),
            File(context.noBackupFilesDir, "${PhoneLogs.DIR}/${DiskLog.CURRENT}"),
        )
        for (file in outside) {
            try {
                FileProvider.getUriForFile(context, authority, file)
                fail("got a URI for ${file.path.substringAfter(context.packageName)}")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    private fun shell(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun <T> assertNotNullOf(message: String, value: T?): T {
        assertNotNull(message, value)
        return value!!
    }

    private companion object {
        const val TEST_TAG = "FlickLogsTest"
        const val PROBE_TAG = "FlickLogsProbe"
        const val SHELL = "com.android.shell"
        const val JOURNAL_WAIT_MS = 2_000L
        const val SHARE_WAIT_MS = 30_000L

        val HEADERS = listOf("== snapshot", "== journal", "== log", "== exits", "== system")
        val BOTH_KEYS = setOf(
            "app", "version_code", "build", "android", "sdk", "device", "uptime_min", "now", "zone",
            "wifi_band", "wifi_mhz", "wifi_rssi_dbm", "wifi_link_mbps", "vpn",
        )
        val PHONE_OWN_KEYS = setOf("battery_unrestricted", "battery_saver", "notifications")
        val COORDINATOR_KEYS = setOf("paired_tvs", "control", "casting", "tv_connect")

        val RECORD = Regex("""^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z reason=\S+ status=-?\d+ importance=\d+ pss_kb=\d+ rss_kb=\d+ description=.+$""")
        val CRASH_LINE = Regex("""^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z E \[crash] .*$""")
        val PRIVATE_QUAD = Regex("""(?<![\d.])192\.168\.\d{1,3}\.\d{1,3}(?![\d.]*\d)""")

        /** Each `== <name>` section's lines, by name. */
        fun sections(report: String): Map<String, List<String>> {
            val out = LinkedHashMap<String, MutableList<String>>()
            var current: MutableList<String>? = null
            for (line in report.lines()) {
                if (line in HEADERS) {
                    current = ArrayList<String>().also { out[line.removePrefix("== ")] = it }
                } else {
                    current?.add(line)
                }
            }
            return out.mapValues { (_, lines) -> lines.dropLastWhile { it.isEmpty() } }
        }
    }
}

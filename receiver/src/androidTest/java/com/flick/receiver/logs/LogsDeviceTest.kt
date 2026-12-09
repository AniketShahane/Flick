package com.flick.receiver.logs

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flick.receiver.util.CrashRecorder
import com.flick.receiver.util.DetailedLogFiles
import com.flick.receiver.util.FlickLog
import com.flick.receiver.util.IncidentJournal
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The TV's side of the logs contract (docs/design/logs-channel.md) that only a real Android
 * build can answer: logcat without READ_LOGS, exit history, the crash handler writing to
 * storage, and the device report read from a real Context.
 */
@RunWith(AndroidJUnit4::class)
class LogsDeviceTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val run = UUID.randomUUID().toString().replace("-", "").take(12)
    private var originalHandler: Thread.UncaughtExceptionHandler? = null

    @Before
    fun installLikeAnEntryPoint() {
        originalHandler = Thread.getDefaultUncaughtExceptionHandler()
        // The TV has no Application class: each entry point installs both, as here.
        IncidentJournal.install(context)
        CrashRecorder.install(context)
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

        var section = OwnLogcat.read()
        // logd takes a moment to make a just-written line visible to a reader.
        for (attempt in 1..5) {
            if (section.unavailable == null && section.lines.any { marker in it }) break
            Log.i(PROBE_TAG, "attempt=$attempt unavailable=${section.unavailable} lines=${section.lines.size}")
            Thread.sleep(500)
            section = OwnLogcat.read()
        }
        val primary = OwnLogcat.run(OwnLogcat.PRIMARY, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OwnLogcat.BUDGET_MS))
        // read() falls back exactly when the primary command exits non-zero.
        val buffers = when {
            section.unavailable != null -> "none"
            primary?.exit == 0 -> "primary"
            else -> "fallback"
        }
        val probe = "buffers=$buffers primary_exit=${primary?.exit} sdk=${Build.VERSION.SDK_INT} " +
            "lines=${section.lines.size} unavailable=${section.unavailable}"
        Log.i(PROBE_TAG, probe)

        assertEquals("system", section.name)
        assertTrue("no logcat command succeeded: $probe", section.unavailable == null)
        assertTrue("own Log.w line missing from the system section: $probe", section.lines.any { marker in it })
        assertFalse("a ${FlickLog.TAG} line was not silenced: $probe", section.lines.any { silenced in it })
    }

    @Test
    fun exitHistoryReadsOrSaysUnavailable() {
        val exits = sections(ReceiverLogsHost(context) { 0 }.report()).getValue("exits")
        assertTrue("exits section is empty", exits.isNotEmpty())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val records = exits.filterNot { it.startsWith("  ") }
            assertTrue(
                "exit history did not read: $exits",
                records == listOf("(none)") || records.all { RECORD.matches(it) },
            )
        } else {
            assertTrue("exits on sdk ${Build.VERSION.SDK_INT}: $exits", exits.single().startsWith("(unavailable: needs Android 11"))
        }
        Log.i(PROBE_TAG, "exits sdk=${Build.VERSION.SDK_INT} first=${exits.first().take(60)}")
    }

    @Test
    fun crashHandlerWritesJournalAndStackThenChains() {
        val calls = ArrayList<Pair<Thread, Throwable>>()
        val fake = Thread.UncaughtExceptionHandler { thread, error -> synchronized(calls) { calls += thread to error } }
        Thread.setDefaultUncaughtExceptionHandler(fake)
        CrashRecorder.chain()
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
        val dir = File(context.noBackupFilesDir, DetailedLogFiles.DIR)
        val onDisk = listOf(DetailedLogFiles.PREVIOUS, DetailedLogFiles.CURRENT).flatMap { name ->
            File(dir, name).takeIf { it.exists() }?.readLines().orEmpty()
        }
        val crash = onDisk.filter { CRASH_LINE.matches(it) }
        assertTrue(
            "crash head line not on disk",
            crash.any { it.endsWith("E [crash] thread=other type=IllegalStateException") },
        )
        assertTrue(
            "exception line not on disk",
            crash.any { it.endsWith("E [crash] java.lang.IllegalStateException: logs-crash-$run") },
        )
        assertTrue(
            "cause line not on disk",
            crash.any { it.endsWith("E [crash] Caused by: java.lang.RuntimeException: logs-cause-$run") },
        )
        assertTrue("no frame lines on disk", crash.any { it.contains("E [crash]   at ") })

        val after = IncidentJournal.lines(JOURNAL_WAIT_MS).orEmpty().count { crashLine.matches(it) }
        assertEquals("journal crash lines", before + 1, after)
    }

    @Test
    fun tvReportHasEverySectionInOrderAndTheSnapshotKeys() {
        val marker = "logs-report-$run"
        FlickLog.w("test", marker)
        val report = ReceiverLogsHost(context) { 0 }.report()
        val headers = report.lines().filter { it in HEADERS }
        assertEquals(HEADERS, headers)
        assertTrue("report does not start with its first section", report.startsWith("== snapshot\n"))

        val all = sections(report)
        val snapshot = all.getValue("snapshot").associate { it.substringBefore(": ") to it.substringAfter(": ") }
        val missing = BOTH_KEYS + TV_KEYS - snapshot.keys
        assertTrue("snapshot keys missing: $missing", missing.isEmpty())
        assertEquals("0", snapshot["paired_phones"])
        assertTrue("display=${snapshot["display"]}", Regex("""\d+x\d+@[\d.]+""").matches(snapshot.getValue("display")))
        assertTrue("dv_decoder=${snapshot["dv_decoder"]}", snapshot["dv_decoder"] in setOf("true", "false"))
        for (key in listOf("open_when_cast", "overlay_allowed", "install_allowed", "vpn")) {
            assertTrue("$key=${snapshot[key]}", snapshot[key] in setOf("true", "false"))
        }
        assertTrue("free_storage_mb=${snapshot["free_storage_mb"]}", snapshot.getValue("free_storage_mb").all { it.isDigit() })

        val log = all.getValue("log")
        assertTrue("detailed log section does not hold a fresh W line", log.any { it.endsWith("W [test] $marker") })
        Log.i(PROBE_TAG, "tv_report display=${snapshot["display"]} hdr=${snapshot["hdr"]} dv_decoder=${snapshot["dv_decoder"]}")
    }

    private companion object {
        const val TEST_TAG = "FlickLogsTest"
        const val PROBE_TAG = "FlickLogsProbe"
        const val JOURNAL_WAIT_MS = 2_000L

        val HEADERS = listOf("== snapshot", "== journal", "== log", "== exits", "== system")
        val BOTH_KEYS = setOf(
            "app", "version_code", "build", "android", "sdk", "device", "uptime_min", "now", "zone",
            "wifi_band", "wifi_mhz", "wifi_rssi_dbm", "wifi_link_mbps", "vpn",
        )
        val TV_KEYS = setOf(
            "open_when_cast", "overlay_allowed", "install_allowed", "paired_phones", "display", "hdr", "dv_decoder",
            "free_storage_mb",
        )

        val RECORD = Regex("""^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z reason=\S+ status=-?\d+ importance=\d+ pss_kb=\d+ rss_kb=\d+ description=.+$""")
        val CRASH_LINE = Regex("""^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z E \[crash] .*$""")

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

package com.flick.sender.logs.upload

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flick.sender.FlickApplication
import com.flick.sender.util.FlickLog
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.zip.GZIPInputStream

/**
 * The parts of the log upload (docs/design/log-upload.md) only a real Android build answers:
 * the Keystore-sealed token, the periodic job as JobScheduler holds it, and a batch built from
 * this phone's own logs, sent to a loopback stand-in for GitHub (never the real one).
 */
@RunWith(AndroidJUnit4::class)
class LogUploadDeviceTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val run = UUID.randomUUID().toString().replace("-", "").take(12)
    private val dir = File(context.noBackupFilesDir, "log-upload-test-$run")
    // Built at run time so no token-shaped literal sits in this public repository.
    private val token = "github" + "_pat_" + "T".repeat(24) + run

    private class Received(val method: String, val path: String, val headers: Map<String, String?>, val body: String)

    private val received: MutableList<Received> = Collections.synchronizedList(ArrayList())
    private val stored: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private lateinit var server: EmbeddedServer<*, *>
    private var port = 0

    @Before
    fun startStandIn() {
        server = embeddedServer(CIO, environment = applicationEnvironment { }, configure = {
            connector {
                host = LOOPBACK
                port = 0
            }
        }) {
            routing {
                get("/repos/{owner}/{name}") {
                    received += Received("GET", call.request.local.uri, headers(call.request.headers), "")
                    call.respondText("""{"private":true}""", ContentType.Application.Json)
                }
                put("/repos/{owner}/{name}/contents/{path...}") {
                    val body = call.receiveText()
                    val path = call.request.local.uri
                    received += Received("PUT", path, headers(call.request.headers), body)
                    call.response.headers.append("GitHub-Authentication-Token-Expiration", "2027-12-28 19:00:00 UTC")
                    if (stored.add(path)) {
                        call.respondText("{}", ContentType.Application.Json, HttpStatusCode.Created)
                    } else {
                        call.respondText(
                            """{"message":"Invalid request.\n\n\"sha\" wasn't supplied."}""",
                            ContentType.Application.Json,
                            HttpStatusCode.UnprocessableEntity,
                        )
                    }
                }
            }
        }
        server.start(false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
    }

    @After
    fun stopStandIn() {
        runCatching { server.stop(0, 0) }
        KeystoreTokenVault(dir).clear()
        dir.deleteRecursively()
    }

    @Test
    fun theTokenRoundTripsThroughTheKeystoreAndIsNeverStoredInTheClear() {
        val vault = KeystoreTokenVault(dir)
        val repo = RepoName("someone", "flick-logs")
        assertTrue(vault.save(token, repo))
        assertEquals(token, vault.token())
        assertEquals(repo, vault.repo())
        assertEquals(repo, KeystoreTokenVault(dir).repo())
        assertEquals(token, KeystoreTokenVault(dir).token())

        val sealed = File(dir, KeystoreTokenVault.TOKEN_FILE).readBytes()
        assertFalse("the token is on disk in the clear", String(sealed, Charsets.ISO_8859_1).contains(token))
        assertEquals("12-byte IV, the token, a 16-byte tag", 12 + token.length + 16, sealed.size)

        // A second save draws a fresh IV.
        assertTrue(vault.save(token, repo))
        val again = File(dir, KeystoreTokenVault.TOKEN_FILE).readBytes()
        assertFalse(sealed.copyOf(12).contentEquals(again.copyOf(12)))

        // A tampered file no longer decrypts: needs setup, never a wrong token.
        File(dir, KeystoreTokenVault.TOKEN_FILE).writeBytes(again.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
        assertNull(vault.token())

        // With the key gone, the stored file is useless.
        assertTrue(vault.save(token, repo))
        val keep = File(dir, KeystoreTokenVault.TOKEN_FILE).readBytes()
        vault.clear()
        assertNull(vault.token())
        assertNull(vault.repo())
        File(dir, KeystoreTokenVault.TOKEN_FILE).writeBytes(keep)
        assertNull(vault.token())
    }

    @Test
    fun theJobIsScheduledInItsContractShapeAndCancelled() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val schedule = JobUploadSchedule(context)
        try {
            schedule.ensure()
            val job = assertNotNullOf("no pending job", scheduler.getPendingJob(JobUploadSchedule.JOB_ID))
            assertTrue(job.isPeriodic)
            assertEquals(24L * 60 * 60 * 1000, job.intervalMillis)
            assertEquals(4L * 60 * 60 * 1000, job.flexMillis)
            // Any network but a roaming one: a VPN makes every network metered for this app.
            @Suppress("DEPRECATION")
            assertEquals(JobInfo.NETWORK_TYPE_NOT_ROAMING, job.networkType)
            assertTrue(job.isRequireBatteryNotLow)
            assertTrue(job.isPersisted)
            assertEquals(30L * 60 * 1000, job.initialBackoffMillis)
            assertEquals(JobInfo.BACKOFF_POLICY_LINEAR, job.backoffPolicy)
            assertEquals(LogUploadJobService::class.java.name, job.service.className)
            schedule.ensure()
            assertNotNull(scheduler.getPendingJob(JobUploadSchedule.JOB_ID))
        } finally {
            schedule.cancel()
        }
        assertNull(scheduler.getPendingJob(JobUploadSchedule.JOB_ID))
    }

    @Test
    fun aBatchFromThisPhoneReachesTheStandInMaskedAndOnlyOnce() {
        val marker = "upload-probe-$run"
        FlickLog.w("test", "peer=192.168.1.20 port=8080 $marker token=$token")
        val vault = KeystoreTokenVault(dir)
        val repo = RepoName("someone", "flick-logs")
        assertTrue(vault.save(token, repo))
        val tvLogs = (context.applicationContext as FlickApplication).coordinator.tvLogs
        val host = AndroidUploadHost(context, object : LogUploadPhone {
            override fun busy() = false
        }, tvLogs)
        val api = GitHubApi(KtorTransport(requireHttps = false), LogUploads.userAgent(), "http://$LOOPBACK:$port")

        val check = runBlocking { api.checkRepo(repo, token) }
        assertEquals(RepoCheck.Private, check.outcome)

        val uploader = LogUploader(dir, vault, api, host, System::currentTimeMillis)
        val first = runBlocking { uploader.run(force = true) }
        assertEquals("first run: $first", UploadResult.OK, first.result)
        assertEquals(0, first.left)
        val puts = received.filter { it.method == "PUT" }
        assertEquals(first.delivered, puts.size)
        assertTrue("no part was sent", puts.isNotEmpty())

        val text = StringBuilder()
        puts.forEachIndexed { index, put ->
            assertTrue(put.path, Regex("""/repos/someone/flick-logs/contents/logs/\d{4}/\d{2}/\d{2}/\d{8}T\d{6}Z-p${index + 1}of${puts.size}\.txt\.gz""").matches(put.path))
            assertEquals("Bearer $token", put.headers["authorization"])
            assertEquals("application/vnd.github+json", put.headers["accept"])
            assertEquals("2022-11-28", put.headers["x-github-api-version"])
            assertEquals(LogUploads.userAgent(), put.headers["user-agent"])
            val json = JSONObject(put.body)
            val gz = Base64.getDecoder().decode(json.getString("content"))
            assertTrue("part ${index + 1} is ${gz.size} bytes", gz.size <= BatchParts.LIMIT)
            text.append(GZIPInputStream(ByteArrayInputStream(gz)).readBytes().toString(Charsets.UTF_8))
        }
        val all = text.toString()
        assertTrue(all.startsWith("Flick log upload v1\n"))
        assertTrue(all.contains("\nmasked: addresses, names, links, paths, tokens\n"))
        assertTrue(all.contains("\n#### phone\n== snapshot\n"))
        for (section in listOf("== journal", "== log", "== exits", "== system")) assertTrue("$section missing", all.contains("\n$section\n"))
        assertTrue("the probe line is not in the batch", all.contains("peer=*.*.1.20 port=8080 $marker token=<token>"))
        assertFalse("an unmasked 192.168 address was sent", Regex("""(?<![\d.])192\.168\.\d{1,3}\.\d{1,3}""").containsMatchIn(all))
        assertFalse("the token was sent in a batch", all.contains(token))
        assertTrue(uploader.states.read().tokenExpiry is TokenExpiry.At)

        // Not due again, and nothing left: the next run sends nothing.
        received.clear()
        val second = runBlocking { uploader.run(force = false) }
        assertEquals(UploadResult.OK, second.result)
        assertEquals(0, received.count { it.method == "PUT" })

        // A forced batch carries only what is new since the first.
        val after = "upload-after-$run"
        FlickLog.w("test", after)
        runBlocking { uploader.run(force = true) }
        val next = received.filter { it.method == "PUT" }.joinToString("") { put ->
            val gz = Base64.getDecoder().decode(JSONObject(put.body).getString("content"))
            GZIPInputStream(ByteArrayInputStream(gz)).readBytes().toString(Charsets.UTF_8)
        }
        assertTrue("the new line is missing", next.contains(after))
        assertFalse("a line went in two batches", next.contains(marker))
    }

    @Test
    fun aCollectCancelledAtAnyPointLeavesNoLogFileOpen() {
        val tvLogs = (context.applicationContext as FlickApplication).coordinator.tvLogs
        val host = AndroidUploadHost(context, object : LogUploadPhone {
            override fun busy() = false
        }, tvLogs)
        val before = openLogFiles()
        for (attempt in 0 until 12) {
            runBlocking {
                val job = launch(Dispatchers.Default) { host.collect().close() }
                delay(attempt * 20L)
                job.cancel()
                job.join()
            }
        }
        // The detailed log's own writer may hold its current file open.
        val after = openLogFiles()
        assertTrue("log files left open: before=$before after=$after", after <= before + 1)
    }

    /** File descriptors of this process open on the detailed log's folder. */
    private fun openLogFiles(): Int = File("/proc/self/fd").listFiles().orEmpty().count { fd ->
        runCatching { Os.readlink(fd.path) }.getOrNull()?.contains("/flick-log/") == true
    }

    private fun headers(headers: io.ktor.http.Headers): Map<String, String?> =
        headers.names().associate { it.lowercase() to headers[it] }

    private fun <T> assertNotNullOf(message: String, value: T?): T {
        assertNotNull(message, value)
        return value!!
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}

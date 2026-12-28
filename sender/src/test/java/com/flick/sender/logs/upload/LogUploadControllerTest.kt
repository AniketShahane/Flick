package com.flick.sender.logs.upload

import com.flick.sender.logs.LogBundle
import com.flick.sender.logs.LogMasker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections
import java.util.concurrent.Executors

class LogUploadControllerTest {

    @get:Rule val temp = TemporaryFolder()

    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val token = "github" + "_pat_" + "W".repeat(30)
    private var now = 1_798_484_405_000L

    private var repoAnswer = HttpReply(200, emptyMap(), """{"private":true}""")
    private val requests: MutableList<HttpRequest> = Collections.synchronizedList(ArrayList())
    private var unmetered = true
    @Volatile private var busy = false

    private val vault = object : TokenVault {
        @Volatile var token: String? = null
        @Volatile var repo: RepoName? = null
        override fun save(token: String, repo: RepoName): Boolean {
            this.token = token
            this.repo = repo
            return true
        }
        override fun token() = token
        override fun repo() = repo
        override fun clear() {
            token = null
            repo = null
        }
    }

    private val schedule = object : UploadSchedule {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        override fun ensure() {
            calls += "ensure"
        }
        override fun cancel() {
            calls += "cancel"
        }
    }

    private val api = GitHubApi(
        { request ->
            requests += request
            if (request.method == "GET") repoAnswer else HttpReply(201, emptyMap(), "{}")
        },
        "Flick/1",
    )

    private val host = object : UploadHost {
        override suspend fun busy() = busy
        override suspend fun collect() = UploadCollection(
            LogBundle.Phone("1", 1, "16", "M", "X"), "+00:00", emptyList(),
            listOf(BatchDevice("phone", "phone", listOf(BatchSection("journal", sequenceOf("2026-12-28T18:00:00.000Z a"))))),
            LogMasker(emptyMap()),
        )
        override fun journal(fields: Array<Pair<String, Any?>>) = Unit
        override fun log(message: String) = Unit
    }

    private val uploader by lazy { LogUploader(temp.root, vault, api, host, { now }) }

    private val controller by lazy {
        LogUploadController(
            scope, vault, uploader, api, schedule,
            object : UploadAppSignals {
                override fun unmetered() = unmetered
            },
            clock = { now }, log = {}, foregroundDelayMs = 10L, castEndDelayMs = 10L,
        )
    }

    @After
    fun stop() {
        scope.cancel()
        main.close()
    }

    private fun onMain(block: () -> Unit) = runBlocking { withContext(main) { block() } }

    private fun waitFor(what: String, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!check()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    private fun puts() = requests.count { it.method == "PUT" }

    @Test
    fun savingAPrivateRepositoryStoresTheTokenSchedulesAndUploadsAtOnce() {
        onMain { controller.startSetup() }
        waitFor("setup form") { controller.state.value.phase == LogUploadPhase.SETTING_UP }
        onMain { controller.save(" someone/logs ", " $token ") }
        waitFor("first upload") { puts() == 1 }
        assertEquals(token, vault.token)
        assertEquals(RepoName("someone", "logs"), vault.repo)
        assertTrue(schedule.calls.contains("ensure"))
        waitFor("on") { controller.state.value.phase == LogUploadPhase.ON && !controller.state.value.running }
        assertEquals("someone/logs", controller.state.value.repo)
    }

    @Test
    fun eachRefusalOnSaveIsSaidAndNothingIsStored() {
        val cases = listOf(
            HttpReply(200, emptyMap(), """{"private":false}""") to LogUploadSetupError.PUBLIC,
            HttpReply(401, emptyMap(), "{}") to LogUploadSetupError.TOKEN_REFUSED,
            HttpReply(404, emptyMap(), "{}") to LogUploadSetupError.NOT_VISIBLE,
            HttpReply(503, emptyMap(), "{}") to LogUploadSetupError.NETWORK,
        )
        for ((reply, error) in cases) {
            repoAnswer = reply
            onMain { controller.save("someone/logs", token) }
            waitFor("$error") { controller.state.value.setupError == error }
            assertEquals(LogUploadPhase.SETTING_UP, controller.state.value.phase)
            assertNull(vault.token)
        }
        onMain { controller.save("not a repo", token) }
        waitFor("bad repo") { controller.state.value.setupError == LogUploadSetupError.BAD_REPO }
        onMain { controller.save("someone/logs", "short") }
        waitFor("bad token") { controller.state.value.setupError == LogUploadSetupError.BAD_TOKEN }
        assertEquals(0, puts())
    }

    @Test
    fun turnOffDeletesTokenOutboxAndCursors() {
        vault.save(token, RepoName("someone", "logs"))
        busy = false
        repoAnswer = HttpReply(200, emptyMap(), """{"private":true}""")
        runBlocking { uploader.run(force = true) }
        uploader.states.write(uploader.states.read().copy(lastResult = UploadResult.NETWORK))
        onMain { controller.turnOff() }
        waitFor("off") { vault.token == null && uploader.states.read() == UploadState() }
        waitFor("off on the sheet") { controller.state.value.phase == LogUploadPhase.OFF }
        assertTrue(schedule.calls.contains("cancel"))
        assertEquals(UploadState(), uploader.states.read())
        assertEquals(0, uploader.outbox.files().size)
    }

    @Test
    fun theOpportunisticRunIsOncePerProcessAndOnlyAfterThirtyHours() {
        vault.save(token, RepoName("someone", "logs"))
        uploader.states.write(UploadState(lastSuccessMs = now - 29L * 60 * 60 * 1000, lastBatchMs = now - 29L * 60 * 60 * 1000))
        onMain { controller.onForeground() }
        Thread.sleep(200)
        assertEquals(0, puts())

        uploader.states.write(UploadState(lastSuccessMs = now - 31L * 60 * 60 * 1000, lastBatchMs = now - 31L * 60 * 60 * 1000))
        unmetered = false
        onMain { controller.onForeground() }
        Thread.sleep(200)
        assertEquals("a metered network got an opportunistic run", 0, puts())

        unmetered = true
        onMain { controller.onCastEnded() }
        waitFor("opportunistic run") { puts() == 1 }
        uploader.states.write(UploadState(lastSuccessMs = 0L, lastBatchMs = 0L))
        onMain { controller.onForeground() }
        Thread.sleep(200)
        assertEquals("a second opportunistic run in one process", 1, puts())
    }

    @Test
    fun theJobRetriesABusyRunAndNotAFinishedOne() {
        vault.save(token, RepoName("someone", "logs"))
        busy = true
        assertTrue(runBlocking { withContext(main) { controller.runScheduled() } })
        busy = false
        assertEquals(false, runBlocking { withContext(main) { controller.runScheduled() } })
        assertEquals(1, puts())
    }
}

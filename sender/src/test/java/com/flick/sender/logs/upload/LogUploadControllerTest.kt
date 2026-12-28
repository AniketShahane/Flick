package com.flick.sender.logs.upload

import com.flick.sender.logs.LogBundle
import com.flick.sender.logs.LogMasker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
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
    @Volatile private var busy = false
    /** When set, a PUT waits here until it is cancelled or completed. */
    @Volatile private var putGate: CompletableDeferred<Unit>? = null
    @Volatile private var saveDelayMs = 0L
    @Volatile private var clearDelayMs = 0L
    @Volatile private var repoReadDelayMs = 0L
    @Volatile private var roaming = false
    /** When set, collecting waits here, not cancellable, as the phone's own sections do. */
    @Volatile private var buildGate: CompletableDeferred<Unit>? = null
    @Volatile private var building = false
    private val journal: MutableList<Map<String, Any?>> = Collections.synchronizedList(ArrayList())

    private val vault = object : TokenVault {
        @Volatile var token: String? = null
        @Volatile var repo: RepoName? = null
        override fun save(token: String, repo: RepoName): Boolean {
            Thread.sleep(saveDelayMs)
            this.token = token
            this.repo = repo
            return true
        }
        override fun token() = token
        override fun repo(): RepoName? {
            // What a slow read saw when it began.
            val seen = repo
            Thread.sleep(repoReadDelayMs)
            return seen
        }
        override fun clear() {
            Thread.sleep(clearDelayMs)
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
            if (request.method == "GET") {
                repoAnswer
            } else {
                putGate?.await()
                HttpReply(201, emptyMap(), "{}")
            }
        },
        "Flick/1",
    )

    private val host = object : UploadHost {
        override suspend fun busy() = busy
        override fun metered() = false
        override fun roaming() = roaming
        override suspend fun collect(): UploadCollection {
            buildGate?.let { gate ->
                building = true
                withContext(NonCancellable) { gate.await() }
            }
            return collection()
        }
        private fun collection() = UploadCollection(
            LogBundle.Phone("1", 1, "16", "M", "X"), "+00:00", emptyList(),
            listOf(BatchDevice("phone", "phone", listOf(BatchSection("journal", sequenceOf("2026-12-28T18:00:00.000Z a"))))),
            LogMasker(emptyMap()),
        )
        override fun journal(fields: Array<Pair<String, Any?>>) {
            journal += fields.toMap()
        }
        override fun log(message: String) = Unit
    }

    private val uploader by lazy { LogUploader(temp.root, vault, api, host, { now }) }

    private val controller by lazy {
        LogUploadController(
            scope, vault, uploader, api, schedule,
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

    private fun sent(): List<HttpRequest> = synchronized(requests) { requests.toList() }

    private fun puts() = sent().count { it.method == "PUT" }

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
    fun turnOffDeletesTokenAndOutbox() {
        vault.save(token, RepoName("someone", "logs"))
        busy = false
        repoAnswer = HttpReply(200, emptyMap(), """{"private":true}""")
        runBlocking { uploader.run(force = true) }
        uploader.states.update { it.copy(lastResult = UploadResult.NETWORK) }
        onMain { controller.turnOff() }
        waitFor("off") { vault.token == null && uploader.states.read().lastResult == null }
        waitFor("off on the sheet") { controller.state.value.phase == LogUploadPhase.OFF }
        assertTrue(schedule.calls.contains("cancel"))
        assertEquals(0, uploader.outbox.files().size)
    }

    @Test
    fun theOpportunisticRunIsOncePerProcessAndOnlyAfterThirtyHours() {
        vault.save(token, RepoName("someone", "logs"))
        uploader.states.update { UploadState(lastSuccessMs = now - 29L * 60 * 60 * 1000, lastBatchMs = now - 29L * 60 * 60 * 1000) }
        onMain { controller.onForeground() }
        Thread.sleep(200)
        assertEquals(0, puts())

        uploader.states.update { UploadState(lastSuccessMs = now - 31L * 60 * 60 * 1000, lastBatchMs = now - 31L * 60 * 60 * 1000) }
        onMain { controller.onCastEnded() }
        waitFor("opportunistic run") { puts() == 1 }
        uploader.states.update { UploadState(lastSuccessMs = 0L, lastBatchMs = 0L) }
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

    @Test
    fun turnOffKeepsTheCursorsAndNamesWhatWasWaiting() {
        vault.save(token, RepoName("someone", "logs"))
        repoAnswer = HttpReply(500, emptyMap(), "{}")
        runBlocking { uploader.run(force = true) }
        val waiting = uploader.outbox.files().single().batch
        val cursors = uploader.states.read().cursors
        assertTrue(cursors.isNotEmpty())
        onMain { controller.turnOff() }
        waitFor("off") { vault.token == null && uploader.outbox.files().isEmpty() && uploader.states.read().lastResult == null }
        val state = uploader.states.read()
        assertEquals(cursors, state.cursors)
        assertEquals(listOf(waiting), state.dropped)
        assertNull(state.stopped)
        // Set up again: only what is new goes, and the deleted batch is named.
        repoAnswer = HttpReply(200, emptyMap(), """{"private":true}""")
        onMain { controller.save("someone/logs", token) }
        waitFor("upload after setup") { puts() >= 1 }
        val text = lastPutText()
        assertTrue(text, text.contains("gaps: outbox batch $waiting deleted unsent\n"))
        assertTrue(text.contains("== journal\n(none)\n"))
    }

    @Test
    fun saveDuringARunWaitsForItAndItsStateIsNotUndone() {
        vault.save("github" + "_pat_" + "O".repeat(30), RepoName("someone", "logs"))
        uploader.states.update { it.copy(stopped = null) }
        putGate = CompletableDeferred()
        onMain { controller.uploadNow() }
        waitFor("run blocked in its upload") { puts() == 1 }
        onMain { controller.save("someone/logs", token) }
        // The run gives way; the stored token's own forced run follows.
        waitFor("a run with the new token") {
            sent().any { it.method == "PUT" && it.headers.contains("Authorization" to "Bearer $token") }
        }.also { putGate?.complete(Unit) }
        putGate = null
        waitFor("on") { controller.state.value.phase == LogUploadPhase.ON && !controller.state.value.running }
        assertEquals(token, vault.token)
        assertNull(uploader.states.read().stopped)
    }

    @Test
    fun uploadNowDuringARunIsQueuedNotDropped() {
        vault.save(token, RepoName("someone", "logs"))
        val gate = CompletableDeferred<Unit>()
        putGate = gate
        onMain { controller.uploadNow() }
        waitFor("first run blocked") { puts() == 1 }
        onMain { controller.uploadNow() }
        putGate = null
        gate.complete(Unit)
        waitFor("queued run") { puts() == 2 }
    }

    @Test
    fun cancelWhileTheTokenIsBeingStoredLeavesSheetAndStorageAgreeing() {
        saveDelayMs = 300L
        onMain { controller.startSetup() }
        onMain { controller.save("someone/logs", token) }
        waitFor("store under way") { sent().any { it.method == "GET" } }
        Thread.sleep(100)
        onMain { controller.cancelSetup() }
        waitFor("stored") { vault.token != null }
        waitFor("sheet agrees") { controller.state.value.phase == LogUploadPhase.ON }
        assertTrue(schedule.calls.contains("ensure"))
        Thread.sleep(200)
        assertEquals(LogUploadPhase.ON, controller.state.value.phase)
    }

    @Test
    fun tryAgainClearsTheStopAndSendsWithTheStoredToken() {
        vault.save(token, RepoName("someone", "logs"))
        runBlocking { uploader.run(force = true) }
        uploader.states.update { it.copy(stopped = UploadStop.TOKEN_REFUSED, lastResult = UploadResult.TOKEN_REFUSED) }
        runBlocking { uploader.run(force = true) }
        onMain { controller.sheetOpened() }
        waitFor("needs setup") { controller.state.value.phase == LogUploadPhase.NEEDS_SETUP && controller.state.value.canRetry }
        val before = puts()
        onMain { controller.tryAgain() }
        // The waiting batch and a fresh one.
        waitFor("sent again") { puts() == before + 2 }
        waitFor("on") { controller.state.value.phase == LogUploadPhase.ON }
    }

    @Test
    fun aRunAskedForJustBeforeTurnOffNeverStarts() {
        vault.save(token, RepoName("someone", "logs"))
        // Room for a run that escaped Turn off to read the token before it is deleted.
        clearDelayMs = 500L
        onMain {
            controller.uploadNow()
            controller.turnOff()
        }
        waitFor("off") { vault.token == null }
        Thread.sleep(300)
        assertEquals(0, puts())
        assertEquals(LogUploadPhase.OFF, controller.state.value.phase)
    }

    @Test
    fun aRunEndingDuringTurnOffCannotBringTheSheetBack() {
        vault.save(token, RepoName("someone", "logs"))
        putGate = CompletableDeferred()
        onMain { controller.uploadNow() }
        waitFor("run blocked") { puts() == 1 }
        // The ending run's reload reads the repository before Turn off deletes it and lands after.
        repoReadDelayMs = 400L
        clearDelayMs = 200L
        onMain { controller.turnOff() }
        putGate = null
        waitFor("off") { vault.token == null }
        Thread.sleep(800)
        repoReadDelayMs = 0L
        assertEquals(LogUploadPhase.OFF, controller.state.value.phase)
        assertEquals(0, uploader.outbox.files().size)
    }

    @Test
    fun aCastCuttingTheOpportunisticRunEndsItOnTheSheetAndInTheJournal() {
        vault.save(token, RepoName("someone", "logs"))
        uploader.states.update { UploadState(lastSuccessMs = now - 31L * 60 * 60 * 1000) }
        putGate = CompletableDeferred()
        onMain { controller.onForeground() }
        waitFor("opportunistic run blocked in its upload") { puts() == 1 && controller.state.value.running }
        onMain { controller.onCastStarting() }
        waitFor("run ended on the sheet") { !controller.state.value.running }
        waitFor("busy line") { journal.any { it["result"] == "busy" } }
        putGate = null
        // Upload now is usable again.
        onMain { controller.uploadNow() }
        waitFor("next run") { puts() >= 2 }
    }

    @Test
    fun theJobStoppedMidRunEndsItOnTheSheetAndInTheJournal() {
        vault.save(token, RepoName("someone", "logs"))
        putGate = CompletableDeferred()
        var caller: kotlinx.coroutines.Job? = null
        onMain { caller = scope.launch { controller.runScheduled() } }
        waitFor("scheduled run blocked in its upload") { puts() == 1 && controller.state.value.running }
        // What onStopJob does.
        onMain {
            caller?.cancel()
            controller.interrupt()
        }
        waitFor("run ended on the sheet") { !controller.state.value.running }
        waitFor("busy line") { journal.any { it["result"] == "busy" } }
    }

    @Test
    fun turnOffDuringTheStoreStepLeavesNothingScheduled() {
        saveDelayMs = 300L
        onMain { controller.startSetup() }
        onMain { controller.save("someone/logs", token) }
        waitFor("store under way") { sent().any { it.method == "GET" } }
        Thread.sleep(100)
        val before = schedule.calls.size
        onMain { controller.turnOff() }
        waitFor("off") { controller.state.value.phase == LogUploadPhase.OFF && vault.token == null }
        Thread.sleep(300)
        val after = schedule.calls.drop(before)
        assertTrue(after.toString(), "ensure" !in after)
        assertEquals("cancel", schedule.calls.last())
        assertEquals(0, puts())
    }

    @Test
    fun tryAgainBuildsABatchAtOnce() {
        vault.save(token, RepoName("someone", "logs"))
        runBlocking { uploader.run(force = true) }
        assertEquals(0, uploader.outbox.files().size)
        uploader.states.update { it.copy(stopped = UploadStop.TOKEN_REFUSED) }
        val before = puts()
        onMain { controller.tryAgain() }
        waitFor("a fresh batch sent") { puts() == before + 1 }
    }

    @Test
    fun theOpportunisticRunSkipsARoamingNetwork() {
        vault.save(token, RepoName("someone", "logs"))
        uploader.states.update { UploadState(lastSuccessMs = now - 31L * 60 * 60 * 1000) }
        roaming = true
        onMain { controller.onForeground() }
        Thread.sleep(300)
        assertEquals(0, puts())
        assertEquals(0, journal.size)
    }

    @Test
    fun turnOffDoesNotWaitForABatchBeingBuilt() {
        vault.save(token, RepoName("someone", "logs"))
        buildGate = CompletableDeferred()
        onMain { controller.uploadNow() }
        waitFor("building") { building }
        onMain { controller.turnOff() }
        // The build sees the interrupt before it would write anything; nothing is sent.
        buildGate?.complete(Unit)
        waitFor("off") { controller.state.value.phase == LogUploadPhase.OFF && vault.token == null }
        Thread.sleep(200)
        assertEquals(0, puts())
        assertEquals(0, uploader.outbox.files().size)
        assertEquals("no batch was built and then deleted unsent", emptyList<String>(), uploader.states.read().dropped)
    }

    private fun lastPutText(): String {
        val put = sent().last { it.method == "PUT" }
        val gz = java.util.Base64.getDecoder().decode(org.json.JSONObject(put.body!!).getString("content"))
        return java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(gz)).readBytes().toString(Charsets.UTF_8)
    }
}

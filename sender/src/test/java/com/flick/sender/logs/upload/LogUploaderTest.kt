package com.flick.sender.logs.upload

import com.flick.sender.logs.LogBundle
import com.flick.sender.logs.LogMasker
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.Instant
import java.util.Base64
import java.util.zip.GZIPInputStream

class LogUploaderTest {

    @get:Rule val temp = TemporaryFolder()

    private val hour = 60L * 60 * 1000
    private var now = Instant.parse("2026-12-28T19:00:05Z").toEpochMilli()
    private val token = "github" + "_pat_" + "Q".repeat(30)

    private class FakeVault(var token: String?, var repo: RepoName?) : TokenVault {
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

    private inner class FakeHost : UploadHost {
        var busy = false
        var busyAfterCollect = false
        val journal = ArrayList<Map<String, Any?>>()
        val logs = ArrayList<String>()
        var collected = 0
        var lines = listOf("2026-12-28T18:00:00.000Z first")
        var metered = false
        var duringCollect: () -> Unit = {}

        override suspend fun busy() = busy
        var meteredWhen: (() -> Boolean)? = null
        override fun metered() = meteredWhen?.invoke() ?: metered
        override suspend fun collect(): UploadCollection {
            collected++
            duringCollect()
            if (busyAfterCollect) busy = true
            return UploadCollection(
                LogBundle.Phone("1.0.500", 500, "16", "Google", "Pixel 9"), "-05:00", emptyList(),
                listOf(BatchDevice("phone", "phone", listOf(BatchSection("journal", lines.asSequence())))),
                LogMasker(emptyMap()),
            )
        }
        override fun journal(fields: Array<Pair<String, Any?>>) {
            journal += fields.toMap()
        }
        override fun log(message: String) {
            logs += message
        }
    }

    private val vault = FakeVault(token, RepoName("someone", "logs"))
    private val host = FakeHost()
    private val puts = ArrayList<HttpRequest>()
    private val gets = ArrayList<HttpRequest>()
    private var answer: suspend (HttpRequest) -> HttpReply = { HttpReply(201, emptyMap(), "{}") }
    private var repoAnswers = ArrayDeque<HttpReply>()
    private var repoAnswer = HttpReply(200, emptyMap(), """{"private":true}""")
    private val threads = ArrayList<String>()

    private val uploader by lazy {
        LogUploader(
            temp.root, vault,
            GitHubApi(
                { request ->
                    synchronized(threads) { threads += Thread.currentThread().name }
                    if (request.method == "GET") {
                        gets += request
                        repoAnswers.removeFirstOrNull() ?: repoAnswer
                    } else {
                        puts += request
                        answer(request)
                    }
                },
                "Flick/1.0.500",
            ),
            host, clock = { now },
        )
    }

    private fun run(force: Boolean = false, anyAmount: Boolean = force) = runBlocking { uploader.run(force, anyAmount) }

    @Test
    fun theFirstRunBuildsADrainsAndRecordsIt() {
        answer = { HttpReply(201, mapOf(GitHubApi.EXPIRY_HEADER to "2027-01-05 19:00:00 UTC"), "{}") }
        val result = run()
        assertEquals(UploadRun(UploadResult.OK, 1, 0, 0), result.copy(batchKb = 0))
        assertEquals(1, puts.size)
        assertTrue(puts.single().url.endsWith("/repos/someone/logs/contents/logs/2026/12/28/20261228T190005Z-p1of1.txt.gz"))
        val gz = Base64.getDecoder().decode(JSONObject(puts.single().body!!).getString("content"))
        val text = GZIPInputStream(ByteArrayInputStream(gz)).readBytes().toString(Charsets.UTF_8)
        assertTrue(text.contains("== journal\n2026-12-28T18:00:00.000Z first\n"))
        assertEquals(emptyList<OutboxFile>(), uploader.outbox.files())
        val state = uploader.states.read()
        assertEquals(UploadResult.OK, state.lastResult)
        assertEquals(now, state.lastSuccessMs)
        assertEquals(now, state.lastUploadMs)
        assertTrue(state.tokenExpiry is TokenExpiry.At)
        assertEquals(
            mapOf("result" to "ok", "files" to 1, "batch_kb" to 0L, "outbox" to 0, "token_days" to 7, "metered" to false),
            host.journal.single(),
        )
        assertTrue(host.logs.none { "someone" in it || token in it })
    }

    @Test
    fun aBatchIsBuiltOnlyOnceTwentyHoursHavePassedUnlessForced() {
        run()
        now += 19 * hour
        host.lines = listOf("2026-12-28T18:00:00.000Z first", "2026-12-29T10:00:00.000Z second")
        run()
        assertEquals(1, host.collected)
        assertEquals(1, puts.size)
        run(force = true)
        assertEquals(2, host.collected)
        assertEquals(2, puts.size)
        val text = decode(puts.last())
        assertTrue(text.contains("== journal\n2026-12-29T10:00:00.000Z second\n"))
        assertFalse("a line went in two batches", text.contains("first"))
        now += 21 * hour
        run()
        assertEquals(3, host.collected)
    }

    @Test
    fun twoBatchesInOneSecondGetDistinctNames() {
        run(force = true)
        run(force = true)
        assertEquals(
            listOf("20261228T190005Z-p1of1.txt.gz", "20261228T190006Z-p1of1.txt.gz"),
            puts.map { it.url.substringAfterLast('/') },
        )
    }

    @Test
    fun aBusyPhoneEndsTheRunAtOnce() {
        host.busy = true
        val result = run(force = true)
        assertEquals(UploadResult.BUSY, result.result)
        assertEquals(0, host.collected)
        assertEquals(0, puts.size)
        assertEquals("busy", host.journal.single()["result"])
    }

    @Test
    fun becomingBusyWhileCollectingCommitsNothing() {
        host.busyAfterCollect = true
        assertEquals(UploadResult.BUSY, run(force = true).result)
        assertEquals(0, uploader.outbox.files().size)
        assertNull(uploader.states.read().lastBatch)
        assertEquals(emptyMap<String, Cursor>(), uploader.states.read().cursors)
    }

    private val private = HttpReply(200, emptyMap(), """{"private":true}""")
    private val refused = HttpReply(401, emptyMap(), """{"message":"Bad credentials"}""")
    private val missing = HttpReply(404, emptyMap(), """{"message":"Not Found"}""")

    @Test
    fun aRefusedTokenConfirmedByTheRepositoryStopsUploadingButBatchesKeepCollecting() {
        answer = { refused }
        repoAnswers = ArrayDeque(listOf(private, refused))
        assertEquals(UploadResult.TOKEN_REFUSED, run().result)
        assertEquals(UploadStop.TOKEN_REFUSED, uploader.states.read().stopped)
        assertEquals(1, uploader.outbox.files().size)
        now += 21 * hour
        assertEquals(UploadResult.STOPPED, run().result)
        assertEquals(1, puts.size)
        assertEquals(2, uploader.outbox.files().size)
    }

    @Test
    fun aMissingRepositoryConfirmedStopsUploadingToo() {
        answer = { missing }
        repoAnswers = ArrayDeque(listOf(private, missing))
        assertEquals(UploadResult.REPO_NOT_FOUND, run().result)
        assertEquals(UploadStop.REPO_NOT_FOUND, uploader.states.read().stopped)
        assertEquals(UploadResult.STOPPED, run().result)
    }

    @Test
    fun aPutRefusalTheRepositoryDoesNotConfirmIsRetriedNotAStop() {
        answer = { refused }
        assertEquals(UploadResult.REJECTED, run().result)
        assertNull(uploader.states.read().stopped)
        assertEquals(1, uploader.outbox.files().size)
        assertEquals(mapOf(uploader.outbox.files().single().name to 1), uploader.states.read().refusals)
        answer = { missing }
        assertEquals(UploadResult.REJECTED, run().result)
        assertNull(uploader.states.read().stopped)
        answer = { HttpReply(201, emptyMap(), "{}") }
        assertEquals(UploadResult.OK, run().result)
        assertEquals(emptyMap<String, Int>(), uploader.states.read().refusals)
    }

    @Test
    fun oneRefusalOfTheRepositoryCheckIsAskedAgainBeforeItStops() {
        repoAnswers = ArrayDeque(listOf(refused, private))
        assertEquals(UploadResult.OK, run().result)
        assertNull(uploader.states.read().stopped)
        assertEquals(1, puts.size)
        repoAnswers = ArrayDeque(listOf(refused, refused))
        assertEquals(UploadResult.TOKEN_REFUSED, run(force = true).result)
        assertEquals(UploadStop.TOKEN_REFUSED, uploader.states.read().stopped)
        assertEquals(1, puts.size)
    }

    @Test
    fun aRepositoryThatTurnedPublicGetsNothing() {
        repoAnswer = HttpReply(200, emptyMap(), """{"private":false}""")
        assertEquals(UploadResult.REPO_PUBLIC, run().result)
        assertEquals(0, puts.size)
        assertEquals(UploadStop.REPO_PUBLIC, uploader.states.read().stopped)
        assertEquals("repo_public", host.journal.last()["result"])
        // A check that never answered stops nothing and sends nothing.
        uploader.states.update { it.copy(stopped = null) }
        repoAnswer = HttpReply(503, emptyMap(), "{}")
        assertEquals(UploadResult.SERVER, run().result)
        assertEquals(0, puts.size)
        assertNull(uploader.states.read().stopped)
    }

    @Test
    fun noPermissionAndAMovedRepositoryStop() {
        answer = { HttpReply(403, emptyMap(), """{"message":"Resource not accessible by personal access token"}""") }
        assertEquals(UploadResult.NO_PERMISSION, run().result)
        assertEquals(UploadStop.NO_PERMISSION, uploader.states.read().stopped)
        uploader.states.update { it.copy(stopped = null) }
        answer = { HttpReply(301, mapOf("location" to "https://api.github.com/repositories/9"), "{}") }
        assertEquals(UploadResult.REPO_MOVED, run().result)
        assertEquals(UploadStop.REPO_MOVED, uploader.states.read().stopped)
        uploader.states.update { it.copy(stopped = null) }
        repoAnswer = HttpReply(301, emptyMap(), "{}")
        assertEquals(UploadResult.REPO_MOVED, run().result)
        assertEquals(2, puts.size)
    }

    @Test
    fun aFileRefusedFiveTimesIsDeletedNamedAndDoesNotBlockTheRest() {
        answer = { HttpReply(500, emptyMap(), "{}") }
        run()
        val stuck = uploader.outbox.files().single().name
        run(force = true)
        answer = { request ->
            if (request.url.endsWith(stuck)) HttpReply(422, emptyMap(), """{"message":"Validation Failed"}""")
            else HttpReply(201, emptyMap(), "{}")
        }
        // The later file goes on the first of these runs, past the refused one.
        assertEquals(UploadResult.REJECTED, run().result)
        assertEquals(listOf(stuck), uploader.outbox.files().map { it.name })
        repeat(3) { assertEquals(UploadResult.REJECTED, run().result) }
        assertEquals(listOf(stuck), uploader.outbox.files().map { it.name })
        assertEquals(4, uploader.states.read().refusals[stuck])
        run()
        assertEquals(emptyList<OutboxFile>(), uploader.outbox.files())
        assertEquals(listOf(stuck), uploader.states.read().droppedParts)
        answer = { HttpReply(201, emptyMap(), "{}") }
        run(force = true)
        assertTrue(decode(puts.last()).contains("gaps: outbox part $stuck deleted after 5 refusals\n"))
        assertEquals(emptyList<String>(), uploader.states.read().droppedParts)
    }

    @Test
    fun aMeteredNetworkSendsAtMostOneMebibyteUnlessAsked() {
        host.metered = true
        assertEquals(UploadResult.OK, run().result)
        assertEquals(true, host.journal.last()["metered"])
        // Three large parts waiting, as a catch-up would leave them.
        val dir = java.io.File(temp.root, LogUploader.OUTBOX_DIR)
        for (k in 1..3) java.io.File(dir, "20261229T000000Z-p${k}of3.txt.gz").writeBytes(ByteArray(600 * 1024))
        puts.clear()
        val metered = run()
        assertEquals(UploadResult.PARTIAL, metered.result)
        assertEquals(1, metered.delivered)
        assertEquals(1, puts.size)
        // Upload now sends regardless.
        val asked = run(force = false, anyAmount = true)
        assertEquals(UploadResult.OK, asked.result)
        assertEquals(3, puts.size)
        host.metered = false
        for (k in 1..3) java.io.File(dir, "20261230T000000Z-p${k}of3.txt.gz").writeBytes(ByteArray(600 * 1024))
        assertEquals(UploadResult.OK, run().result)
        assertEquals(false, host.journal.last()["metered"])
    }

    @Test
    fun aRunThatMovesFromWiFiToCellularKeepsTheCapFromThere() {
        assertEquals(UploadResult.OK, run().result)
        val dir = java.io.File(temp.root, LogUploader.OUTBOX_DIR)
        for (k in 1..4) java.io.File(dir, "20261229T000000Z-p${k}of4.txt.gz").writeBytes(ByteArray(600 * 1024))
        puts.clear()
        // Wi-Fi for the first part, cellular after it.
        host.meteredWhen = { puts.isNotEmpty() }
        val moved = run()
        assertEquals(UploadResult.PARTIAL, moved.result)
        assertEquals("one part on Wi-Fi, one within the 1 MiB on cellular", 2, moved.delivered)
        assertEquals(true, host.journal.last()["metered"])
    }

    @Test
    fun onlyARunThatEmptiedTheOutboxCountsAsSuccess() {
        assertEquals(UploadResult.OK, run().result)
        val first = uploader.states.read().lastSuccessMs
        assertEquals(now, first)
        host.metered = true
        val dir = java.io.File(temp.root, LogUploader.OUTBOX_DIR)
        for (k in 1..3) java.io.File(dir, "20261229T000000Z-p${k}of3.txt.gz").writeBytes(ByteArray(600 * 1024))
        now += hour
        assertEquals(UploadResult.PARTIAL, run().result)
        assertEquals("a capped run holds off nothing", first, uploader.states.read().lastSuccessMs)
        now += hour
        host.metered = false
        assertEquals(UploadResult.OK, run().result)
        assertEquals(now, uploader.states.read().lastSuccessMs)
    }

    @Test
    fun aStateWriteDuringARunIsNotUndoneByIt() {
        // A Save that lands while the run builds its batch.
        host.duringCollect = { uploader.states.update { it.copy(stopped = null, tokenExpiry = TokenExpiry.None) } }
        uploader.states.update { it.copy(stopped = UploadStop.TOKEN_REFUSED) }
        assertEquals(UploadResult.OK, run(force = true).result)
        assertNull(uploader.states.read().stopped)
        assertEquals(1, puts.size)
    }

    @Test
    fun aCancelledRunKeepsWhatItDelivered() {
        answer = { HttpReply(500, emptyMap(), "{}") }
        run()
        run(force = true)
        var calls = 0
        answer = {
            if (++calls == 1) {
                HttpReply(201, mapOf(GitHubApi.EXPIRY_HEADER to "2027-01-05 19:00:00 UTC"), "{}")
            } else {
                kotlinx.coroutines.awaitCancellation()
            }
        }
        runBlocking {
            val job = launch { uploader.run(force = false) }
            while (calls < 2) kotlinx.coroutines.delay(5)
            job.cancel()
            job.join()
            uploader.recordBusy()
        }
        val state = uploader.states.read()
        assertEquals(now, state.lastUploadMs)
        assertTrue(state.tokenExpiry is TokenExpiry.At)
        assertEquals(1, uploader.outbox.files().size)
        assertEquals(mapOf("result" to "busy", "files" to 1), host.journal.last().filterKeys { it == "result" || it == "files" })
    }

    @Test
    fun networkWorkRunsOffTheCallersThread() {
        val main = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "pretend-main") }
        try {
            runBlocking(main.asCoroutineDispatcher()) { uploader.run(force = true) }
        } finally {
            main.shutdown()
        }
        assertTrue(threads.isNotEmpty())
        assertTrue("a request was made on the caller's thread: $threads", threads.none { it == "pretend-main" })
    }

    @Test
    fun transientFailuresKeepTheFileForTheNextRun() {
        for ((reply, result) in listOf(
            HttpReply(409, emptyMap(), "{}") to UploadResult.CONFLICT,
            HttpReply(500, emptyMap(), "{}") to UploadResult.SERVER,
            HttpReply(403, mapOf("x-ratelimit-remaining" to "0"), "{}") to UploadResult.RATE_LIMITED,
        )) {
            answer = { reply }
            assertEquals(result, run().result)
            assertEquals(1, uploader.outbox.files().size)
            assertNull(uploader.states.read().stopped)
        }
        answer = { throw IOException("offline") }
        assertEquals(UploadResult.NETWORK, run().result)
        assertEquals(1, uploader.outbox.files().size)
        answer = { HttpReply(422, emptyMap(), """{"message":"Invalid request.\n\n\"sha\" wasn't supplied."}""") }
        assertEquals(UploadResult.OK, run().result)
        assertEquals(0, uploader.outbox.files().size)
    }

    @Test
    fun atMostTwentyFilesARun() {
        answer = { HttpReply(500, emptyMap(), "{}") }
        repeat(25) {
            run(force = true)
        }
        assertEquals(25, uploader.outbox.files().size)
        answer = { HttpReply(201, emptyMap(), "{}") }
        puts.clear()
        val result = run()
        assertEquals(UploadResult.PARTIAL, result.result)
        assertEquals(20, result.delivered)
        assertEquals(5, result.left)
        // Oldest first.
        assertEquals(puts.map { it.url }.sorted(), puts.map { it.url })
        assertEquals(UploadResult.OK, run().result)
    }

    @Test
    fun theRunStopsAtItsTimeBudget() {
        answer = { HttpReply(500, emptyMap(), "{}") }
        repeat(3) { run(force = true) }
        answer = { now += 70_000; HttpReply(201, emptyMap(), "{}") }
        val result = run()
        assertEquals(UploadResult.PARTIAL, result.result)
        assertEquals(2, result.delivered)
    }

    @Test
    fun withoutATokenNothingIsSentAndWithoutARepositoryNothingIsDone() {
        vault.token = null
        assertEquals(UploadResult.NEEDS_SETUP, run().result)
        assertEquals(0, puts.size)
        vault.repo = null
        assertEquals(UploadRun(UploadResult.NEEDS_SETUP, 0, 0, 0), run())
        assertEquals(1, host.journal.size)
    }

    @Test
    fun tokenDays() {
        assertEquals(-1, LogUploader.tokenDays(TokenExpiry.None, now))
        assertEquals(-1, LogUploader.tokenDays(TokenExpiry.Unknown, now))
        assertEquals(21, LogUploader.tokenDays(TokenExpiry.At(now + 21 * 24 * hour + 5), now))
        assertEquals(0, LogUploader.tokenDays(TokenExpiry.At(now + hour), now))
    }

    @Test
    fun theSheetsView() {
        val repo = RepoName("someone", "logs")
        assertEquals(LogUploadPhase.OFF, LogUploadController.ui(null, false, UploadState(), now, false).phase)
        val on = LogUploadController.ui(repo, true, UploadState(lastUploadMs = 5L, tokenExpiry = TokenExpiry.At(now + 30 * 24 * hour)), now, false)
        assertEquals(LogUploadUi(LogUploadPhase.ON, "someone/logs", lastUploadMs = 5L), on)
        val soon = LogUploadController.ui(repo, true, UploadState(tokenExpiry = TokenExpiry.At(now + 21 * 24 * hour + 5)), now, true)
        assertEquals(21, soon.tokenDays)
        assertTrue(soon.running)
        assertNull(soon.lastUploadMs)
        val stopped = LogUploadController.ui(
            repo, true, UploadState(stopped = UploadStop.TOKEN_REFUSED, lastResult = UploadResult.STOPPED), now, false,
        )
        assertEquals(LogUploadPhase.NEEDS_SETUP, stopped.phase)
        assertEquals(LogUploadFailure.TOKEN_REFUSED, stopped.lastFailure)
        assertTrue(stopped.canRetry)
        val public = LogUploadController.ui(repo, true, UploadState(stopped = UploadStop.REPO_PUBLIC), now, false)
        assertEquals(LogUploadFailure.REPO_PUBLIC, public.lastFailure)
        assertEquals(false, LogUploadController.ui(repo, false, UploadState(stopped = UploadStop.REPO_PUBLIC), now, false).canRetry)
        assertEquals(LogUploadPhase.NEEDS_SETUP, LogUploadController.ui(repo, false, UploadState(), now, false).phase)
        assertEquals(
            LogUploadFailure.NETWORK,
            LogUploadController.ui(repo, true, UploadState(lastResult = UploadResult.NETWORK), now, false).lastFailure,
        )
        assertNull(LogUploadController.ui(repo, true, UploadState(lastResult = UploadResult.PARTIAL), now, false).lastFailure)
    }

    private fun decode(request: HttpRequest): String {
        val gz = Base64.getDecoder().decode(JSONObject(request.body!!).getString("content"))
        return GZIPInputStream(ByteArrayInputStream(gz)).readBytes().toString(Charsets.UTF_8)
    }
}

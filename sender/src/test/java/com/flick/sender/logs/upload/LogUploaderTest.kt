package com.flick.sender.logs.upload

import com.flick.sender.logs.LogBundle
import com.flick.sender.logs.LogMasker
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

        override suspend fun busy() = busy
        override suspend fun collect(): UploadCollection {
            collected++
            if (busyAfterCollect) busy = true
            return UploadCollection(
                LogBundle.Phone("1.0.500", 500, "16", "Samsung", "SM-S938U"), "-05:00", emptyList(),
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
    private var answer: (HttpRequest) -> HttpReply = { HttpReply(201, emptyMap(), "{}") }

    private val uploader by lazy {
        LogUploader(
            temp.root, vault,
            GitHubApi({ request -> puts += request; answer(request) }, "Flick/1.0.500"),
            host, clock = { now },
        )
    }

    private fun run(force: Boolean = false) = runBlocking { uploader.run(force) }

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
            mapOf("result" to "ok", "files" to 1, "batch_kb" to 0L, "outbox" to 0, "token_days" to 7),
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

    @Test
    fun aRefusedTokenStopsUploadingButBatchesKeepCollecting() {
        answer = { HttpReply(401, emptyMap(), """{"message":"Bad credentials"}""") }
        assertEquals(UploadResult.TOKEN_REFUSED, run().result)
        assertEquals(UploadStop.TOKEN_REFUSED, uploader.states.read().stopped)
        assertEquals(1, uploader.outbox.files().size)
        now += 21 * hour
        assertEquals(UploadResult.STOPPED, run().result)
        assertEquals(1, puts.size)
        assertEquals(2, uploader.outbox.files().size)
    }

    @Test
    fun aMissingRepositoryStopsUploadingToo() {
        answer = { HttpReply(404, emptyMap(), "{}") }
        assertEquals(UploadResult.REPO_NOT_FOUND, run().result)
        assertEquals(UploadStop.REPO_NOT_FOUND, uploader.states.read().stopped)
        assertEquals(UploadResult.STOPPED, run().result)
    }

    @Test
    fun transientFailuresKeepTheFileForTheNextRun() {
        for ((reply, result) in listOf(
            HttpReply(409, emptyMap(), "{}") to UploadResult.CONFLICT,
            HttpReply(500, emptyMap(), "{}") to UploadResult.SERVER,
            HttpReply(403, mapOf("x-ratelimit-remaining" to "0"), "{}") to UploadResult.RATE_LIMITED,
            HttpReply(422, emptyMap(), """{"message":"Validation Failed"}""") to UploadResult.REJECTED,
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

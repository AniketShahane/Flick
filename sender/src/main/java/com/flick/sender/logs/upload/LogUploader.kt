package com.flick.sender.logs.upload

import com.flick.sender.logs.LogBundle
import com.flick.sender.logs.LogMasker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Base64

/** A batch's sources, read for one build; [close] releases what reading them opened. */
internal class UploadCollection(
    val phone: LogBundle.Phone,
    val zone: String,
    val tvStatus: List<String>,
    val devices: List<BatchDevice>,
    val masker: LogMasker,
    val close: () -> Unit = {},
)

/** What a run needs of the app. */
internal interface UploadHost {
    /** A cast is starting or playing, or a TV update, TV setup or phone self-update holds the TV or the network. */
    suspend fun busy(): Boolean

    /** The phone's sections and each paired TV's, fetched live first where the TV is reachable and not busy. */
    suspend fun collect(): UploadCollection

    /** The run's `log_upload` journal line. */
    fun journal(fields: Array<Pair<String, Any?>>)

    /** An `[upload]` detailed-log line. Never the token or the repository. */
    fun log(message: String)
}

/** What a run did. [delivered] files went to GitHub; [left] wait in the outbox. */
internal data class UploadRun(val result: UploadResult, val delivered: Int, val batchKb: Long, val left: Int)

/**
 * One upload run (log-upload contract §6–7): builds a batch when one is due, then drains the
 * outbox oldest first. Never throws for an IO or network failure; a cancelled run commits
 * nothing it had not already committed.
 */
internal class LogUploader(
    dir: File,
    private val vault: TokenVault,
    private val api: GitHubApi,
    private val host: UploadHost,
    private val clock: () -> Long,
    private val runBudgetMs: Long = RUN_BUDGET_MS,
) {
    val states = UploadStateStore(dir)
    val outbox = Outbox(File(dir, OUTBOX_DIR), states)

    /** [force] builds a batch whatever the last one's age; [interrupted] is polled while a batch is built. */
    suspend fun run(force: Boolean, interrupted: () -> Boolean = { false }): UploadRun {
        val startedAt = clock()
        val repo = withContext(Dispatchers.IO) { vault.repo() } ?: return UploadRun(UploadResult.NEEDS_SETUP, 0, 0, 0)
        if (host.busy()) return finish(UploadRun(UploadResult.BUSY, 0, 0, outboxCount()), null)
        val token = withContext(Dispatchers.IO) { vault.token() }
        var state = withContext(Dispatchers.IO) {
            states.read().also { outbox.recover(it.lastBatch) }
        }
        var batchKb = 0L
        if (force || due(state, startedAt)) {
            val built = build(state, startedAt, interrupted) ?: return finish(UploadRun(UploadResult.BUSY, 0, 0, outboxCount()), null)
            if (built is Built.Failed) return finish(UploadRun(UploadResult.FAILED, 0, 0, outboxCount()), null)
            batchKb = (built as Built.Done).bytes / 1024L
            state = withContext(Dispatchers.IO) { states.read() }
        }
        if (token == null) return finish(UploadRun(UploadResult.NEEDS_SETUP, 0, batchKb, outboxCount()), null)
        if (state.stopped != null) return finish(UploadRun(UploadResult.STOPPED, 0, batchKb, outboxCount()), null)
        return drain(repo, token, startedAt, batchKb)
    }

    /** The journal line of a run a cast cancelled. */
    suspend fun recordBusy() {
        finish(UploadRun(UploadResult.BUSY, 0, 0, outboxCount()), null)
    }

    private sealed interface Built {
        class Done(val bytes: Long) : Built
        data object Failed : Built
    }

    /** Null when the run must give way. */
    private suspend fun build(state: UploadState, nowMs: Long, interrupted: () -> Boolean): Built? {
        val collection = host.collect()
        try {
            if (interrupted() || host.busy()) return null
            val input = BatchInput(
                nowMs = nowMs,
                name = nextName(nowMs, state.lastBatch),
                phone = collection.phone,
                zone = collection.zone,
                tokenExpiry = state.tokenExpiry,
                tvStatus = collection.tvStatus,
                devices = collection.devices,
                cursors = state.cursors,
                dropped = state.dropped,
                masker = collection.masker,
            )
            return withContext(Dispatchers.IO) {
                val built = try {
                    UploadBatch.build(input, abort = interrupted)
                } catch (_: BatchAborted) {
                    return@withContext null
                } catch (e: Exception) {
                    host.log("batch failed ${e.javaClass.simpleName}")
                    return@withContext Built.Failed
                }
                if (!outbox.commit(built, state, nowMs)) {
                    host.log("batch not stored parts=${built.parts.size}")
                    return@withContext Built.Failed
                }
                val dropped = outbox.trim()
                if (dropped.isNotEmpty()) {
                    val now = states.read()
                    states.write(now.copy(dropped = now.dropped + dropped))
                    host.log("outbox over cap dropped=${dropped.size}")
                }
                val bytes = built.parts.sumOf { it.size.toLong() }
                host.log("batch ${built.name} parts=${built.parts.size} lines=${built.lines} gaps=${built.gaps.size} bytes=$bytes")
                Built.Done(bytes)
            }
        } finally {
            runCatching { collection.close() }
        }
    }

    private suspend fun drain(repo: RepoName, token: String, startedAt: Long, batchKb: Long): UploadRun {
        val deadline = startedAt + runBudgetMs
        var delivered = 0
        var result = UploadResult.OK
        var expiry: TokenExpiry? = null
        var stop: UploadStop? = null
        val files = withContext(Dispatchers.IO) { outbox.files() }
        for ((index, file) in files.withIndex()) {
            if (index >= MAX_FILES_PER_RUN || clock() >= deadline) {
                result = UploadResult.PARTIAL
                break
            }
            if (host.busy()) {
                result = UploadResult.BUSY
                break
            }
            val content = withContext(Dispatchers.IO) { runCatching { file.file.readBytes() }.getOrNull() }
            if (content == null) {
                withContext(Dispatchers.IO) { outbox.delete(file) }
                continue
            }
            val base64 = Base64.getEncoder().encodeToString(content)
            val answer = withTimeoutOrNull(maxOf(1L, deadline - clock())) {
                api.put(repo, GitHubApi.path(file), GitHubApi.message(file), base64, token)
            }
            if (answer == null) {
                result = UploadResult.PARTIAL
                break
            }
            answer.expiry?.let { expiry = it }
            host.log("put part=${file.part}/${file.parts} status=${answer.status} outcome=${answer.outcome.name.lowercase()}")
            when (answer.outcome) {
                PutOutcome.DELIVERED, PutOutcome.ALREADY_THERE -> {
                    withContext(Dispatchers.IO) { outbox.delete(file) }
                    delivered++
                }
                PutOutcome.TOKEN_REFUSED -> {
                    result = UploadResult.TOKEN_REFUSED
                    stop = UploadStop.TOKEN_REFUSED
                }
                PutOutcome.REPO_NOT_FOUND -> {
                    result = UploadResult.REPO_NOT_FOUND
                    stop = UploadStop.REPO_NOT_FOUND
                }
                PutOutcome.RATE_LIMITED -> result = UploadResult.RATE_LIMITED
                PutOutcome.CONFLICT -> result = UploadResult.CONFLICT
                PutOutcome.SERVER -> result = UploadResult.SERVER
                PutOutcome.NETWORK -> result = UploadResult.NETWORK
                PutOutcome.REJECTED -> result = UploadResult.REJECTED
            }
            if (result != UploadResult.OK) break
        }
        val left = outboxCount()
        if (result == UploadResult.OK && left > 0) result = UploadResult.PARTIAL
        return finish(UploadRun(result, delivered, batchKb, left), Finish(expiry, stop, delivered > 0))
    }

    private class Finish(val expiry: TokenExpiry?, val stop: UploadStop?, val delivered: Boolean)

    private suspend fun finish(run: UploadRun, details: Finish?): UploadRun {
        val now = clock()
        val state = withContext(Dispatchers.IO) {
            val read = states.read()
            val success = run.result == UploadResult.OK || run.result == UploadResult.PARTIAL
            val next = read.copy(
                lastResult = run.result,
                lastResultMs = now,
                lastSuccessMs = if (success) now else read.lastSuccessMs,
                lastUploadMs = if (details?.delivered == true) now else read.lastUploadMs,
                stopped = details?.stop ?: read.stopped,
                tokenExpiry = details?.expiry ?: read.tokenExpiry,
            )
            states.write(next)
            next
        }
        val days = tokenDays(state.tokenExpiry, now)
        host.journal(
            arrayOf(
                "result" to run.result.token,
                "files" to run.delivered,
                "batch_kb" to run.batchKb,
                "outbox" to run.left,
                "token_days" to days,
            ),
        )
        host.log("run result=${run.result.token} files=${run.delivered} batch_kb=${run.batchKb} outbox=${run.left} token_days=$days")
        return run
    }

    private suspend fun outboxCount(): Int = withContext(Dispatchers.IO) { outbox.files().size }

    companion object {
        const val OUTBOX_DIR = "outbox"
        const val BATCH_EVERY_MS = 20L * 60 * 60 * 1000
        const val RUN_BUDGET_MS = 2L * 60 * 1000
        const val MAX_FILES_PER_RUN = 20
        private const val DAY_MS = 24L * 60 * 60 * 1000

        fun due(state: UploadState, nowMs: Long): Boolean =
            state.lastBatchMs <= 0L || nowMs - state.lastBatchMs >= BATCH_EVERY_MS || nowMs < state.lastBatchMs

        /** A name later than [last]'s, so two batches never share a path. */
        fun nextName(nowMs: Long, last: String?): String {
            val lastMs = last?.let(UploadBatch::nameMs) ?: return UploadBatch.name(nowMs)
            return UploadBatch.name(if (nowMs / 1000L > lastMs / 1000L) nowMs else lastMs + 1000L)
        }

        /** Whole days left, `-1` when unknown or never. */
        fun tokenDays(expiry: TokenExpiry, nowMs: Long): Int = when (expiry) {
            is TokenExpiry.At -> Math.floorDiv(expiry.epochMs - nowMs, DAY_MS).coerceIn(-1L, 9_999L).toInt()
            else -> -1
        }
    }
}

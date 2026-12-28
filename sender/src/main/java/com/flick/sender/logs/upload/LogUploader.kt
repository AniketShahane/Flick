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

    /** The active network is metered; a VPN can make it so. Asked again before each file. */
    fun metered(): Boolean

    /** The active network is roaming. */
    fun roaming(): Boolean = false

    /** The run's `log_upload` journal line. */
    fun journal(fields: Array<Pair<String, Any?>>)

    /** An `[upload]` detailed-log line. Never the token or the repository. */
    fun log(message: String)
}

/** What a run did. [delivered] files went to GitHub; [left] wait in the outbox. */
internal data class UploadRun(val result: UploadResult, val delivered: Int, val batchKb: Long, val left: Int)

/**
 * One upload run (log-upload contract §6–7): builds a batch when one is due, checks the
 * repository is still private, then drains the outbox oldest first. Runs on the IO
 * dispatcher; never throws for an IO or network failure. Each delivered file is recorded
 * as it lands, so a cancelled run keeps what it sent.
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

    private class Progress(@Volatile var metered: Boolean) {
        @Volatile var delivered = 0
        @Volatile var batchKb = 0L
    }

    @Volatile private var progress = Progress(metered = false)

    /**
     * [force] builds a batch whatever the last one's age; [anyAmount] sends everything even on
     * a metered network (Upload now); [interrupted] is polled while a batch is built.
     */
    suspend fun run(force: Boolean, anyAmount: Boolean = force, interrupted: () -> Boolean = { false }): UploadRun =
        withContext(Dispatchers.IO) {
            val startedAt = clock()
            // First, so a run cut short at once never journals the last run's counts.
            val run = Progress(metered = runCatching { host.metered() }.getOrDefault(true))
            progress = run
            val repo = vault.repo() ?: return@withContext UploadRun(UploadResult.NEEDS_SETUP, 0, 0, 0)
            if (host.busy()) return@withContext finish(UploadResult.BUSY)
            val token = vault.token()
            val before = states.read()
            outbox.recover(before.lastBatch)
            if (force || due(before, startedAt)) {
                when (val built = build(before, startedAt, interrupted)) {
                    null -> return@withContext finish(UploadResult.BUSY)
                    Built.Failed -> return@withContext finish(UploadResult.FAILED)
                    is Built.Done -> run.batchKb = built.bytes / 1024L
                }
            }
            if (token == null) return@withContext finish(UploadResult.NEEDS_SETUP)
            if (states.read().stopped != null) return@withContext finish(UploadResult.STOPPED)
            if (outbox.files().isEmpty()) return@withContext finish(UploadResult.OK)
            if (host.busy()) return@withContext finish(UploadResult.BUSY)
            checkRepo(repo, token)?.let { return@withContext finish(it) }
            drain(repo, token, startedAt, anyAmount)
        }

    /** Unknown counts as roaming. */
    fun roaming(): Boolean = runCatching { host.roaming() }.getOrDefault(true)

    /** The journal line of a run a cast cancelled, with whatever it had delivered. */
    suspend fun recordBusy() {
        withContext(Dispatchers.IO) { finish(UploadResult.BUSY) }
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
                droppedParts = state.droppedParts,
            )
            val built = try {
                UploadBatch.build(input, abort = interrupted)
            } catch (_: BatchAborted) {
                return null
            } catch (e: Exception) {
                host.log("batch failed ${e.javaClass.simpleName}")
                return Built.Failed
            }
            if (!outbox.commit(built, nowMs)) {
                host.log("batch not stored parts=${built.parts.size}")
                return Built.Failed
            }
            val dropped = outbox.trim()
            if (dropped.isNotEmpty()) {
                states.update { it.copy(dropped = it.dropped + dropped) }
                host.log("outbox over cap dropped=${dropped.size}")
            }
            val bytes = built.parts.sumOf { it.size.toLong() }
            host.log("batch ${built.name} parts=${built.parts.size} lines=${built.lines} gaps=${built.gaps.size} bytes=$bytes")
            return Built.Done(bytes)
        } finally {
            runCatching { collection.close() }
        }
    }

    /** Null when the repository is still there, still private and this token still sees it; else the run's result. */
    private suspend fun checkRepo(repo: RepoName, token: String): UploadResult? {
        val first = api.checkRepo(repo, token)
        noteExpiry(first.expiry)
        val check = when (first.outcome) {
            // One refusal could be GitHub's own hiccup; a second in a row is the answer.
            RepoCheck.TokenRefused, RepoCheck.NotVisible -> api.checkRepo(repo, token).also { noteExpiry(it.expiry) }
            else -> first
        }
        host.log("repo check status=${check.status}")
        return when (val outcome = check.outcome) {
            RepoCheck.Private -> null
            else -> verdict(outcome, check.status)
        }
    }

    private fun verdict(check: RepoCheck, status: Int): UploadResult = when (check) {
        RepoCheck.Private -> UploadResult.OK
        RepoCheck.Public -> stop(UploadStop.REPO_PUBLIC)
        RepoCheck.TokenRefused -> stop(UploadStop.TOKEN_REFUSED)
        RepoCheck.NotVisible -> stop(UploadStop.REPO_NOT_FOUND)
        RepoCheck.Moved -> stop(UploadStop.REPO_MOVED)
        RepoCheck.RateLimited -> UploadResult.RATE_LIMITED
        RepoCheck.Unreachable -> if (status >= 500) UploadResult.SERVER else UploadResult.NETWORK
        is RepoCheck.Other -> if (status == 200) UploadResult.SERVER else UploadResult.REJECTED
    }

    private fun stop(reason: UploadStop): UploadResult {
        states.update { it.copy(stopped = reason) }
        return reason.result
    }

    /** [anyAmount] lifts the metered cap, which counts only what went over a metered network. */
    private suspend fun drain(repo: RepoName, token: String, startedAt: Long, anyAmount: Boolean): UploadRun {
        val deadline = startedAt + runBudgetMs
        var result = UploadResult.OK
        var rejected = false
        var meteredBytes = 0L
        for ((index, file) in outbox.files().withIndex()) {
            val size = file.file.length()
            // The network can change mid-run, Wi-Fi to cellular.
            val metered = runCatching { host.metered() }.getOrDefault(true)
            if (metered) progress.metered = true
            val overCap = metered && !anyAmount && (meteredBytes + size > METERED_BYTES_PER_RUN) &&
                (meteredBytes > 0L || size > METERED_BYTES_PER_RUN)
            if (index >= MAX_FILES_PER_RUN || clock() >= deadline || overCap) {
                result = UploadResult.PARTIAL
                break
            }
            if (host.busy()) {
                result = UploadResult.BUSY
                break
            }
            val content = runCatching { file.file.readBytes() }.getOrNull()
            if (content == null) {
                outbox.delete(file)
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
            host.log("put part=${file.part}/${file.parts} status=${answer.status} outcome=${answer.outcome.name.lowercase()}")
            if (metered) meteredBytes += content.size
            when (answer.outcome) {
                PutOutcome.DELIVERED, PutOutcome.ALREADY_THERE -> delivered(file, answer.expiry)
                PutOutcome.TOKEN_REFUSED, PutOutcome.REPO_NOT_FOUND -> {
                    noteExpiry(answer.expiry)
                    // Confirmed by the repository itself before anything stops for good.
                    val check = api.checkRepo(repo, token)
                    noteExpiry(check.expiry)
                    host.log("refusal check status=${check.status}")
                    if (check.outcome == RepoCheck.Private) {
                        refused(file)
                        rejected = true
                    } else {
                        result = verdict(check.outcome, check.status)
                    }
                }
                PutOutcome.NO_PERMISSION -> result = stop(UploadStop.NO_PERMISSION)
                PutOutcome.MOVED -> result = stop(UploadStop.REPO_MOVED)
                PutOutcome.RATE_LIMITED -> result = UploadResult.RATE_LIMITED
                PutOutcome.CONFLICT -> result = UploadResult.CONFLICT
                PutOutcome.SERVER -> result = UploadResult.SERVER
                PutOutcome.NETWORK -> result = UploadResult.NETWORK
                PutOutcome.REJECTED -> {
                    noteExpiry(answer.expiry)
                    refused(file)
                    rejected = true
                }
            }
            if (result != UploadResult.OK) break
        }
        if (result == UploadResult.OK && rejected) result = UploadResult.REJECTED
        if (result == UploadResult.OK && outbox.files().isNotEmpty()) result = UploadResult.PARTIAL
        return finish(result)
    }

    private fun delivered(file: OutboxFile, expiry: TokenExpiry?) {
        outbox.delete(file)
        val now = clock()
        states.update {
            it.copy(lastUploadMs = now, tokenExpiry = expiry ?: it.tokenExpiry, refusals = it.refusals - file.name)
        }
        progress.delivered++
    }

    /** One more refusal of [file]; at the last one it is deleted and named in the next batch. */
    private fun refused(file: OutboxFile) {
        var gone = false
        states.update { state ->
            val count = (state.refusals[file.name] ?: 0) + 1
            if (count >= UploadStateStore.MAX_REFUSALS) {
                gone = true
                state.copy(refusals = state.refusals - file.name, droppedParts = state.droppedParts + file.name)
            } else {
                state.copy(refusals = state.refusals + (file.name to count))
            }
        }
        if (gone) {
            outbox.delete(file)
            host.log("part deleted after ${UploadStateStore.MAX_REFUSALS} refusals")
        }
    }

    private fun noteExpiry(expiry: TokenExpiry?) {
        if (expiry != null) states.update { it.copy(tokenExpiry = expiry) }
    }

    /** Blocking: records the run and writes its journal line. */
    private fun finish(result: UploadResult): UploadRun {
        val run = progress
        val left = outbox.files()
        val names = left.mapTo(HashSet()) { it.name }
        val now = clock()
        val success = result == UploadResult.OK && left.isEmpty()
        val state = states.update {
            it.copy(
                lastResult = result,
                lastResultMs = now,
                lastSuccessMs = if (success) now else it.lastSuccessMs,
                refusals = it.refusals.filterKeys(names::contains),
            )
        } ?: states.read()
        val days = tokenDays(state.tokenExpiry, now)
        val outcome = UploadRun(result, run.delivered, run.batchKb, left.size)
        host.journal(
            arrayOf(
                "result" to result.token,
                "files" to outcome.delivered,
                "batch_kb" to outcome.batchKb,
                "outbox" to outcome.left,
                "token_days" to days,
                "metered" to run.metered,
            ),
        )
        host.log(
            "run result=${result.token} files=${outcome.delivered} batch_kb=${outcome.batchKb} outbox=${outcome.left} " +
                "token_days=$days metered=${run.metered}",
        )
        return outcome
    }

    companion object {
        const val OUTBOX_DIR = "outbox"
        const val BATCH_EVERY_MS = 20L * 60 * 60 * 1000
        const val RUN_BUDGET_MS = 2L * 60 * 1000
        const val MAX_FILES_PER_RUN = 20
        /** On a metered network a run sends at most this much gzip, unless the person asked (Upload now). */
        const val METERED_BYTES_PER_RUN = 1024L * 1024L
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

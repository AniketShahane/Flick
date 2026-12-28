package com.flick.sender.logs.upload

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/** Why uploading stopped until the person sets up again or taps Try again (log-upload contract §7). */
internal enum class UploadStop(val result: UploadResult) {
    TOKEN_REFUSED(UploadResult.TOKEN_REFUSED),
    REPO_NOT_FOUND(UploadResult.REPO_NOT_FOUND),
    REPO_PUBLIC(UploadResult.REPO_PUBLIC),
    NO_PERMISSION(UploadResult.NO_PERMISSION),
    REPO_MOVED(UploadResult.REPO_MOVED),
}

/** A run's result, as the `log_upload` journal line and the Diagnostics sheet name it. */
internal enum class UploadResult(val token: String) {
    OK("ok"),
    /** The run's file or time limit left files in the outbox. */
    PARTIAL("partial"),
    BUSY("busy"),
    TOKEN_REFUSED("token_refused"),
    REPO_NOT_FOUND("repo_not_found"),
    /** The repository answered as public (or not as private): nothing is sent to it. */
    REPO_PUBLIC("repo_public"),
    /** A 403 that is not rate limiting: the token cannot write there. */
    NO_PERMISSION("no_permission"),
    /** A 3xx: the repository was renamed or moved. */
    REPO_MOVED("repo_moved"),
    RATE_LIMITED("rate_limited"),
    CONFLICT("conflict"),
    SERVER("server"),
    NETWORK("network"),
    /** A 4xx the contract names no handling for: retried next run. */
    REJECTED("rejected"),
    /** Stopped by an earlier refusal: batches still collect, nothing is sent. */
    STOPPED("stopped"),
    /** No token on hand, or it no longer decrypts. */
    NEEDS_SETUP("needs_setup"),
    /** The run itself failed on this phone (storage). */
    FAILED("failed"),
    ;

    companion object {
        fun of(token: String?): UploadResult? = entries.firstOrNull { it.token == token }
    }
}

/** Everything the upload keeps beside the outbox, written as one file. */
internal data class UploadState(
    val lastBatchMs: Long = 0L,
    val lastBatch: String? = null,
    /** The last run that ended `ok` with the outbox empty; a capped or partial run does not count. */
    val lastSuccessMs: Long = 0L,
    /** The last time a file was delivered. */
    val lastUploadMs: Long = 0L,
    val lastResult: UploadResult? = null,
    val lastResultMs: Long = 0L,
    val stopped: UploadStop? = null,
    val tokenExpiry: TokenExpiry = TokenExpiry.Unknown,
    val cursors: Map<String, Cursor> = emptyMap(),
    val dropped: List<String> = emptyList(),
    /** Outbox parts deleted after [MAX_REFUSALS] refusals, named in the next batch. */
    val droppedParts: List<String> = emptyList(),
    /** Refusals so far, by outbox file name. */
    val refusals: Map<String, Int> = emptyMap(),
) {
    companion object {
        fun encode(state: UploadState): String {
            val out = StringBuilder()
            fun put(key: String, value: Any) = out.append(key).append('=').append(value).append('\n')
            put("lastBatchMs", state.lastBatchMs)
            state.lastBatch?.let { put("lastBatch", it) }
            put("lastSuccessMs", state.lastSuccessMs)
            put("lastUploadMs", state.lastUploadMs)
            state.lastResult?.let { put("lastResult", it.token) }
            put("lastResultMs", state.lastResultMs)
            state.stopped?.let { put("stopped", it.name) }
            when (val expiry = state.tokenExpiry) {
                TokenExpiry.Unknown -> Unit
                TokenExpiry.None -> put("tokenExpiry", "none")
                is TokenExpiry.At -> put("tokenExpiry", expiry.epochMs)
            }
            if (state.dropped.isNotEmpty()) put("dropped", state.dropped.joinToString(","))
            if (state.droppedParts.isNotEmpty()) put("droppedParts", state.droppedParts.joinToString(","))
            for ((name, count) in state.refusals.toSortedMap()) put("refusals.$name", count)
            for ((key, cursor) in state.cursors.toSortedMap()) put("cursor.$key", "${cursor.lastMs},${cursor.atLastMs}")
            return out.toString()
        }

        fun decode(text: String): UploadState {
            val fields = LinkedHashMap<String, String>()
            for (line in text.lineSequence()) {
                val at = line.indexOf('=')
                if (at > 0) fields[line.substring(0, at)] = line.substring(at + 1)
            }
            val cursors = HashMap<String, Cursor>()
            for ((key, value) in fields) {
                if (!key.startsWith("cursor.")) continue
                val last = value.substringBefore(',').toLongOrNull() ?: continue
                val at = value.substringAfter(',', "").toIntOrNull()?.takeIf { it >= 0 } ?: continue
                cursors[key.removePrefix("cursor.")] = Cursor(last, at)
            }
            val refusals = HashMap<String, Int>()
            for ((key, value) in fields) {
                if (!key.startsWith("refusals.")) continue
                val name = key.removePrefix("refusals.").takeIf { Outbox.parse(it) != null } ?: continue
                value.toIntOrNull()?.takeIf { it > 0 }?.let { refusals[name] = it }
            }
            val expiry = when (val raw = fields["tokenExpiry"]) {
                null -> TokenExpiry.Unknown
                "none" -> TokenExpiry.None
                else -> raw.toLongOrNull()?.let { TokenExpiry.At(it) } ?: TokenExpiry.Unknown
            }
            return UploadState(
                lastBatchMs = fields["lastBatchMs"]?.toLongOrNull() ?: 0L,
                lastBatch = fields["lastBatch"]?.takeIf { UploadBatch.nameMs(it) != null },
                lastSuccessMs = fields["lastSuccessMs"]?.toLongOrNull() ?: 0L,
                lastUploadMs = fields["lastUploadMs"]?.toLongOrNull() ?: 0L,
                lastResult = UploadResult.of(fields["lastResult"]),
                lastResultMs = fields["lastResultMs"]?.toLongOrNull() ?: 0L,
                stopped = fields["stopped"]?.let { name -> UploadStop.entries.firstOrNull { it.name == name } },
                tokenExpiry = expiry,
                cursors = cursors,
                dropped = fields["dropped"]?.split(',')?.filter { UploadBatch.nameMs(it) != null }.orEmpty(),
                droppedParts = fields["droppedParts"]?.split(',')?.filter { Outbox.parse(it) != null }.orEmpty(),
                refusals = refusals,
            )
        }
    }
}

/**
 * [UploadState] in `state.txt`, replaced whole: written aside, synced, renamed into place.
 * Every change goes through [update], which reads what is on disk now, so two writers never
 * undo each other's fields.
 */
internal class UploadStateStore(private val dir: File) {
    private val file get() = File(dir, FILE)
    private val lock = Any()

    fun read(): UploadState = synchronized(lock) {
        runCatching {
            if (file.isFile) UploadState.decode(file.readText(StandardCharsets.UTF_8)) else UploadState()
        }.getOrDefault(UploadState())
    }

    /** Applies [change] to the state on disk now; null when it could not be written. Blocking. */
    fun update(change: (UploadState) -> UploadState): UploadState? = synchronized(lock) {
        val next = change(read())
        if (write(next)) next else null
    }

    private fun write(state: UploadState): Boolean = runCatching {
        dir.mkdirs()
        val tmp = File(dir, "$FILE.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(UploadState.encode(state).toByteArray(StandardCharsets.UTF_8))
            out.fd.sync()
        }
        tmp.renameTo(file) || (file.delete() && tmp.renameTo(file))
    }.getOrDefault(false)

    fun delete() = synchronized(lock) {
        runCatching { File(dir, FILE).delete() }
        runCatching { File(dir, "$FILE.tmp").delete() }
        Unit
    }

    companion object {
        const val FILE = "state.txt"
        /** Refusals of one file, across runs, before it is deleted unsent. */
        const val MAX_REFUSALS = 5
    }
}

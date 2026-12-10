package com.flick.sender.logs

import com.flick.sender.update.UpdateProtocol
import java.io.File
import java.nio.charset.StandardCharsets

/** The record kept beside a TV's copy (contract §6). */
internal data class TvLogRecord(
    val copiedAtMs: Long,
    val versionCode: Int,
    val versionName: String,
    val nowMs: Long,
    val rawSize: Int,
    val sha256: String,
)

/** A stored copy, read back and verified. */
internal class TvLogCopy(val record: TvLogRecord, val text: String)

/**
 * The phone's newest copy of each paired TV's logs (contract §6): `<tvId>.gz` and
 * `<tvId>.rec` under [dir]. Kept unmasked: this is private storage, and masking happens only
 * when a bundle is made. Not thread-safe; [TvLogs] calls it from one IO-confined path.
 */
internal class TvLogCopies(private val dir: File) {

    /** Replaces [tvId]'s copy with [logs], each file written aside and renamed into place. */
    fun save(tvId: String, logs: FetchedLogs, copiedAtMs: Long): Boolean {
        if (!UpdateProtocol.idValue(tvId)) return false
        return runCatching {
            dir.mkdirs()
            val record = TvLogRecord(
                copiedAtMs, logs.versionCode, logs.versionName, logs.nowMs,
                logs.text.toByteArray(StandardCharsets.UTF_8).size, LogsPayload.sha256Hex(logs.gzip),
            )
            val gzTmp = File(dir, "$tvId.gz.tmp").apply { writeBytes(logs.gzip) }
            val recTmp = File(dir, "$tvId.rec.tmp").apply { writeText(encode(record), StandardCharsets.UTF_8) }
            // The record carries the gzip's hash, so a crash between the renames leaves a pair
            // that [read] refuses rather than one that mixes two copies.
            replace(gzTmp, gz(tvId)) && replace(recTmp, rec(tvId))
        }.getOrDefault(false)
    }

    fun record(tvId: String): TvLogRecord? {
        if (!UpdateProtocol.idValue(tvId)) return null
        return runCatching { decode(rec(tvId).readText(StandardCharsets.UTF_8)) }.getOrNull()
    }

    /** The copy, only when its bytes still match its record. */
    fun read(tvId: String): TvLogCopy? {
        val record = record(tvId) ?: return null
        return runCatching {
            val gzip = gz(tvId).readBytes()
            if (LogsPayload.sha256Hex(gzip) != record.sha256) return null
            val raw = LogsPayload.inflate(gzip, record.rawSize) ?: return null
            if (raw.size != record.rawSize) return null
            TvLogCopy(record, LogsPayload.utf8(raw) ?: return null)
        }.getOrNull()
    }

    fun delete(tvId: String) {
        if (!UpdateProtocol.idValue(tvId)) return
        for (suffix in listOf(".gz", ".rec", ".gz.tmp", ".rec.tmp")) runCatching { File(dir, tvId + suffix).delete() }
    }

    /** Deletes every copy whose TV is not in [paired]. */
    fun prune(paired: Set<String>) {
        val files = dir.listFiles() ?: return
        for (file in files) {
            val tvId = file.name.substringBefore('.')
            if (tvId !in paired) runCatching { file.delete() }
        }
    }

    private fun gz(tvId: String) = File(dir, "$tvId.gz")
    private fun rec(tvId: String) = File(dir, "$tvId.rec")

    private fun replace(from: File, to: File): Boolean {
        if (from.renameTo(to)) return true
        to.delete()
        return from.renameTo(to)
    }

    companion object {
        const val DIR = "tv-logs"

        fun encode(record: TvLogRecord): String = listOf(
            "copiedAtMs=${record.copiedAtMs}",
            "versionCode=${record.versionCode}",
            "versionName=${record.versionName}",
            "nowMs=${record.nowMs}",
            "rawSize=${record.rawSize}",
            "sha256=${record.sha256}",
        ).joinToString("\n", postfix = "\n")

        fun decode(text: String): TvLogRecord? {
            val fields = text.lineSequence().filter { '=' in it }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
            val copiedAt = fields["copiedAtMs"]?.toLongOrNull() ?: return null
            val code = fields["versionCode"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val name = fields["versionName"]?.takeIf(UpdateProtocol::versionNameValue) ?: return null
            val now = fields["nowMs"]?.toLongOrNull() ?: return null
            val raw = fields["rawSize"]?.toIntOrNull()?.takeIf { it in 1..LogsProtocol.MAX_BYTES } ?: return null
            val sha = fields["sha256"]?.takeIf(UpdateProtocol::sha256Value) ?: return null
            return TvLogRecord(copiedAt, code, name, now, raw, sha)
        }
    }
}

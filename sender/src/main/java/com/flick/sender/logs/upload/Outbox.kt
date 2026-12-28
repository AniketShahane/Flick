package com.flick.sender.logs.upload

import java.io.File
import java.io.FileOutputStream

/** One part file waiting in the outbox. */
internal class OutboxFile(val file: File, val batch: String, val part: Int, val parts: Int) {
    val name: String get() = file.name
}

/**
 * Batches waiting to be sent (log-upload contract §6.3), drained oldest first. A batch's
 * parts and its cursors land together: parts are written as `.tmp`, the state naming the
 * batch is renamed into place, and only then do the parts take their names; [recover]
 * finishes or discards whatever a crash left between those steps.
 */
internal class Outbox(private val dir: File, private val states: UploadStateStore, private val capBytes: Long = CAP_BYTES) {

    /**
     * Writes [batch] and moves the cursors in one step; the notes the batch named are cleared,
     * anything else in the state is left as it is on disk. False when storage failed and nothing moved.
     */
    fun commit(batch: BuiltBatch, nowMs: Long): Boolean {
        val tmps = ArrayList<File>()
        val ok = runCatching {
            dir.mkdirs()
            batch.parts.forEachIndexed { index, bytes ->
                val tmp = File(dir, UploadBatch.fileName(batch.name, index + 1, batch.parts.size) + TMP)
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                tmps += tmp
            }
            states.update {
                it.copy(
                    lastBatch = batch.name,
                    lastBatchMs = nowMs,
                    cursors = batch.cursors,
                    dropped = it.dropped - batch.namedDropped.toSet(),
                    droppedParts = it.droppedParts - batch.namedParts.toSet(),
                )
            } != null
        }.getOrDefault(false)
        if (!ok) {
            tmps.forEach { runCatching { it.delete() } }
            return false
        }
        for (tmp in tmps) finish(tmp)
        return true
    }

    /** Names the parts of [committed] that a crash left as `.tmp`; deletes every other `.tmp`. */
    fun recover(committed: String?) {
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (!file.name.endsWith(TMP)) continue
            val part = parse(file.name.removeSuffix(TMP))
            if (part != null && part.first == committed) finish(file) else runCatching { file.delete() }
        }
    }

    /** Every part, oldest batch first, then by part number. */
    fun files(): List<OutboxFile> = dir.listFiles().orEmpty()
        .mapNotNull { file -> parse(file.name)?.let { (batch, part, parts) -> OutboxFile(file, batch, part, parts) } }
        .sortedWith(compareBy({ it.batch }, { it.part }))

    fun bytes(): Long = files().sumOf { it.file.length() }

    /** Deletes the oldest whole batches while the outbox is over its cap, never the newest; returns their names. */
    fun trim(): List<String> {
        val dropped = ArrayList<String>()
        var files = files()
        while (files.sumOf { it.file.length() } > capBytes) {
            val batches = files.map { it.batch }.distinct()
            if (batches.size <= 1) break
            val oldest = batches.first()
            files.filter { it.batch == oldest }.forEach { runCatching { it.file.delete() } }
            dropped += oldest
            files = files.filter { it.batch != oldest }
        }
        return dropped
    }

    fun delete(file: OutboxFile) {
        runCatching { file.file.delete() }
    }

    /** Deletes every part; returns the batches that were waiting. */
    fun clear(): List<String> {
        val batches = files().map { it.batch }.distinct()
        runCatching { dir.deleteRecursively() }
        return batches
    }

    private fun finish(tmp: File) {
        val target = File(dir, tmp.name.removeSuffix(TMP))
        runCatching { if (!tmp.renameTo(target)) tmp.delete() }
    }

    companion object {
        const val CAP_BYTES = 32L * 1024L * 1024L
        private const val TMP = ".tmp"
        private val NAME = Regex("""(\d{8}T\d{6}Z)-p(\d{1,4})of(\d{1,4})\.txt\.gz""")

        fun parse(name: String): Triple<String, Int, Int>? {
            val match = NAME.matchEntire(name) ?: return null
            val part = match.groupValues[2].toInt()
            val parts = match.groupValues[3].toInt()
            if (part < 1 || part > parts) return null
            return Triple(match.groupValues[1], part, parts)
        }
    }
}

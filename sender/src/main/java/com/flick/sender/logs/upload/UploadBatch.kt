package com.flick.sender.logs.upload

import com.flick.sender.logs.DiskLog
import com.flick.sender.logs.LogBundle
import com.flick.sender.logs.LogMasker
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One section of a device, as its lines are read. [unavailable] says why there are none. */
internal class BatchSection(val name: String, val lines: Sequence<String>, val unavailable: String? = null)

/** One device: [key] names its cursors ("phone" or a tvId) and never appears in the text; [label] does. */
internal class BatchDevice(val key: String, val label: String, val sections: List<BatchSection>)

/** When the token stops working, as GitHub last said. */
internal sealed interface TokenExpiry {
    data object Unknown : TokenExpiry
    data object None : TokenExpiry
    data class At(val epochMs: Long) : TokenExpiry
}

internal class BatchInput(
    val nowMs: Long,
    val name: String,
    val phone: LogBundle.Phone,
    val zone: String,
    val tokenExpiry: TokenExpiry,
    /** `TV n` status texts, in pairing order (as [LogBundle.status] writes them). */
    val tvStatus: List<String>,
    val devices: List<BatchDevice>,
    val cursors: Map<String, Cursor>,
    /** Whole batches deleted unsent (outbox cap, Turn off) since the last batch. */
    val dropped: List<String>,
    val masker: LogMasker,
    /** Outbox parts deleted after too many refusals since the last batch. */
    val droppedParts: List<String> = emptyList(),
)

/** A built batch: its part files (gzip, at most [BatchParts.LIMIT] each) and the cursors it moves to. */
internal class BuiltBatch(
    val name: String,
    val parts: List<ByteArray>,
    val cursors: Map<String, Cursor>,
    val gaps: List<Gap>,
    val lines: Int,
    /** The notes this batch's `gaps:` line carried, cleared from the state when it is committed. */
    val namedDropped: List<String> = emptyList(),
    val namedParts: List<String> = emptyList(),
)

/** Signals that a batch was given up before it was finished; nothing it read is committed. */
internal class BatchAborted : RuntimeException()

/** The batch text (log-upload contract §6.2), masked line by line before it is compressed. */
internal object UploadBatch {

    const val TITLE = "Flick log upload v1"
    const val MASKED = "masked: addresses, names, links, paths, tokens"
    private const val ABORT_CHECK_LINES = 512
    private val NO_GAPS = setOf("system", "exits")

    fun build(input: BatchInput, abort: () -> Boolean = { false }): BuiltBatch {
        val parts = BatchParts()
        val cursors = HashMap(input.cursors)
        val gaps = ArrayList<Gap>()
        var lines = 0
        var read = 0
        for (device in input.devices) {
            parts.device(device.label)
            for (section in device.sections) {
                parts.section(section.name)
                if (section.unavailable != null) {
                    parts.line(input.masker.mask("(unavailable: ${section.unavailable})"))
                    continue
                }
                val key = cursorKey(device.key, section.name)
                val filter = SectionFilter(input.cursors[key], StampKind.of(section.name))
                for (line in section.lines) {
                    if (filter.accept(line)) {
                        parts.line(input.masker.mask(line))
                        lines++
                    }
                    if (++read % ABORT_CHECK_LINES == 0 && abort()) throw BatchAborted()
                }
                if (filter.kept == 0) parts.line("(none)")
                filter.cursor?.let { cursors[key] = it }
                // Rolling windows of their own (logcat's last lines, the last exit records) lose
                // their oldest lines all the time, so a gap there would say nothing.
                if (section.name !in NO_GAPS) {
                    filter.gapFromMs?.let { from -> gaps += Gap(device.label, section.name, from, filter.oldestMs!!) }
                }
            }
        }
        val bodies = parts.finish()
        val files = bodies.mapIndexed { index, body ->
            BatchParts.file(input.masker.mask(header(input, index + 1, bodies.size, gaps)), body)
        }
        return BuiltBatch(input.name, files, cursors, gaps, lines, input.dropped, input.droppedParts)
    }

    fun header(input: BatchInput, part: Int, parts: Int, gaps: List<Gap>): String {
        val out = StringBuilder()
        out.append(TITLE).append('\n')
        out.append("batch: ").append(input.name).append('\n')
        out.append("part: ").append(part).append('/').append(parts).append('\n')
        val phone = input.phone
        out.append("phone: Flick ").append(phone.versionName).append(" (").append(phone.versionCode).append("), Android ")
            .append(phone.androidRelease).append(", ").append(phone.manufacturer).append(' ').append(phone.model).append('\n')
        out.append("zone: ").append(input.zone).append('\n')
        out.append("token_expires: ").append(expiry(input.tokenExpiry)).append('\n')
        input.tvStatus.forEachIndexed { index, status -> out.append("TV ").append(index + 1).append(": ").append(status).append('\n') }
        out.append("gaps: ").append(gapsLine(gaps, input.dropped, input.droppedParts)).append('\n')
        out.append(MASKED).append('\n')
        return out.toString()
    }

    fun gapsLine(gaps: List<Gap>, dropped: List<String>, droppedParts: List<String> = emptyList()): String {
        val items = gaps.map { "${it.device} ${it.section} ${DiskLog.iso(it.fromMs)} to ${DiskLog.iso(it.toMs)}" } +
            dropped.map { "outbox batch $it deleted unsent" } +
            droppedParts.map { "outbox part $it deleted after ${UploadStateStore.MAX_REFUSALS} refusals" }
        return if (items.isEmpty()) "none" else items.joinToString("; ")
    }

    fun expiry(expiry: TokenExpiry): String = when (expiry) {
        TokenExpiry.Unknown -> "unknown"
        TokenExpiry.None -> "none"
        is TokenExpiry.At -> DATE.format(Instant.ofEpochMilli(expiry.epochMs))
    }

    fun cursorKey(device: String, section: String) = "$device/$section"

    /** `<UTC yyyyMMdd'T'HHmmss'Z'>`. */
    fun name(epochMs: Long): String = NAME.format(Instant.ofEpochMilli(epochMs))

    fun nameMs(name: String): Long? = runCatching { Instant.from(NAME.parse(name)).toEpochMilli() }.getOrNull()

    /** `<batch>-p<k>of<n>.txt.gz`. */
    fun fileName(batch: String, part: Int, parts: Int) = "$batch-p${part}of$parts.txt.gz"

    private val NAME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US).withZone(ZoneOffset.UTC)
    private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US).withZone(ZoneOffset.UTC)
}

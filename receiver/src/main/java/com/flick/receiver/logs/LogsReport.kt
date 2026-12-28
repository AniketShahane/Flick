package com.flick.receiver.logs

import com.flick.receiver.util.LogStamp
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * One `== <name>` section of a device report (§3). [unavailable] set means the source could not
 * be read, and says why. [newestFirst] marks a section whose oldest lines are at the bottom,
 * which is where a cut then happens.
 */
data class ReportSection(
    val name: String,
    val lines: List<String>,
    val unavailable: String? = null,
    val newestFirst: Boolean = false,
)

object DeviceReport {
    const val MAX_BYTES = LogsWire.MAX_REPORT_BYTES

    /** Room kept per section for its cut marker, whatever the count. */
    private val MARKER_RESERVE = utf8Bytes(cutMarker(Int.MAX_VALUE)) + 1

    fun cutMarker(count: Int): String = "(… $count older lines cut)"

    /**
     * The report text, at most [maxBytes] of UTF-8. Past that, every section larger than its
     * fair share of the room is cut from its oldest end, with one marker line where the cut is.
     */
    fun assemble(sections: List<ReportSection>, maxBytes: Int = MAX_BYTES): String {
        val bodies = sections.map(::body)
        val headers = sections.map { "== ${it.name}" }
        val headerBytes = headers.sumOf { utf8Bytes(it) + 1L }
        val bodyBytes = bodies.map { lines -> lines.sumOf { utf8Bytes(it) + 1L } }
        if (headerBytes + bodyBytes.sum() <= maxBytes) return render(headers, bodies)

        val room = (maxBytes - headerBytes - MARKER_RESERVE.toLong() * sections.size).coerceAtLeast(0L)
        val allowance = LongArray(sections.size)
        var remaining = room
        val bySize = bodyBytes.indices.sortedBy { bodyBytes[it] }
        bySize.forEachIndexed { rank, index ->
            val share = remaining / (bySize.size - rank)
            allowance[index] = minOf(bodyBytes[index], share)
            remaining -= allowance[index]
        }
        val cut = bodies.mapIndexed { index, lines ->
            if (bodyBytes[index] <= allowance[index]) lines else cut(lines, allowance[index], sections[index].newestFirst)
        }
        return render(headers, cut)
    }

    /**
     * The bytes a section named [name] may take so that, beside [others], the report needs no cut
     * of its own, with room kept for the section's own cut marker.
     */
    fun roomFor(name: String, others: List<ReportSection>, maxBytes: Int = MAX_BYTES): Long {
        val othersBytes = others.sumOf { utf8Bytes("== ${it.name}") + 1L + body(it).sumOf { line -> utf8Bytes(line) + 1L } }
        return (maxBytes - othersBytes - (utf8Bytes("== $name") + 1L) - MARKER_RESERVE).coerceAtLeast(0L)
    }

    private fun body(section: ReportSection): List<String> {
        if (section.unavailable != null) return listOf("(unavailable: ${section.unavailable})")
        val lines = section.lines.flatMap { it.split('\n') }.map { it.trimEnd('\r') }
        return lines.ifEmpty { listOf("(none)") }
    }

    /** Keeps the newest lines that fit [budget] bytes. */
    private fun cut(lines: List<String>, budget: Long, newestFirst: Boolean): List<String> {
        val newestToOldest = if (newestFirst) lines else lines.asReversed()
        val kept = ArrayList<String>()
        var used = 0L
        for (line in newestToOldest) {
            val cost = utf8Bytes(line) + 1L
            if (used + cost > budget) break
            kept += line
            used += cost
        }
        val marker = cutMarker(lines.size - kept.size)
        return if (newestFirst) kept + marker else listOf(marker) + kept.asReversed()
    }

    private fun render(headers: List<String>, bodies: List<List<String>>): String {
        val out = StringBuilder()
        headers.forEachIndexed { index, header ->
            out.append(header).append('\n')
            bodies[index].forEach { out.append(it).append('\n') }
        }
        return out.toString()
    }

    internal fun utf8Bytes(text: String): Int {
        var count = 0
        var index = 0
        while (index < text.length) {
            val c = text[index]
            count += when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                Character.isHighSurrogate(c) && index + 1 < text.length && Character.isLowSurrogate(text[index + 1]) -> {
                    index++
                    4
                }
                else -> 3
            }
            index++
        }
        return count
    }
}

/** One `getHistoricalProcessExitReasons` record, already read off Android's object. */
data class ExitRecord(
    val timestampMs: Long,
    val reason: Int,
    val status: Int,
    val importance: Int,
    val pssKb: Long,
    val rssKb: Long,
    val description: String?,
    val trace: List<String> = emptyList(),
)

object ExitLines {
    const val MAX_RECORDS = 10
    const val MAX_TRACE_LINES = 150
    const val MAX_TRACE_BYTES = 128 * 1024

    /** `ApplicationExitInfo.REASON_ANR`. */
    const val REASON_ANR = 6

    /** `ApplicationExitInfo.REASON_*` by value, without the prefix. */
    private val REASONS = listOf(
        "UNKNOWN", "EXIT_SELF", "SIGNALED", "LOW_MEMORY", "CRASH", "CRASH_NATIVE", "ANR",
        "INITIALIZATION_FAILURE", "PERMISSION_CHANGE", "EXCESSIVE_RESOURCE_USAGE", "USER_REQUESTED",
        "USER_STOPPED", "DEPENDENCY_DIED", "OTHER", "FREEZER", "PACKAGE_STATE_CHANGE", "PACKAGE_UPDATED",
    )

    fun reasonName(reason: Int): String = REASONS.getOrNull(reason) ?: "CODE_$reason"

    /** §3 `exits`: the record's line, then its trace indented by two spaces. */
    fun format(record: ExitRecord): List<String> {
        val description = record.description?.replace(Regex("[\\r\\n]+"), " ")?.trim()?.ifEmpty { null } ?: "none"
        val head = "${LogStamp.utc(record.timestampMs)} reason=${reasonName(record.reason)} status=${record.status} " +
            "importance=${record.importance} pss_kb=${record.pssKb} rss_kb=${record.rssKb} description=$description"
        return listOf(head) + record.trace.map { "  $it" }
    }

    /** The first [MAX_TRACE_LINES] lines of a trace of which at most [MAX_TRACE_BYTES] were read. */
    fun traceLines(bytes: ByteArray): List<String> =
        String(bytes, 0, minOf(bytes.size, MAX_TRACE_BYTES), Charsets.UTF_8)
            .split('\n')
            .map { it.trimEnd('\r') }
            .dropLastWhile { it.isEmpty() }
            .take(MAX_TRACE_LINES)
}

/**
 * Keeps the newest [cap] bytes written to it. When anything older was dropped, [text] starts
 * at the first whole line.
 */
class NewestBytes(private val cap: Int) {
    private val ring = ByteArray(cap)
    private var total = 0L

    val truncated: Boolean get() = total > cap

    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        if (cap == 0) return
        var from = offset
        var count = length
        if (count > cap) {
            from += count - cap
            total += count - cap
            count = cap
        }
        var at = (total % cap).toInt()
        while (count > 0) {
            val run = minOf(count, cap - at)
            System.arraycopy(bytes, from, ring, at, run)
            from += run
            count -= run
            total += run
            at = 0
        }
    }

    fun bytes(): ByteArray {
        if (total <= cap) return ring.copyOf(total.toInt())
        val start = (total % cap).toInt()
        return ring.copyOfRange(start, cap) + ring.copyOfRange(0, start)
    }

    fun text(): String {
        val all = bytes()
        if (!truncated) return String(all, Charsets.UTF_8)
        val newline = all.indexOf('\n'.code.toByte())
        return if (newline < 0) "" else String(all, newline + 1, all.size - newline - 1, Charsets.UTF_8)
    }
}

/** §4 snapshot lines and the small conversions behind them. */
object Snapshot {
    const val UNKNOWN = "unknown"
    private const val MAX_VALUE = 80

    fun lines(pairs: List<Pair<String, String?>>): List<String> = pairs.map { (key, value) -> "$key: ${value(value)}" }

    /** Short printable ASCII, or [UNKNOWN]. */
    fun value(raw: String?): String {
        val trimmed = raw?.trim()
        if (trimmed.isNullOrEmpty()) return UNKNOWN
        return trimmed.take(MAX_VALUE).map { if (it.code in 0x20..0x7e) it else '?' }.joinToString("")
    }

    /** `+hh:mm` / `-hh:mm`, UTC included. */
    fun zone(offsetSeconds: Int): String {
        val sign = if (offsetSeconds < 0) '-' else '+'
        val abs = kotlin.math.abs(offsetSeconds)
        return String.format(Locale.US, "%c%02d:%02d", sign, abs / 3600, (abs / 60) % 60)
    }

    fun wifiBand(frequencyMhz: Int?): String = when {
        frequencyMhz == null || frequencyMhz <= 0 -> "none"
        frequencyMhz >= 5925 -> "6"
        frequencyMhz >= 4900 -> "5"
        else -> "2.4"
    }

    fun display(width: Int, height: Int, refreshHz: Float): String {
        val hz = String.format(Locale.US, "%.2f", refreshHz).trimEnd('0').trimEnd('.')
        return "${width}x$height@$hz"
    }

    /** `Display.HdrCapabilities.HDR_TYPE_*` names, comma-separated; `none` for an empty set. */
    fun hdr(types: IntArray?): String {
        if (types == null) return UNKNOWN
        if (types.isEmpty()) return "none"
        return types.distinct().sorted().joinToString(",") {
            when (it) {
                1 -> "dv"
                2 -> "hdr10"
                3 -> "hlg"
                4 -> "hdr10plus"
                else -> "type$it"
            }
        }
    }
}

/** The gzip of one report and what `logBegin` says about it (§5.3). */
class ReportPayload private constructor(val gzip: ByteArray, val rawSize: Int, val sha256: String) {
    companion object {
        fun of(report: String): ReportPayload {
            val raw = report.toByteArray(Charsets.UTF_8)
            val out = ByteArrayOutputStream(raw.size / 4 + 64)
            GZIPOutputStream(out).use { it.write(raw) }
            val gzip = out.toByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(gzip)
            return ReportPayload(gzip, raw.size, digest.joinToString("") { "%02x".format(it.toInt() and 0xff) })
        }
    }

    /** Both sizes in 1 … 4 MiB. */
    val sendable: Boolean get() = rawSize in 1..LogsWire.MAX_REPORT_BYTES && gzip.size in 1..LogsWire.MAX_REPORT_BYTES
}

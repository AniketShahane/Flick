package com.flick.sender.logs.upload

/** How a section's lines are stamped (log-upload contract §6.1). */
internal enum class StampKind {
    /** `2026-12-28T19:00:00.120Z …`: journal, log, exits. */
    ISO,

    /** `2026-12-28 19:00:00.120 …`, logcat `-v UTC -v year`: system. */
    SYSTEM,

    /** Sent whole every batch: snapshot. */
    WHOLE,
    ;

    companion object {
        fun of(section: String): StampKind = when (section) {
            "snapshot" -> WHOLE
            "system" -> SYSTEM
            else -> ISO
        }
    }
}

/** Reads a line's leading stamp as epoch milliseconds, by hand: a batch parses every line of a week. */
internal object Stamps {

    fun of(line: String, kind: StampKind): Long? = when (kind) {
        StampKind.ISO -> parse(line, 'T', requireZ = true)
        StampKind.SYSTEM -> parse(line, ' ', requireZ = false)
        StampKind.WHOLE -> null
    }

    private fun parse(line: String, separator: Char, requireZ: Boolean): Long? {
        val length = if (requireZ) 24 else 23
        if (line.length < length) return null
        if (line[4] != '-' || line[7] != '-' || line[10] != separator || line[13] != ':' || line[16] != ':' || line[19] != '.') return null
        if (requireZ && line[23] != 'Z') return null
        val year = digits(line, 0, 4)
        val month = digits(line, 5, 2)
        val day = digits(line, 8, 2)
        val hour = digits(line, 11, 2)
        val minute = digits(line, 14, 2)
        val second = digits(line, 17, 2)
        val milli = digits(line, 20, 3)
        if (year < 0 || month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..60 || milli < 0) {
            return null
        }
        val days = daysFromCivil(year, month, day)
        return ((days * 24L + hour) * 60L + minute) * 60_000L + second * 1_000L + milli
    }

    private fun digits(text: String, from: Int, count: Int): Int {
        var value = 0
        for (i in from until from + count) {
            val c = text[i]
            if (c !in '0'..'9') return -1
            value = value * 10 + (c - '0')
        }
        return value
    }

    /** Days since 1970-01-01 of a proleptic Gregorian date (Howard Hinnant's algorithm). */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = (if (month <= 2) year - 1 else year).toLong()
        val era = Math.floorDiv(y, 400L)
        val yoe = y - era * 400L
        val mp = ((month + 9) % 12).toLong()
        val doy = (153L * mp + 2L) / 5L + day - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * 146_097L + doe - 719_468L
    }
}

/** What a device's section has sent so far: lines stamped up to [lastMs], [atLastMs] of those stamped exactly [lastMs]. */
internal data class Cursor(val lastMs: Long, val atLastMs: Int)

/** A section's lines rotated away before they could be sent (§6.1 Gaps). */
internal data class Gap(val device: String, val section: String, val fromMs: Long, val toMs: Long)

/**
 * One section's walk under its cursor (§6.1): keeps lines stamped after it, lines stamped
 * exactly at it past the first [Cursor.atLastMs], and every unstamped line with the stamped
 * line before it. Feed every line in order, then read [cursor] and [gapFromMs].
 */
internal class SectionFilter(private val previous: Cursor?, private val kind: StampKind) {
    private var owner: Boolean = previous == null
    private var seenAtPrevious = 0
    private var maxMs = Long.MIN_VALUE
    private var atMax = 0

    /** The oldest stamp on hand; `exits` lists newest first, so not always the first one read. */
    var oldestMs: Long? = null
        private set

    var kept = 0
        private set

    fun accept(line: String): Boolean {
        if (kind == StampKind.WHOLE) return true.also { kept++ }
        val stamp = Stamps.of(line, kind)
        if (stamp != null) {
            if (oldestMs.let { it == null || stamp < it }) oldestMs = stamp
            if (stamp > maxMs) {
                maxMs = stamp
                atMax = 1
            } else if (stamp == maxMs) {
                atMax++
            }
            owner = when {
                previous == null -> true
                stamp > previous.lastMs -> true
                stamp == previous.lastMs -> seenAtPrevious++ >= previous.atLastMs
                else -> false
            }
        }
        if (owner) kept++
        return owner
    }

    /** The cursor once this batch is delivered; unchanged when nothing newer was on hand. */
    val cursor: Cursor?
        get() {
            if (kind == StampKind.WHOLE) return null
            if (maxMs == Long.MIN_VALUE) return previous
            if (previous == null || maxMs > previous.lastMs) return Cursor(maxMs, atMax)
            if (maxMs == previous.lastMs) return Cursor(maxMs, maxOf(previous.atLastMs, atMax))
            return previous
        }

    /** Where a gap begins, when the oldest line on hand is newer than the cursor. */
    val gapFromMs: Long?
        get() {
            val oldest = oldestMs ?: return null
            val last = previous?.lastMs ?: return null
            return if (oldest > last) last else null
        }
}

package com.flick.sender.logs

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

/** The shared file (contract §7), masked (§8) as the last step. Pure, so every line runs under test. */
internal object LogBundle {

    class Phone(
        val versionName: String,
        val versionCode: Long,
        val androidRelease: String,
        val manufacturer: String,
        val model: String,
    )

    /** What the bundle holds for one paired TV, in pairing-store order. */
    sealed interface Tv {
        /** Fetched just now; [receivedAtMs] is the phone's clock when it arrived. */
        class Live(val logs: FetchedLogs, val receivedAtMs: Long) : Tv

        class Copy(val copy: TvLogCopy) : Tv

        data object NoCopy : Tv

        /** Its `/logs` answered 404; [copy] is what the phone kept from before, if anything. */
        class TooOld(val copy: TvLogCopy?) : Tv
    }

    fun build(
        nowMs: Long,
        zone: ZoneId,
        phone: Phone,
        phoneReport: String,
        tvs: List<Tv>,
        names: Map<String, Int>,
    ): String {
        val out = StringBuilder()
        out.append("Flick logs\n")
        out.append("made: ").append(DiskLog.iso(nowMs)).append(" (phone zone ").append(offset(zone, nowMs)).append(")\n")
        out.append("phone: Flick ").append(phone.versionName).append(" (").append(phone.versionCode).append("), Android ")
            .append(phone.androidRelease).append(", ").append(phone.manufacturer).append(' ').append(phone.model).append('\n')
        tvs.forEachIndexed { index, tv -> out.append("TV ${index + 1}: ").append(status(tv, nowMs)).append('\n') }
        out.append("masked: addresses, names, links, paths\n")
        out.append("\n#### phone\n").append(phoneReport.withNewline())
        tvs.forEachIndexed { index, tv ->
            val report = when (tv) {
                is Tv.Live -> tv.logs.text
                is Tv.Copy -> tv.copy.text
                is Tv.TooOld -> tv.copy?.text
                Tv.NoCopy -> null
            } ?: return@forEachIndexed
            out.append("\n#### TV ${index + 1}\n").append(report.withNewline())
        }
        return LogMasker(names).mask(out.toString())
    }

    fun status(tv: Tv, nowMs: Long): String = when (tv) {
        is Tv.Live -> "live, Flick ${tv.logs.versionName} (${tv.logs.versionCode}), TV clock ${skew(tv.logs.nowMs - tv.receivedAtMs)} vs phone"
        is Tv.Copy -> copyLine(tv.copy.record, nowMs)
        Tv.NoCopy -> "no copy yet"
        is Tv.TooOld -> "Flick too old to send logs" + (tv.copy?.let { ", " + copyLine(it.record, nowMs) } ?: "")
    }

    private fun copyLine(record: TvLogRecord, nowMs: Long): String =
        "copy from ${DiskLog.iso(record.copiedAtMs)} (${age(nowMs - record.copiedAtMs)}), " +
            "Flick ${record.versionName} (${record.versionCode})"

    /** Hours, as the contract writes it; minutes under the first hour, where "0 h" would say nothing. */
    fun age(ms: Long): String {
        val minutes = maxOf(0L, ms) / 60_000L
        return if (minutes < 60L) "$minutes min ago" else "${minutes / 60L} h ago"
    }

    fun skew(ms: Long): String {
        val seconds = (ms / 1000.0).roundToLong()
        return if (seconds < 0) "$seconds s" else "+$seconds s"
    }

    /** `-05:00`, `+00:00`: the offset at [nowMs], always with a sign. */
    fun offset(zone: ZoneId, nowMs: Long): String {
        val total = zone.rules.getOffset(Instant.ofEpochMilli(nowMs)).totalSeconds
        val sign = if (total < 0) '-' else '+'
        val abs = kotlin.math.abs(total)
        return String.format(Locale.US, "%c%02d:%02d", sign, abs / 3600, (abs % 3600) / 60)
    }

    /** `flick-logs-<local yyyyMMdd-HHmm>.txt`. */
    fun fileName(nowMs: Long, zone: ZoneId): String =
        "flick-logs-" + FILE_STAMP.withZone(zone).format(Instant.ofEpochMilli(nowMs)) + ".txt"

    private val FILE_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.US).withZone(ZoneOffset.UTC)

    private fun String.withNewline(): String = if (endsWith('\n')) this else this + "\n"
}

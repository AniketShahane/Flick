package com.flick.receiver.subtitles

import com.flick.receiver.util.IncidentJournal

/**
 * log-upload §3 `subtitle_load` on the TV. A subtitle file the phone serves at `/s/` is
 * `sidecar` here whether it sat beside the film or the phone fetched it from OpenSubtitles: the
 * TV sees the same route either way. `opensubtitles` is this TV's own search and download.
 */
object SubtitleLoad {
    const val SIDECAR = "sidecar"
    const val EMBEDDED = "embedded"
    const val OPENSUBTITLES = "opensubtitles"

    const val OK = "ok"
    const val NONE = "none"
    const val FAIL = "fail"

    fun record(
        source: String,
        step: String,
        format: String,
        result: String,
        cause: String = NONE,
        vararg extra: Pair<String, Any?>,
    ) {
        IncidentJournal.record("subtitle_load", *fields(source, step, format, result, cause, *extra).toTypedArray())
    }

    fun fields(
        source: String,
        step: String,
        format: String,
        result: String,
        cause: String = NONE,
        vararg extra: Pair<String, Any?>,
    ): List<Pair<String, Any?>> =
        listOf("source" to source, "step" to step, "format" to format, "result" to result, "cause" to cause) + extra

    /** An exception's simple name cut to the journal's token length, or [NONE]. */
    fun causeOf(error: Throwable?): String =
        error?.javaClass?.simpleName?.takeIf { it.isNotEmpty() }?.take(MAX_CAUSE) ?: NONE

    private const val MAX_CAUSE = 40

    /** By the label's extension, the only evidence a `/s/` URL leaves. */
    fun formatOfLabel(label: String?): String {
        val name = label?.trimEnd().orEmpty()
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return "unknown"
        return when (name.substring(dot + 1).lowercase()) {
            "srt" -> "srt"
            "vtt", "webvtt" -> "vtt"
            "ass" -> "ass"
            "ssa" -> "ssa"
            "ttml", "dfxp", "xml" -> "ttml"
            else -> "unknown"
        }
    }

    /** By a text track's sample MIME type. */
    fun formatOfMime(mimeType: String?): String = when (mimeType?.lowercase()) {
        "application/x-subrip" -> "srt"
        "text/vtt", "application/x-mp4-vtt" -> "vtt"
        "text/x-ssa" -> "ass"
        "application/ttml+xml" -> "ttml"
        else -> "unknown"
    }
}

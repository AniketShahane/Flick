package com.flick.sender.net

import android.net.Uri
import androidx.annotation.VisibleForTesting
import com.flick.sender.media.SubtitleFiles
import com.flick.sender.util.IncidentJournal

/**
 * `subtitle_load` (log-upload contract §3), phone side: an OpenSubtitles search or download, a
 * file picked on the phone, and a subtitle sent to the TV with its film. Never a title, a
 * query, a file name or a path: the format comes from the extension and nothing else.
 */
object SubtitleLoads {

    const val EVENT = "subtitle_load"

    const val SIDECAR = "sidecar"
    const val OPENSUBTITLES = "opensubtitles"
    const val REMEMBERED = "remembered"

    const val SEARCH = "search"
    const val DOWNLOAD = "download"
    const val PICK = "pick"
    const val SEND = "send"

    const val OK = "ok"
    const val NONE = "none"
    const val FAIL = "fail"

    /** A send armed while the control link is being put back; the reattach delivers it. */
    const val OWED = "owed"

    const val UNKNOWN = "unknown"

    const val VIA_PHONE = "phone"
    const val VIA_TV = "tv"

    private val FORMATS = setOf("srt", "vtt", "ass", "ssa", "ttml")

    @VisibleForTesting
    @Volatile
    var sink: (String, Array<out Pair<String, Any?>>) -> Unit = { event, fields -> IncidentJournal.record(event, *fields) }

    fun record(
        source: String,
        step: String,
        format: String,
        result: String,
        cause: String = NONE,
        vararg extra: Pair<String, Any?>,
    ) {
        val fields = arrayOf<Pair<String, Any?>>(
            "source" to source,
            "step" to step,
            "format" to format,
            "result" to result,
            "cause" to cause,
        ) + extra
        runCatching { sink(EVENT, fields) }
    }

    /** Spelled out: R8 renames these classes in release builds, so a class name is no token. */
    fun causeOf(outcome: SubtitleSearchOutcome): String = when (outcome) {
        is SubtitleSearchOutcome.Found -> NONE
        SubtitleSearchOutcome.NoKey -> "no_key"
        SubtitleSearchOutcome.Offline -> "offline"
        SubtitleSearchOutcome.BadKey -> "bad_key"
        SubtitleSearchOutcome.RateLimited -> "rate_limited"
        SubtitleSearchOutcome.Unavailable -> "unavailable"
    }

    fun causeOf(outcome: SubtitleFetchOutcome): String = when (outcome) {
        is SubtitleFetchOutcome.Ready -> NONE
        SubtitleFetchOutcome.NoKey -> "no_key"
        SubtitleFetchOutcome.Offline -> "offline"
        SubtitleFetchOutcome.BadKey -> "bad_key"
        SubtitleFetchOutcome.RateLimited -> "rate_limited"
        SubtitleFetchOutcome.QuotaSpent -> "quota_spent"
        SubtitleFetchOutcome.LinkRejected -> "link_rejected"
        SubtitleFetchOutcome.TooLarge -> "too_large"
        SubtitleFetchOutcome.NotSaved -> "not_saved"
        SubtitleFetchOutcome.Unreadable -> "unreadable"
        SubtitleFetchOutcome.Unavailable -> "unavailable"
    }

    /**
     * The `result` and `cause` of a `send`. [carried] is whether the load holds a subtitle URL,
     * [served] whether this phone's server published one at all, so a URL dropped for not
     * sharing the film's origin is told apart from one that never existed.
     */
    fun sendOutcome(carried: Boolean, served: Boolean, owed: Boolean, notConnected: Boolean): Pair<String, String> = when {
        !carried -> FAIL to if (served) "origin" else "not_served"
        owed -> OWED to NONE
        notConnected -> FAIL to "not_connected"
        else -> OK to NONE
    }

    /** One of the contract's format tokens for [nameOrExtension], else [UNKNOWN]. */
    fun formatOf(nameOrExtension: String?): String {
        val raw = nameOrExtension?.trim()?.lowercase() ?: return UNKNOWN
        val extension = if (raw in FORMATS) raw else SubtitleFiles.extensionOf(raw)
        return extension?.takeIf { it in FORMATS } ?: UNKNOWN
    }

    /** A language code as a journal token: `pt-br` becomes `pt_br`; anything else is [UNKNOWN]. */
    fun languageToken(code: String?): String {
        val token = code?.trim()?.lowercase()?.replace('-', '_') ?: return UNKNOWN
        return token.takeIf { LANGUAGE.matches(it) } ?: UNKNOWN
    }

    /**
     * Where a selected subtitle came from, by its Uri alone: OpenSubtitles downloads are
     * files in this app's cache, a pick is a content Uri, and anything else is the copy the
     * subtitle memory keeps.
     */
    fun sourceOf(uri: Uri, cacheDirPath: String?): String = when {
        uri.scheme == "content" -> SIDECAR
        uri.scheme == "file" && cacheDirPath != null && uri.path?.startsWith(cacheDirPath) == true -> OPENSUBTITLES
        else -> REMEMBERED
    }

    private val LANGUAGE = Regex("[a-z]{2,3}(_[a-z0-9]{2,4})?")
}

package com.flick.receiver.util

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext

/**
 * log-upload §3 `ui_error`: every error or failure this TV shows, by the string resource's entry
 * name and never its text, so a week of logs says what the person was told and how often.
 */
object UiError {
    const val NONE = "none"

    /** For a message shown outside composition (a toast, a notification). */
    fun shown(context: Context, where: String, @StringRes what: Int, cause: String = NONE) {
        runCatching { record(where, entryName(context.resources, what), cause) }
    }

    fun shown(context: Context, where: String, @StringRes what: Int, cause: Throwable?) =
        shown(context, where, what, causeOf(cause))

    /** Sees every line [record] writes; for tests that count appearances. */
    @VisibleForTesting
    @Volatile
    internal var observer: ((List<Pair<String, Any?>>) -> Unit)? = null

    internal fun record(where: String, what: String, cause: String) {
        val fields = fields(where, what, cause)
        observer?.invoke(fields)
        IncidentJournal.record("ui_error", *fields.toTypedArray())
    }

    internal fun fields(where: String, what: String, cause: String): List<Pair<String, Any?>> =
        listOf("where" to where, "what" to what, "cause" to cause.ifEmpty { NONE })

    /** An exception's simple name, cut to fit the journal's token, or [NONE]. */
    fun causeOf(error: Throwable?): String =
        error?.javaClass?.simpleName?.takeIf { it.isNotEmpty() }?.take(CrashText.MAX_TYPE_CHARS) ?: NONE

    private fun entryName(resources: Resources, @StringRes id: Int): String =
        runCatching { resources.getResourceEntryName(id) }.getOrDefault("unknown")
}

/**
 * Records [what] once each time it appears: a recomposition is not a new appearance, but [what],
 * [cause] or [key] changing while shown is, as is leaving and coming back.
 */
@Composable
fun LogUiError(where: String, @StringRes what: Int, cause: String = UiError.NONE, key: Any? = null) {
    val context = LocalContext.current
    LaunchedEffect(where, what, cause, key) { UiError.shown(context, where, what, cause) }
}

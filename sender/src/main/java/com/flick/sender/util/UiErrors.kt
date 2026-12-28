package com.flick.sender.util

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext

/**
 * `ui_error` (log-upload contract §3): one journal line for every error or failure the person
 * is shown. The line names the string resource's entry name and never its text, which can
 * carry a TV's name, and the cause is a class name or a token, never a message.
 */
object UiErrors {

    const val EVENT = "ui_error"
    const val NONE = "none"

    /** Where lines go; replaced only by tests. */
    @VisibleForTesting
    @Volatile
    var sink: (String, Array<out Pair<String, Any?>>) -> Unit = { event, fields -> IncidentJournal.record(event, *fields) }

    fun shown(context: Context, where: String, @StringRes what: Int, cause: Any? = null) {
        shown(context.resources, where, what, cause)
    }

    fun shown(resources: Resources, where: String, @StringRes what: Int, cause: Any? = null) {
        val name = runCatching { resources.getResourceEntryName(what) }.getOrNull() ?: IncidentLine.INVALID
        val causeToken = causeToken(cause)
        runCatching { sink(EVENT, arrayOf("where" to where, "what" to name, "cause" to causeToken)) }
        FlickLog.i("ui", "error shown where=$where what=$name cause=$causeToken")
    }

    /** A Throwable's simple class name, an enum's name, a token as given, or [NONE]. */
    fun causeToken(cause: Any?): String = when (cause) {
        null -> NONE
        is Throwable -> cause.javaClass.simpleName.ifEmpty { "Throwable" }
        is Enum<*> -> cause.name
        is String -> cause.ifEmpty { NONE }
        else -> cause.javaClass.simpleName.ifEmpty { NONE }
    }
}

/**
 * Records [what] once each time it appears: a null [what] is nothing on screen, and a change
 * of [what] or [key] is a new appearance. Recomposition alone never records.
 */
@Composable
fun ReportUiError(where: String, @StringRes what: Int?, cause: Any? = null, key: Any? = null) {
    if (what == null) return
    val context = LocalContext.current
    LaunchedEffect(where, what, key) { UiErrors.shown(context, where, what, cause) }
}

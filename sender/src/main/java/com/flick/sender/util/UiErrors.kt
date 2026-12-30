package com.flick.sender.util

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.first

/**
 * `ui_error` (log-upload contract §3): one journal line for every error or failure the person
 * is shown. The line names the string resource's entry name and never its text, which can
 * carry a TV's name, and the cause is a class name or a token, never a message.
 */
object UiErrors {

    const val EVENT = "ui_error"
    const val NONE = "none"
    const val OTHER = "other"

    /** Where lines go; replaced only by tests. */
    @VisibleForTesting
    @Volatile
    var sink: (String, Array<out Pair<String, Any?>>) -> Unit = { event, fields -> IncidentJournal.record(event, *fields) }

    private val shownInProcess = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * [shown], but only the first time this process shows [what] at [where] for [cause]:
     * for standing advisories that are drawn again every time their screen is opened.
     */
    fun shownOnce(context: Context, where: String, @StringRes what: Int, cause: Any? = null) {
        if (!shownInProcess.add("$where/$what/${causeToken(cause)}")) return
        shown(context, where, what, cause)
    }

    @VisibleForTesting
    fun forgetShownOnce() = shownInProcess.clear()

    fun shown(context: Context, where: String, @StringRes what: Int, cause: Any? = null) {
        shown(context.resources, where, what, cause)
    }

    fun shown(resources: Resources, where: String, @StringRes what: Int, cause: Any? = null) {
        val name = runCatching { resources.getResourceEntryName(what) }.getOrNull() ?: IncidentLine.INVALID
        val causeToken = causeToken(cause)
        runCatching { sink(EVENT, arrayOf("where" to where, "what" to name, "cause" to causeToken)) }
        FlickLog.i("ui", "error shown where=$where what=$name cause=$causeToken")
    }

    /**
     * A Throwable's simple class name, an enum's name, a token as given, or [NONE]. Any other
     * object is [OTHER]: R8 keeps the names of exceptions and enum constants, not of classes.
     */
    fun causeToken(cause: Any?): String = when (cause) {
        null -> NONE
        is Throwable -> cause.javaClass.simpleName.ifEmpty { "Throwable" }
        is Enum<*> -> cause.name
        is String -> cause.ifEmpty { NONE }
        else -> OTHER
    }
}

/**
 * Records [what] once each time it appears: a null [what] is nothing on screen, and a change
 * of [what] or [key] is a new appearance. Recomposition alone never records. [oncePerProcess]
 * records each [what] and [cause] only the first time this process shows it. Never call this
 * from a lazy row, which leaves composition when it scrolls away. Composition keeps running
 * while the Activity is stopped, so a message that appears off screen is recorded only once
 * the screen is back and it is still there.
 */
@Composable
fun ReportUiError(
    where: String,
    @StringRes what: Int?,
    cause: Any? = null,
    key: Any? = null,
    oncePerProcess: Boolean = false,
) {
    if (what == null) return
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(where, what, key, lifecycle) {
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
        if (oncePerProcess) UiErrors.shownOnce(context, where, what, cause) else UiErrors.shown(context, where, what, cause)
    }
}

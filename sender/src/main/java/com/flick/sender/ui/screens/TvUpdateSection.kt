package com.flick.sender.ui.screens

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.flick.sender.R
import com.flick.sender.update.TvUpdatePhase
import com.flick.sender.update.TvUpdateProblem
import com.flick.sender.update.TvUpdateState
import com.flick.sender.update.UpdateRefusal
import com.flick.sender.util.ReportUiError

/**
 * The TV's row in Settings > Updates. Not drawn at all by a build that carries no TV build.
 * [onOpenSetup] is null where this phone cannot set up a TV, and a TV too old for `/update`
 * is then sent to a computer.
 */
@Composable
internal fun TvUpdateSection(
    state: TvUpdateState,
    onUpdate: () -> Unit,
    onCancel: () -> Unit,
    onOpenSetup: (() -> Unit)? = null,
) {
    if (state.carried == null) return
    val phase = state.phase
    val status = tvUpdateStatus(state, setupAvailable = onOpenSetup != null)?.text()
    ReportUiError(
        where = "tv_update",
        what = tvUpdateErrorMessage(phase, setupAvailable = onOpenSetup != null),
        cause = (phase as? TvUpdatePhase.Failed)?.problem ?: (phase as? TvUpdatePhase.Refused)?.reason,
    )
    val actions = buildList {
        if (state.canUpdate) add(UpdateAction(stringResource(R.string.tv_update_action), onUpdate))
        if (phase == TvUpdatePhase.TvTooOld && onOpenSetup != null) {
            add(UpdateAction(stringResource(R.string.tv_update_open_setup), onOpenSetup))
        }
        if (phase is TvUpdatePhase.Sending || phase == TvUpdatePhase.Offering) {
            add(UpdateAction(stringResource(R.string.tv_update_cancel), onCancel, filled = false))
        }
    }
    UpdateRow(
        title = stringResource(R.string.update_row_tv),
        status = status,
        progress = (phase as? TvUpdatePhase.Sending)?.let(::sendingFraction),
        actions = actions,
        builds = tvBuildsLine(state)?.text(),
    )
}

/**
 * Both builds, under a status that names neither and leaves the update stuck or waiting. Not
 * under a passing phase, where a line that comes and goes would only make the row jump.
 */
internal fun tvBuildsLine(state: TvUpdateState): StatusLine? {
    val carried = state.carried ?: return null
    val phase = state.phase
    val stuck = when (phase) {
        TvUpdatePhase.Available -> state.castBlocked
        TvUpdatePhase.TvTooOld, TvUpdatePhase.ConfirmOnTv, is TvUpdatePhase.ReopenOnTv,
        is TvUpdatePhase.Refused, is TvUpdatePhase.Failed -> true
        else -> false
    }
    if (!stuck) return null
    val tvBuild = state.tv?.versionCode
    return if (tvBuild != null) {
        StatusLine(R.string.update_builds_tv, listOf(tvBuild, carried.versionCode))
    } else {
        StatusLine(R.string.update_builds_carried, listOf(carried.versionCode))
    }
}

internal fun sendingFraction(phase: TvUpdatePhase.Sending): Float =
    if (phase.total > 0L) (phase.sent.toDouble() / phase.total).toFloat().coerceIn(0f, 1f) else 0f

/**
 * The TV row's one line, or null where there is no row or its phase says nothing. Build numbers
 * stand in for the generic line wherever the TV's own build is known.
 */
internal fun tvUpdateStatus(state: TvUpdateState, setupAvailable: Boolean): StatusLine? {
    val carried = state.carried ?: return null
    val phase = state.phase
    val tvBuild = state.tv?.versionCode
    return when {
        phase is TvUpdatePhase.Sending ->
            StatusLine(R.string.tv_update_sending, listOf((sendingFraction(phase) * 100f).toInt()))
        phase is TvUpdatePhase.Done -> StatusLine(R.string.tv_update_done, listOf(phase.build.versionCode))
        phase == TvUpdatePhase.UpToDate && tvBuild != null -> StatusLine(R.string.update_up_to_date_build, listOf(tvBuild))
        phase == TvUpdatePhase.Available && !state.castBlocked && tvBuild != null ->
            StatusLine(R.string.tv_update_ready_builds, listOf(carried.versionCode, tvBuild))
        else -> tvUpdateMessage(phase, state.castBlocked, setupAvailable)?.let { StatusLine(it) }
    }
}

/** The fixed line for each phase; null where the phase says nothing beyond the build numbers. */
@StringRes
internal fun tvUpdateMessage(phase: TvUpdatePhase, castBlocked: Boolean, setupAvailable: Boolean = false): Int? = when (phase) {
    TvUpdatePhase.Hidden -> null
    TvUpdatePhase.NotConnected -> R.string.tv_update_not_connected
    TvUpdatePhase.Checking -> R.string.tv_update_checking
    TvUpdatePhase.UpToDate -> R.string.tv_update_up_to_date
    TvUpdatePhase.Available -> if (castBlocked) R.string.tv_update_cast_blocked else R.string.tv_update_available
    TvUpdatePhase.TvTooOld -> if (setupAvailable) R.string.tv_update_too_old_setup else R.string.tv_update_too_old
    TvUpdatePhase.Offering -> R.string.tv_update_offering
    is TvUpdatePhase.Sending -> null
    TvUpdatePhase.Installing -> R.string.tv_update_installing
    TvUpdatePhase.ConfirmOnTv -> R.string.tv_update_confirm
    is TvUpdatePhase.Restarting -> R.string.tv_update_restarting
    is TvUpdatePhase.ReopenOnTv -> R.string.tv_update_reopen
    is TvUpdatePhase.Done -> R.string.tv_update_done
    is TvUpdatePhase.Refused -> refusalMessage(phase.reason)
    is TvUpdatePhase.Failed -> problemMessage(phase.problem)
}

/** The message for [phase] when it is a refusal or failure the person is shown, else null. */
@StringRes
internal fun tvUpdateErrorMessage(phase: TvUpdatePhase, setupAvailable: Boolean): Int? = when (phase) {
    TvUpdatePhase.TvTooOld, is TvUpdatePhase.Refused, is TvUpdatePhase.Failed ->
        tvUpdateMessage(phase, castBlocked = false, setupAvailable = setupAvailable)
    else -> null
}

@StringRes
internal fun refusalMessage(reason: UpdateRefusal): Int = when (reason) {
    UpdateRefusal.BUSY -> R.string.tv_update_refused_busy
    UpdateRefusal.NOT_NEWER -> R.string.tv_update_refused_not_newer
    UpdateRefusal.INSTALL_BLOCKED -> R.string.tv_update_refused_install_blocked
    UpdateRefusal.TOO_LARGE -> R.string.tv_update_refused_too_large
    UpdateRefusal.STORAGE -> R.string.tv_update_storage
    UpdateRefusal.NOT_OPEN -> R.string.tv_update_refused_not_open
}

@StringRes
internal fun problemMessage(problem: TvUpdateProblem): Int = when (problem) {
    TvUpdateProblem.HASH -> R.string.tv_update_failed_hash
    TvUpdateProblem.PARSE -> R.string.tv_update_failed_parse
    TvUpdateProblem.PACKAGE -> R.string.tv_update_failed_package
    TvUpdateProblem.SIGNATURE -> R.string.tv_update_failed_signature
    TvUpdateProblem.VERSION -> R.string.tv_update_failed_version
    TvUpdateProblem.STORAGE -> R.string.tv_update_storage
    TvUpdateProblem.TIMEOUT -> R.string.tv_update_failed_timeout
    TvUpdateProblem.CANCELLED -> R.string.tv_update_failed_cancelled
    TvUpdateProblem.INSTALL -> R.string.tv_update_failed_install
    TvUpdateProblem.DENIED -> R.string.tv_update_failed_denied
    TvUpdateProblem.LOST -> R.string.tv_update_failed_lost
    TvUpdateProblem.ASSET -> R.string.tv_update_failed_asset
    TvUpdateProblem.NOT_INSTALLED -> R.string.tv_update_failed_not_installed
    TvUpdateProblem.UNFINISHED -> R.string.tv_update_failed_unfinished
}

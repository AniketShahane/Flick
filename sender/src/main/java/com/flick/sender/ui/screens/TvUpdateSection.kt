package com.flick.sender.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.flick.sender.R
import com.flick.sender.ui.theme.FlickText
import com.flick.sender.ui.theme.LocalFlickColors
import com.flick.sender.ui.theme.PillMorphShape
import com.flick.sender.ui.theme.PressedPillShape
import com.flick.sender.update.TvUpdatePhase
import com.flick.sender.update.TvUpdateProblem
import com.flick.sender.update.TvUpdateState
import com.flick.sender.update.UpdateRefusal

/**
 * Flick on your TV. Not drawn at all by a build that carries no TV build. [onOpenSetup] is
 * null where this phone cannot set up a TV, and a TV too old for `/update` is then sent to a computer.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TvUpdateSection(
    state: TvUpdateState,
    onUpdate: () -> Unit,
    onCancel: () -> Unit,
    onOpenSetup: (() -> Unit)? = null,
) {
    val carried = state.carried ?: return
    val colors = LocalFlickColors.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.tv_update_title),
                style = FlickText.titleMedium.copy(color = colors.onSurface),
            )
            Text(
                text = stringResource(R.string.tv_update_summary),
                style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = state.tv?.let { stringResource(R.string.tv_update_tv_build, it.versionCode) }
                    ?: stringResource(R.string.tv_update_tv_unknown),
                style = FlickText.bodyMedium.copy(color = colors.onSurface),
            )
            Text(
                text = stringResource(R.string.tv_update_carried_build, carried.versionCode),
                style = FlickText.bodyMedium.copy(color = colors.onSurface),
            )
        }
        val phase = state.phase
        if (phase is TvUpdatePhase.Sending) {
            val fraction = if (phase.total > 0L) (phase.sent.toDouble() / phase.total).toFloat().coerceIn(0f, 1f) else 0f
            LinearWavyProgressIndicator(
                progress = { fraction },
                color = colors.primary,
                trackColor = colors.outlineSoft,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(R.string.tv_update_sending, (fraction * 100f).toInt()),
                style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            )
        } else {
            val message = when (phase) {
                is TvUpdatePhase.Done -> stringResource(R.string.tv_update_done, phase.build.versionCode)
                else -> tvUpdateMessage(phase, state.castBlocked, setupAvailable = onOpenSetup != null)?.let { stringResource(it) }
            }
            message?.let {
                Text(text = it, style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.canUpdate) {
                FilledTonalButton(
                    onClick = onUpdate,
                    shapes = ButtonDefaults.shapes(shape = PillMorphShape, pressedShape = PressedPillShape),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.primaryContainer,
                        contentColor = colors.onPrimaryContainer,
                    ),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(text = stringResource(R.string.tv_update_action), style = FlickText.labelMedium)
                }
            }
            if (phase == TvUpdatePhase.TvTooOld && onOpenSetup != null) {
                FilledTonalButton(
                    onClick = onOpenSetup,
                    shapes = ButtonDefaults.shapes(shape = PillMorphShape, pressedShape = PressedPillShape),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.primaryContainer,
                        contentColor = colors.onPrimaryContainer,
                    ),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(text = stringResource(R.string.tv_update_open_setup), style = FlickText.labelMedium)
                }
            }
            if (phase is TvUpdatePhase.Sending || phase == TvUpdatePhase.Offering) {
                TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(
                        text = stringResource(R.string.tv_update_cancel),
                        style = FlickText.labelMedium.copy(color = colors.primary),
                    )
                }
            }
        }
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

package com.flick.receiver.ui.screens

import com.flick.receiver.util.LogUiError
import com.flick.receiver.util.UiError
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.flick.receiver.R
import com.flick.receiver.ui.components.FocusBeaconHost
import com.flick.receiver.ui.components.GlassPanel
import com.flick.receiver.ui.components.GlassPanelTone
import com.flick.receiver.ui.components.landTvFocus
import com.flick.receiver.ui.library.PrimaryAction
import com.flick.receiver.ui.library.SecondaryAction
import com.flick.receiver.ui.theme.FlickColor
import com.flick.receiver.ui.theme.FlickShape
import com.flick.receiver.ui.theme.FlickSpace
import com.flick.receiver.ui.theme.FlickType
import com.flick.receiver.ui.theme.LocalHouseLit
import com.flick.receiver.ui.theme.tvOverscanSafeArea
import com.flick.receiver.update.UpdateFailure
import com.flick.receiver.update.UpdateUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private const val FAILURE_SHOWN_MS = 5_000L

/**
 * An update from the paired phone, drawn in a corner of [modifier]'s bounds over whatever
 * standby surface is up. Only the install-blocked card takes focus.
 *
 * [onOpenInstallSettings] returns false when the TV has no "Install unknown apps" screen
 * to open, and the card then spells out where the setting lives.
 */
@Composable
fun UpdateOverlay(
    ui: StateFlow<UpdateUi>,
    onOpenInstallSettings: () -> Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by ui.collectAsState()
    UpdateOverlay(state, onOpenInstallSettings, onDismiss, modifier)
}

@Composable
fun UpdateOverlay(
    state: UpdateUi,
    onOpenInstallSettings: () -> Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state == UpdateUi.Idle) return
    CompositionLocalProvider(LocalHouseLit provides false) {
        Box(modifier.tvOverscanSafeArea()) {
            when (state) {
                is UpdateUi.Receiving -> ProgressCard(
                    detail = progressText(state.received, state.size),
                    fraction = if (state.size > 0) (state.received.toFloat() / state.size).coerceIn(0f, 1f) else 0f,
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
                UpdateUi.Installing -> ProgressCard(
                    detail = stringResource(R.string.update_installing),
                    fraction = 1f,
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
                is UpdateUi.Failed -> {
                    LaunchedEffect(state) {
                        delay(FAILURE_SHOWN_MS)
                        onDismiss()
                    }
                    FailureCard(state.reason, Modifier.align(Alignment.BottomEnd))
                }
                UpdateUi.InstallBlocked -> BlockedCard(
                    onOpenInstallSettings = onOpenInstallSettings,
                    onDismiss = onDismiss,
                    modifier = Modifier.align(Alignment.Center),
                )
                UpdateUi.Idle -> Unit
            }
        }
    }
}

@Composable
private fun progressText(received: Long, size: Long): String {
    val context = LocalContext.current
    return stringResource(
        R.string.update_progress,
        Formatter.formatShortFileSize(context, received),
        Formatter.formatShortFileSize(context, size),
    )
}

@Composable
private fun ProgressCard(detail: String, fraction: Float, modifier: Modifier = Modifier) {
    GlassPanel(
        modifier = modifier
            .padding(bottom = FlickSpace.Sm)
            .width(360.dp),
        shape = FlickShape.Lg,
        tone = GlassPanelTone.Panel,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(R.string.update_title),
            style = FlickType.display(sizeSp = 20, weight = FontWeight.Bold),
            color = FlickColor.OnSurface,
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(FlickShape.Pill)
                .background(FlickColor.TrackBase),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(fraction)
                    .height(4.dp)
                    .clip(FlickShape.Pill)
                    .background(FlickColor.Spark),
            )
        }
        Text(
            text = detail,
            style = FlickType.body(sizeSp = 14, weight = FontWeight.Medium),
            color = FlickColor.OnSurfaceDim,
        )
    }
}

@Composable
private fun FailureCard(reason: UpdateFailure?, modifier: Modifier = Modifier) {
    LogUiError(where = "update", what = failureText(reason), cause = reason?.name ?: UiError.NONE)
    GlassPanel(
        modifier = modifier
            .padding(bottom = FlickSpace.Sm)
            .width(360.dp),
        shape = FlickShape.Lg,
        tone = GlassPanelTone.Panel,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.update_failed_title),
            style = FlickType.display(sizeSp = 20, weight = FontWeight.Bold),
            color = FlickColor.OnSurface,
        )
        Text(
            text = stringResource(failureText(reason)),
            style = FlickType.body(sizeSp = 14, weight = FontWeight.Medium),
            color = FlickColor.Caution,
        )
    }
}

private fun failureText(reason: UpdateFailure?): Int = when (reason) {
    UpdateFailure.HASH, UpdateFailure.PARSE, UpdateFailure.PACKAGE,
    UpdateFailure.SIGNATURE, UpdateFailure.VERSION,
    -> R.string.update_failed_check
    UpdateFailure.STORAGE -> R.string.update_failed_storage
    UpdateFailure.TIMEOUT -> R.string.update_failed_timeout
    UpdateFailure.CANCELLED -> R.string.update_failed_cancelled
    UpdateFailure.INSTALL -> R.string.update_failed_install
    null -> R.string.update_failed_stopped
}

@Composable
private fun BlockedCard(
    onOpenInstallSettings: () -> Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val openFocus = remember { FocusRequester() }
    var unresolved by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { landTvFocus(openFocus, openFocus) { false } }
    LogUiError(where = "update", what = R.string.update_blocked_title)
    if (unresolved) LogUiError(where = "update", what = R.string.update_settings_fallback)
    BackHandler(onBack = onDismiss)
    GlassPanel(
        modifier = modifier.width(520.dp),
        shape = FlickShape.Lg,
        tone = GlassPanelTone.Panel,
        contentPadding = PaddingValues(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.update_blocked_title),
                style = FlickType.display(sizeSp = 22, weight = FontWeight.Bold),
                color = FlickColor.OnSurface,
            )
            Text(
                text = stringResource(R.string.update_blocked_body),
                style = FlickType.body(sizeSp = 15, weight = FontWeight.Medium),
                color = FlickColor.OnSurfaceDim,
            )
            if (unresolved) {
                Text(
                    text = stringResource(R.string.update_settings_fallback),
                    style = FlickType.body(sizeSp = 15, weight = FontWeight.SemiBold),
                    color = FlickColor.Caution,
                )
            }
        }
        FocusBeaconHost {
            Row(horizontalArrangement = Arrangement.spacedBy(FlickSpace.Sm)) {
                PrimaryAction(
                    text = stringResource(R.string.update_blocked_open),
                    onClick = {
                        if (onOpenInstallSettings()) onDismiss() else unresolved = true
                    },
                    focusRequester = openFocus,
                    icon = null,
                )
                SecondaryAction(
                    text = stringResource(R.string.update_blocked_not_now),
                    onClick = onDismiss,
                )
            }
        }
    }
}

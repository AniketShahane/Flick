package com.flick.sender.ui.screens

import android.content.ActivityNotFoundException
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flick.sender.R
import com.flick.sender.logs.CopyAge
import com.flick.sender.logs.TvLogsState
import com.flick.sender.logs.TvLogsStatus
import com.flick.sender.net.FlickController
import com.flick.sender.ui.theme.FlickCorners
import com.flick.sender.ui.theme.FlickText
import com.flick.sender.ui.theme.LocalFlickColors
import com.flick.sender.ui.theme.PillShape
import com.flick.sender.ui.theme.flickRipple
import com.flick.sender.ui.theme.pressScale
import kotlinx.coroutines.delay

/**
 * Shares this phone's and the paired TVs' logs as one masked file (logs contract §9). Each
 * TV is shown by its own name here; the shared file numbers them instead.
 */
@Composable
fun DiagnosticsSheet(
    controller: FlickController,
    visible: Boolean,
    onLeaving: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val logs = controller.tvLogs
    val state by logs.state.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(logs) {
        logs.sheetOpened()
        while (true) {
            now = System.currentTimeMillis()
            delay(AGE_TICK_MS)
        }
    }
    LaunchedEffect(logs) {
        logs.shares.collect { intent ->
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                // No app can take a text file; the button simply comes back.
            }
        }
    }

    BottomSheet(onDismiss = onDismiss, visible = visible, onLeaving = onLeaving) {
        SheetGrabber()
        Spacer(Modifier.height(4.dp))
        DiagnosticsBody(state, now, onShare = logs::share)
    }
}

/** The sheet's content without its controller, so it can be drawn from any state. */
@Composable
internal fun DiagnosticsBody(state: TvLogsState, now: Long, onShare: () -> Unit) {
    val colors = LocalFlickColors.current
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.diagnostics_title), style = FlickText.headlineMedium.copy(color = colors.onSurface))
        Text(
            stringResource(R.string.diagnostics_sub),
            style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            modifier = Modifier.padding(top = 5.dp, bottom = 16.dp),
        )

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(FlickCorners.statCard))
                .background(colors.fillCard)
                .padding(horizontal = 14.dp, vertical = 4.dp),
        ) {
            DeviceRow(stringResource(R.string.diagnostics_this_phone), stringResource(R.string.diagnostics_phone_ready))
            state.tvs.forEach { row ->
                HorizontalDivider(color = colors.outlineSoft)
                DeviceRow(row.name, statusText(row.status, now))
            }
        }

        Spacer(Modifier.height(16.dp))
        ShareButton(collecting = state.collecting, onClick = onShare)
    }
}

@Composable
private fun DeviceRow(name: String, status: String) {
    val colors = LocalFlickColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            name,
            style = FlickText.titleSmall.copy(color = colors.onSurface),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // Measured before the weighted name, so a short status leaves the name its room.
        Text(
            status,
            style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            textAlign = TextAlign.End,
            modifier = Modifier.widthIn(max = StatusMaxWidth),
        )
    }
}

@Composable
private fun statusText(status: TvLogsStatus, now: Long): String = when (status) {
    TvLogsStatus.Connected -> stringResource(R.string.diagnostics_tv_connected)
    TvLogsStatus.NoCopy -> stringResource(R.string.diagnostics_tv_no_copy)
    TvLogsStatus.TooOld -> stringResource(R.string.diagnostics_tv_too_old)
    is TvLogsStatus.Copied -> when (val age = CopyAge.of(now - status.copiedAtMs)) {
        CopyAge.JustNow -> stringResource(R.string.diagnostics_tv_copied_now)
        is CopyAge.Minutes -> pluralStringResource(R.plurals.diagnostics_tv_copied_minutes, age.n, age.n)
        is CopyAge.Hours -> pluralStringResource(R.plurals.diagnostics_tv_copied_hours, age.n, age.n)
        is CopyAge.Days -> pluralStringResource(R.plurals.diagnostics_tv_copied_days, age.n, age.n)
    }
}

/** The one action. While collecting it says so and takes no second press. */
@Composable
private fun ShareButton(collecting: Boolean, onClick: () -> Unit) {
    val colors = LocalFlickColors.current
    val interaction = remember { MutableInteractionSource() }
    val enabled = !collecting
    Text(
        text = stringResource(if (collecting) R.string.diagnostics_collecting else R.string.diagnostics_share),
        // Full contrast while collecting: the label is the only sign that work is under way.
        style = FlickText.titleSmall.copy(color = colors.onInverseSurface),
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .pressScale(interaction)
            .clip(PillShape)
            .background(colors.inverseSurface)
            .clickable(
                interactionSource = interaction,
                indication = flickRipple(colors.onInverseSurface),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .heightIn(min = 48.dp)
            .padding(vertical = 16.dp),
    )
}

private val StatusMaxWidth = 200.dp

private const val AGE_TICK_MS = 30_000L

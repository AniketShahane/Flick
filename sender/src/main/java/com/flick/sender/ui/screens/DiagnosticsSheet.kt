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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flick.sender.R
import com.flick.sender.logs.CopyAge
import com.flick.sender.logs.TvLogsState
import com.flick.sender.logs.TvLogsStatus
import com.flick.sender.logs.upload.LogUploadFailure
import com.flick.sender.logs.upload.LogUploadPhase
import com.flick.sender.logs.upload.LogUploadSetupError
import com.flick.sender.logs.upload.LogUploadUi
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
    val upload = controller.logUpload
    val uploadState = upload?.state?.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(logs) {
        logs.sheetOpened()
        upload?.sheetOpened()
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
        DiagnosticsBody(
            state,
            now,
            onShare = logs::share,
            upload = uploadState?.value,
            uploadActions = upload?.let { controller ->
                DailyUploadActions(
                    onSetUp = controller::startSetup,
                    onCancel = controller::cancelSetup,
                    onSave = controller::save,
                    onUploadNow = controller::uploadNow,
                    onTryAgain = controller::tryAgain,
                    onTurnOff = controller::turnOff,
                )
            },
        )
    }
}

/** What the Daily upload block's buttons do. */
internal class DailyUploadActions(
    val onSetUp: () -> Unit,
    val onCancel: () -> Unit,
    val onSave: (repo: String, token: String) -> Unit,
    val onUploadNow: () -> Unit,
    val onTurnOff: () -> Unit,
    val onTryAgain: () -> Unit = {},
)

/** The sheet's content without its controller, so it can be drawn from any state. */
@Composable
internal fun DiagnosticsBody(
    state: TvLogsState,
    now: Long,
    onShare: () -> Unit,
    upload: LogUploadUi? = null,
    uploadActions: DailyUploadActions? = null,
) {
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

        if (upload != null && uploadActions != null) {
            Spacer(Modifier.height(24.dp))
            DailyUploadBlock(upload, now, uploadActions)
        }
    }
}

/** Log-upload contract §4: off, the setup form, on, or stopped until set up again. */
@Composable
private fun DailyUploadBlock(ui: LogUploadUi, now: Long, actions: DailyUploadActions) {
    val colors = LocalFlickColors.current
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.diagnostics_upload_title), style = FlickText.titleSmall.copy(color = colors.onSurface))
        Spacer(Modifier.height(6.dp))
        when (ui.phase) {
            LogUploadPhase.OFF -> {
                BodyLine(stringResource(R.string.diagnostics_upload_off))
                Spacer(Modifier.height(12.dp))
                PillButton(stringResource(R.string.diagnostics_upload_set_up), primary = false, onClick = actions.onSetUp)
            }
            LogUploadPhase.SETTING_UP, LogUploadPhase.SAVING -> SetupForm(ui, actions)
            LogUploadPhase.ON -> {
                BodyLine(stringResource(R.string.diagnostics_upload_on, ui.repo.orEmpty()))
                BodyLine(lastLine(ui, now))
                ui.tokenDays?.let { days ->
                    BodyLine(pluralStringResource(R.plurals.diagnostics_upload_token_expires, days, days))
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton(
                        stringResource(if (ui.running) R.string.diagnostics_upload_uploading else R.string.diagnostics_upload_now),
                        primary = false,
                        enabled = !ui.running,
                        onClick = actions.onUploadNow,
                        modifier = Modifier.weight(1f),
                    )
                    PillButton(
                        stringResource(R.string.diagnostics_upload_turn_off),
                        primary = false,
                        onClick = actions.onTurnOff,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            LogUploadPhase.NEEDS_SETUP -> {
                BodyLine(stringResource(R.string.diagnostics_upload_needs_setup, ui.repo.orEmpty()))
                ui.lastFailure?.let { BodyLine(failureText(it)) }
                Spacer(Modifier.height(12.dp))
                if (ui.canRetry) {
                    PillButton(
                        stringResource(if (ui.running) R.string.diagnostics_upload_uploading else R.string.diagnostics_upload_try_again),
                        primary = false,
                        enabled = !ui.running,
                        onClick = actions.onTryAgain,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton(
                        stringResource(R.string.diagnostics_upload_set_up),
                        primary = false,
                        onClick = actions.onSetUp,
                        modifier = Modifier.weight(1f),
                    )
                    PillButton(
                        stringResource(R.string.diagnostics_upload_turn_off),
                        primary = false,
                        onClick = actions.onTurnOff,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupForm(ui: LogUploadUi, actions: DailyUploadActions) {
    val colors = LocalFlickColors.current
    var repo by rememberSaveable { mutableStateOf(ui.repo.orEmpty()) }
    // Not saveable: the token never outlives this screen in a saved-state bundle.
    var token by remember { mutableStateOf("") }
    val saving = ui.phase == LogUploadPhase.SAVING
    OutlinedTextField(
        value = repo,
        onValueChange = { repo = it },
        label = { Text(stringResource(R.string.diagnostics_upload_repo_label)) },
        placeholder = { Text(stringResource(R.string.diagnostics_upload_repo_hint)) },
        singleLine = true,
        enabled = !saving,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        shape = RoundedCornerShape(FlickCorners.tuneBtn),
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = token,
        onValueChange = { token = it },
        label = { Text(stringResource(R.string.diagnostics_upload_token_label)) },
        singleLine = true,
        enabled = !saving,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        shape = RoundedCornerShape(FlickCorners.tuneBtn),
        modifier = Modifier.fillMaxWidth(),
    )
    ui.setupError?.let { error ->
        Text(
            setupErrorText(error),
            style = FlickText.bodyMedium.copy(color = colors.trouble),
            modifier = Modifier.padding(top = 8.dp),
        )
    }
    Spacer(Modifier.height(12.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PillButton(
            stringResource(R.string.diagnostics_upload_cancel),
            primary = false,
            onClick = actions.onCancel,
            modifier = Modifier.weight(1f),
        )
        PillButton(
            stringResource(if (saving) R.string.diagnostics_upload_checking else R.string.diagnostics_upload_save),
            primary = true,
            enabled = !saving,
            onClick = { actions.onSave(repo, token) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun BodyLine(text: String) {
    val colors = LocalFlickColors.current
    Text(text, style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim), modifier = Modifier.padding(top = 2.dp))
}

@Composable
private fun lastLine(ui: LogUploadUi, now: Long): String {
    ui.lastFailure?.let { return failureText(it) }
    val at = ui.lastUploadMs ?: return stringResource(R.string.diagnostics_upload_never)
    return when (val age = CopyAge.of(now - at)) {
        CopyAge.JustNow -> stringResource(R.string.diagnostics_upload_last_now)
        is CopyAge.Minutes -> pluralStringResource(R.plurals.diagnostics_upload_last_minutes, age.n, age.n)
        is CopyAge.Hours -> pluralStringResource(R.plurals.diagnostics_upload_last_hours, age.n, age.n)
        is CopyAge.Days -> pluralStringResource(R.plurals.diagnostics_upload_last_days, age.n, age.n)
    }
}

@Composable
private fun failureText(failure: LogUploadFailure): String = stringResource(
    when (failure) {
        LogUploadFailure.TOKEN_REFUSED -> R.string.diagnostics_upload_failed_token
        LogUploadFailure.REPO_NOT_FOUND -> R.string.diagnostics_upload_failed_repo
        LogUploadFailure.REPO_PUBLIC -> R.string.diagnostics_upload_failed_public
        LogUploadFailure.NO_PERMISSION -> R.string.diagnostics_upload_failed_permission
        LogUploadFailure.REPO_MOVED -> R.string.diagnostics_upload_failed_moved
        LogUploadFailure.RATE_LIMITED -> R.string.diagnostics_upload_failed_rate
        LogUploadFailure.NETWORK -> R.string.diagnostics_upload_failed_network
        LogUploadFailure.SERVER -> R.string.diagnostics_upload_failed_server
        LogUploadFailure.REJECTED -> R.string.diagnostics_upload_failed_rejected
        LogUploadFailure.BUSY -> R.string.diagnostics_upload_failed_busy
        LogUploadFailure.FAILED -> R.string.diagnostics_upload_failed_storage
    },
)

@Composable
private fun setupErrorText(error: LogUploadSetupError): String = stringResource(
    when (error) {
        LogUploadSetupError.BAD_REPO -> R.string.diagnostics_upload_error_repo
        LogUploadSetupError.BAD_TOKEN -> R.string.diagnostics_upload_error_token_shape
        LogUploadSetupError.PUBLIC -> R.string.diagnostics_upload_error_public
        LogUploadSetupError.TOKEN_REFUSED -> R.string.diagnostics_upload_error_token
        LogUploadSetupError.NOT_VISIBLE -> R.string.diagnostics_upload_error_not_visible
        LogUploadSetupError.NETWORK -> R.string.diagnostics_upload_error_network
        LogUploadSetupError.OTHER -> R.string.diagnostics_upload_error_other
        LogUploadSetupError.STORAGE -> R.string.diagnostics_upload_error_storage
    },
)

/** A full-pill button; [primary] is the inverse fill the Share button uses. */
@Composable
private fun PillButton(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
) {
    val colors = LocalFlickColors.current
    val interaction = remember { MutableInteractionSource() }
    val fill = if (primary) colors.inverseSurface else colors.fillCard
    val ink = if (primary) colors.onInverseSurface else colors.onSurface
    Text(
        text = label,
        style = FlickText.titleSmall.copy(color = ink),
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .pressScale(interaction)
            .clip(PillShape)
            .background(fill)
            .clickable(
                interactionSource = interaction,
                indication = flickRipple(ink),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 14.dp),
    )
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

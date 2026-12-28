package com.flick.sender.ui.screens

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.flick.sender.R
import com.flick.sender.tvsetup.DiscoveredAdbService
import com.flick.sender.tvsetup.TvSetupInput
import com.flick.sender.tvsetup.TvSetupInputError
import com.flick.sender.tvsetup.TvSetupPhase
import com.flick.sender.tvsetup.TvSetupProblem
import com.flick.sender.tvsetup.TvSetupResult
import com.flick.sender.tvsetup.TvSetupState
import com.flick.sender.ui.theme.FlickCorners
import com.flick.sender.ui.theme.FlickIcons
import com.flick.sender.ui.theme.FlickText
import com.flick.sender.ui.theme.LocalFlickColors
import com.flick.sender.ui.theme.PillMorphShape
import com.flick.sender.ui.theme.PressedPillShape
import com.flick.sender.util.ReportUiError

/** The chosen or typed TV, kept across a retry so the person does not pick or type it twice. */
private class SetupForm {
    /** The address of the TV picked from the list. */
    var chosen by mutableStateOf<String?>(null)

    /** The person is typing an address instead of picking a TV. */
    var manual by mutableStateOf(false)
    var address by mutableStateOf("")

    fun retryAfter(problem: TvSetupProblem) {
        address = TvSetupInput.addressAfterRetry(address, problem)
    }
}

/** One TV the person can pick: known by name from casting, showing a pairing code now, or both. */
private class TvChoice(val host: String, val name: String?, val service: DiscoveredAdbService?)

private fun tvChoices(state: TvSetupState): List<TvChoice> {
    val services = state.pairingServices.associateBy { it.endpoint.host }
    val known = state.knownTvs.distinctBy { it.host }
    return known.map { TvChoice(it.host, it.name, services[it.host]) } +
        services.values.filter { service -> known.none { it.host == service.endpoint.host } }
            .map { TvChoice(it.endpoint.host, null, it) }
}

/** Everything the setup screen can ask of the controller. */
internal class TvSetupActions(
    val onBack: () -> Unit,
    val onShown: () -> Unit,
    val onLeave: () -> Unit,
    val onOpenWhenDone: (Boolean) -> Unit,
    val onTurnOffWhenDone: (Boolean) -> Unit,
    val onPair: (DiscoveredAdbService, String) -> TvSetupInputError?,
    val onPairManually: (String, String, String) -> TvSetupInputError?,
    val onConnectPort: (String) -> TvSetupInputError?,
    val onConfirmReinstall: () -> Unit,
    val onDeclineReinstall: () -> Unit,
    val onCancel: () -> Unit,
    val onRetry: () -> Unit,
)

/** Installs Flick on a TV over its Wireless debugging. Shown inside Settings. */
@Composable
internal fun TvSetupScreen(state: TvSetupState, actions: TvSetupActions, bottomClearance: Dp) {
    val colors = LocalFlickColors.current
    val form = remember { SetupForm() }
    BackHandler(onBack = actions.onBack)
    // Discovery runs only while this is composed; leaving Settings by any other way also ends the screen.
    DisposableEffect(Unit) {
        actions.onShown()
        onDispose(actions.onLeave)
    }
    // A sleeping phone can freeze the process mid-install.
    if (state.running) {
        val view = LocalView.current
        DisposableEffect(view) {
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = false }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 8.dp, end = 20.dp, top = 10.dp, bottom = bottomClearance),
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = actions.onBack) {
                Icon(
                    imageVector = FlickIcons.ChevronLeft,
                    contentDescription = stringResource(R.string.tv_setup_back),
                    tint = colors.onSurface,
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.tv_setup_heading),
                style = FlickText.headlineMedium.copy(color = colors.onSurface),
            )
        }
        Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
            when (val phase = state.phase) {
                TvSetupPhase.Choosing -> ChoosingContent(state, form, actions)
                is TvSetupPhase.Done -> DoneContent(phase.result, actions.onBack)
                is TvSetupPhase.Failed -> FailedContent(phase) {
                    form.retryAfter(phase.problem)
                    actions.onRetry()
                }
                else -> ProgressContent(phase, actions)
            }
        }
    }
    if (state.phase == TvSetupPhase.ConfirmReinstall) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.tv_setup_reinstall_title)) },
            text = { Text(stringResource(R.string.tv_setup_reinstall_body)) },
            confirmButton = {
                TextButton(onClick = actions.onConfirmReinstall) {
                    Text(stringResource(R.string.tv_setup_reinstall_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = actions.onDeclineReinstall) {
                    Text(stringResource(R.string.tv_setup_reinstall_keep))
                }
            },
        )
    }
}

@Composable
private fun ChoosingContent(state: TvSetupState, form: SetupForm, actions: TvSetupActions) {
    val colors = LocalFlickColors.current
    var code by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<TvSetupInputError?>(null) }
    var noTarget by rememberSaveable { mutableStateOf(false) }

    val choices = tvChoices(state)
    val typing = form.manual || choices.isEmpty()
    // Unpicked, only the one TV showing a pairing code is taken as meant. A TV known from casting
    // is never picked for the person: the one being set up may be new, and invisible to this phone.
    val selected = if (form.chosen != null) {
        choices.firstOrNull { it.host == form.chosen }
    } else {
        choices.singleOrNull { it.service != null }
    }

    fun submit() {
        noTarget = false
        error = if (typing) {
            // The TV shows its address with a port; either form is taken, and the port is found when left out.
            TvSetupInput.address(form.address)?.let { (host, port) -> actions.onPairManually(host, port?.toString().orEmpty(), code) }
                ?: TvSetupInputError.ADDRESS
        } else if (selected != null) {
            selected.service?.let { actions.onPair(it, code) } ?: actions.onPairManually(selected.host, "", code)
        } else {
            noTarget = true
            null
        }
        if (error == null && !noTarget) code = ""
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.tv_setup_intro), style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
        Text(stringResource(R.string.tv_setup_intro_replaces), style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.tv_setup_steps_title), style = FlickText.titleMedium.copy(color = colors.onSurface))
        listOf(R.string.tv_setup_step_1, R.string.tv_setup_step_2, R.string.tv_setup_step_3).forEach {
            Text(stringResource(it), style = FlickText.bodyMedium.copy(color = colors.onSurface))
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.tv_setup_tvs_title), style = FlickText.titleMedium.copy(color = colors.onSurface))
        if (choices.isNotEmpty()) {
            Column(Modifier.selectableGroup()) {
                choices.forEach { choice ->
                    ChoiceRow(
                        title = choice.name ?: stringResource(R.string.tv_setup_tv_address, choice.host),
                        summary = when {
                            choice.service != null -> stringResource(R.string.tv_setup_tv_showing_code)
                            choice.name != null -> choice.host
                            else -> null
                        },
                        selected = !form.manual && choice === selected,
                        onSelect = { form.chosen = choice.host; form.manual = false; error = null; noTarget = false },
                    )
                }
                ChoiceRow(
                    title = stringResource(R.string.tv_setup_other_tv),
                    summary = null,
                    selected = form.manual,
                    onSelect = { form.manual = true; error = null; noTarget = false },
                )
            }
        }
        if (typing) {
            Text(stringResource(R.string.tv_setup_manual_hint), style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
            OutlinedTextField(
                value = form.address,
                onValueChange = {
                    form.address = it.filter { c -> c.isDigit() || c == '.' || c == ':' }.take(21)
                    // A TV turning up in the list must not take the field away mid-entry.
                    form.manual = true
                    error = null
                },
                label = { Text(stringResource(R.string.tv_setup_manual_address)) },
                singleLine = true,
                isError = error == TvSetupInputError.ADDRESS,
                // No keypad has both the dot and the colon, so the full keyboard opens on its number row.
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                shape = RoundedCornerShape(FlickCorners.tuneBtn),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    OutlinedTextField(
        value = code,
        onValueChange = { code = it.filter(Char::isDigit).take(6); error = null },
        label = { Text(stringResource(R.string.tv_setup_code_label)) },
        placeholder = { Text(stringResource(R.string.tv_setup_code_hint)) },
        singleLine = true,
        isError = error == TvSetupInputError.CODE,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { submit() }),
        shape = RoundedCornerShape(FlickCorners.tuneBtn),
        modifier = Modifier.fillMaxWidth(),
    )

    OptionRow(
        title = stringResource(R.string.tv_setup_option_open),
        summary = stringResource(R.string.tv_setup_option_open_summary),
        checked = state.options.openWhenDone,
        onSelect = actions.onOpenWhenDone,
    )
    OptionRow(
        title = stringResource(R.string.tv_setup_option_off),
        summary = stringResource(R.string.tv_setup_option_off_summary),
        checked = state.options.turnOffWhenDone,
        onSelect = actions.onTurnOffWhenDone,
    )

    val message = when {
        noTarget -> R.string.tv_setup_error_choose
        else -> error?.let(::setupInputErrorMessage)
    }
    ReportUiError(where = "tv_setup", what = message, cause = error)
    message?.let { Text(stringResource(it), style = FlickText.bodyMedium.copy(color = colors.caution)) }
    PrimaryButton(text = stringResource(R.string.tv_setup_start), onClick = ::submit)
}

@Composable
private fun ChoiceRow(title: String, summary: String?, selected: Boolean, onSelect: () -> Unit) {
    val colors = LocalFlickColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(FlickCorners.tuneBtn))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .heightIn(min = 56.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = FlickText.bodyLarge.copy(color = colors.onSurface))
            summary?.let { Text(it, style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim)) }
        }
    }
}

@Composable
private fun OptionRow(title: String, summary: String, checked: Boolean, onSelect: (Boolean) -> Unit) {
    val colors = LocalFlickColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = FlickText.titleMedium.copy(color = colors.onSurface))
            Text(summary, style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ProgressContent(phase: TvSetupPhase, actions: TvSetupActions) {
    val colors = LocalFlickColors.current
    if (phase is TvSetupPhase.Installing) {
        val fraction = if (phase.total > 0L) (phase.sent.toDouble() / phase.total).toFloat().coerceIn(0f, 1f) else 0f
        LinearWavyProgressIndicator(
            progress = { fraction },
            color = colors.primary,
            trackColor = colors.outlineSoft,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            stringResource(R.string.tv_setup_installing, (fraction * 100f).toInt()),
            style = FlickText.bodyLarge.copy(color = colors.onSurface),
        )
    } else {
        // Nothing runs while the port is waited for, so nothing may look busy.
        if (phase !is TvSetupPhase.WaitingForConnectPort) {
            LinearWavyProgressIndicator(color = colors.primary, trackColor = colors.outlineSoft, modifier = Modifier.fillMaxWidth())
        }
        progressMessage(phase)?.let {
            Text(stringResource(it), style = FlickText.bodyLarge.copy(color = colors.onSurface))
        }
    }
    if (phase is TvSetupPhase.WaitingForConnectPort) {
        ReportUiError(where = "tv_setup", what = phase.retry?.let(::connectRetryMessage), cause = phase.retry)
        phase.retry?.let {
            Text(stringResource(connectRetryMessage(it)), style = FlickText.bodyMedium.copy(color = colors.caution))
        }
        ConnectPortEntry(actions.onConnectPort)
    }
    Text(stringResource(R.string.tv_setup_keep_open), style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
    TextButton(onClick = actions.onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(stringResource(R.string.tv_setup_cancel), style = FlickText.labelMedium.copy(color = colors.primary))
    }
}

@Composable
private fun ConnectPortEntry(onConnectPort: (String) -> TvSetupInputError?) {
    val colors = LocalFlickColors.current
    var port by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<TvSetupInputError?>(null) }
    fun submit() { error = onConnectPort(port) }
    Text(stringResource(R.string.tv_setup_ask_port), style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
    OutlinedTextField(
        value = port,
        onValueChange = { port = it.filter(Char::isDigit).take(5); error = null },
        label = { Text(stringResource(R.string.tv_setup_manual_port)) },
        singleLine = true,
        isError = error != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { submit() }),
        shape = RoundedCornerShape(FlickCorners.tuneBtn),
        modifier = Modifier.fillMaxWidth(),
    )
    ReportUiError(where = "tv_setup", what = error?.let(::setupInputErrorMessage), cause = error)
    error?.let { Text(stringResource(setupInputErrorMessage(it)), style = FlickText.bodyMedium.copy(color = colors.caution)) }
    PrimaryButton(text = stringResource(R.string.tv_setup_connect_port_action), onClick = ::submit)
}

@Composable
private fun DoneContent(result: TvSetupResult, onClose: () -> Unit) {
    val colors = LocalFlickColors.current
    val lines = buildList {
        add(
            if (result.installed) stringResource(R.string.tv_setup_done_installed, result.versionName)
            else stringResource(R.string.tv_setup_done_current, result.versionName),
        )
        if (!result.permissionsGranted) ReportUiError(where = "tv_setup", what = R.string.tv_setup_done_permissions_missing)
        add(
            stringResource(
                if (result.permissionsGranted) R.string.tv_setup_done_permissions_ok
                else R.string.tv_setup_done_permissions_missing,
            ),
        )
        result.flickOpened?.let {
            add(stringResource(if (it) R.string.tv_setup_done_opened else R.string.tv_setup_done_not_opened))
        }
        result.wirelessDebuggingOff?.let {
            add(stringResource(if (it) R.string.tv_setup_done_off else R.string.tv_setup_done_not_off))
        }
        if (result.wirelessDebuggingOff == null) add(stringResource(R.string.tv_setup_done_not_off))
        add(stringResource(R.string.tv_setup_done_pair))
        add(stringResource(R.string.tv_setup_done_next))
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(lines.first(), style = FlickText.titleMedium.copy(color = colors.onSurface))
        lines.drop(1).forEach { Text(it, style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim)) }
    }
    PrimaryButton(text = stringResource(R.string.tv_setup_done_close), onClick = onClose)
}

@Composable
private fun FailedContent(failed: TvSetupPhase.Failed, onRetry: () -> Unit) {
    val colors = LocalFlickColors.current
    ReportUiError(where = "tv_setup", what = setupProblemMessage(failed.problem), cause = failed.problem)
    Text(stringResource(setupProblemMessage(failed.problem)), style = FlickText.bodyLarge.copy(color = colors.onSurface))
    if (failed.wirelessDebuggingOn) {
        Text(stringResource(R.string.tv_setup_done_not_off), style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
    }
    PrimaryButton(text = stringResource(R.string.tv_setup_retry), onClick = onRetry)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PrimaryButton(text: String, onClick: () -> Unit) {
    val colors = LocalFlickColors.current
    FilledTonalButton(
        onClick = onClick,
        shapes = ButtonDefaults.shapes(shape = PillMorphShape, pressedShape = PressedPillShape),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = colors.primaryContainer,
            contentColor = colors.onPrimaryContainer,
        ),
        modifier = Modifier.heightIn(min = 48.dp),
    ) {
        Text(text = text, style = FlickText.labelMedium)
    }
}

@StringRes
private fun progressMessage(phase: TvSetupPhase): Int? = when (phase) {
    TvSetupPhase.Pairing -> R.string.tv_setup_pairing
    is TvSetupPhase.WaitingForConnectPort -> R.string.tv_setup_finding
    TvSetupPhase.Connecting -> R.string.tv_setup_connecting
    TvSetupPhase.Checking -> R.string.tv_setup_checking
    TvSetupPhase.ConfirmReinstall -> R.string.tv_setup_reinstall_title
    TvSetupPhase.RemovingOld -> R.string.tv_setup_removing
    TvSetupPhase.Granting -> R.string.tv_setup_granting
    TvSetupPhase.Opening -> R.string.tv_setup_opening
    TvSetupPhase.TurningOff -> R.string.tv_setup_turning_off
    else -> null
}

@StringRes
private fun setupInputErrorMessage(error: TvSetupInputError): Int = when (error) {
    TvSetupInputError.CODE -> R.string.tv_setup_error_code
    TvSetupInputError.ADDRESS -> R.string.tv_setup_error_address
    TvSetupInputError.PORT -> R.string.tv_setup_error_port
}

@StringRes
private fun setupProblemMessage(problem: TvSetupProblem): Int = when (problem) {
    TvSetupProblem.WRONG_CODE -> R.string.tv_setup_failed_wrong_code
    TvSetupProblem.NO_PAIRING_CODE -> R.string.tv_setup_failed_no_pairing_code
    TvSetupProblem.NOT_REACHABLE -> R.string.tv_setup_failed_not_reachable
    TvSetupProblem.NOT_PAIRED -> R.string.tv_setup_failed_not_paired
    TvSetupProblem.TV_NEWER -> R.string.tv_setup_failed_tv_newer
    TvSetupProblem.NO_SPACE -> R.string.tv_setup_failed_no_space
    TvSetupProblem.INSTALL_FAILED -> R.string.tv_setup_failed_install
    TvSetupProblem.SIGNED_DIFFERENTLY -> R.string.tv_setup_failed_signed_differently
    TvSetupProblem.CONNECTION_LOST -> R.string.tv_setup_failed_lost
    TvSetupProblem.NO_CARRIED_BUILD -> R.string.tv_setup_failed_no_build
    TvSetupProblem.UNSUPPORTED -> R.string.tv_setup_failed_unsupported
    TvSetupProblem.BUSY -> R.string.tv_setup_failed_busy
    TvSetupProblem.UPDATING -> R.string.tv_setup_failed_updating
    TvSetupProblem.CANCELLED -> R.string.tv_setup_failed_cancelled
    TvSetupProblem.TIMED_OUT -> R.string.tv_setup_failed_timed_out
}

@StringRes
private fun connectRetryMessage(problem: TvSetupProblem): Int = when (problem) {
    TvSetupProblem.NOT_PAIRED -> R.string.tv_setup_retry_not_paired
    else -> R.string.tv_setup_retry_not_reachable
}

/** The settings row that opens setup. */
@Composable
internal fun TvSetupEntry(running: Boolean, onOpen: () -> Unit) {
    val colors = LocalFlickColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(FlickCorners.tuneBtn))
            .clickable(role = Role.Button, onClick = onOpen)
            .heightIn(min = 48.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.tv_setup_entry_title), style = FlickText.titleMedium.copy(color = colors.onSurface))
            Text(
                stringResource(if (running) R.string.tv_setup_entry_running else R.string.tv_setup_entry_summary),
                style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            )
        }
        Spacer(Modifier.width(10.dp))
        Icon(
            imageVector = FlickIcons.ChevronRight,
            contentDescription = null,
            tint = colors.onSurfaceDim,
            modifier = Modifier.size(24.dp),
        )
    }
}

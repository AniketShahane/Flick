package com.flick.sender.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.flick.sender.R
import com.flick.sender.selfupdate.SelfUpdateController
import com.flick.sender.selfupdate.SelfUpdatePhase
import com.flick.sender.selfupdate.SelfUpdateProblem
import com.flick.sender.selfupdate.SelfUpdateState
import com.flick.sender.ui.theme.FlickText
import com.flick.sender.ui.theme.LocalFlickColors
import com.flick.sender.util.ReportUiError

/**
 * Re-reads "Install unknown apps" on each resume, since the person may just have turned it on.
 * Composed for as long as Settings shows this phone's update rows.
 */
@Composable
internal fun SelfUpdateResumeWatcher(controller: SelfUpdateController) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) controller.panelShown()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

/** This phone's row in Settings > Updates. Drawn only by a build with BuildConfig.SELF_UPDATE. */
@Composable
internal fun PhoneUpdateRow(state: SelfUpdateState, controller: SelfUpdateController) {
    val context = LocalContext.current
    val phase = state.phase
    val status = phoneUpdateStatus(state)?.text()
    ReportUiError(where = "phone_update", what = selfUpdateErrorMessage(phase), cause = (phase as? SelfUpdatePhase.Failed)?.problem)
    val actions = buildList {
        state.downloadSize?.let { size ->
            add(
                UpdateAction(
                    stringResource(R.string.self_update_download, Formatter.formatShortFileSize(context, size)),
                    controller::downloadNow,
                ),
            )
        }
        if (state.canUpdateNow) add(UpdateAction(stringResource(R.string.self_update_update_now), controller::updateNow))
    }
    UpdateRow(
        title = stringResource(R.string.update_row_phone),
        status = status,
        progress = (phase as? SelfUpdatePhase.Downloading)?.let { it.percent / 100f },
        actions = actions,
        builds = phoneBuildsLine(state)?.text(),
    )
}

/** This phone's row's one line. Build numbers stand in for the generic line wherever they are known. */
internal fun phoneUpdateStatus(state: SelfUpdateState): StatusLine? {
    val phase = state.phase
    val installed = state.installed.toInt()
    val latest = state.latest?.toInt()
    return when {
        phase is SelfUpdatePhase.Downloading -> StatusLine(R.string.self_update_downloading, listOf(phase.percent))
        phase == SelfUpdatePhase.Ready && state.busy -> StatusLine(R.string.self_update_busy)
        phase == SelfUpdatePhase.Idle -> StatusLine(R.string.self_update_not_checked, listOf(installed))
        phase == SelfUpdatePhase.UpToDate -> StatusLine(R.string.update_up_to_date_build, listOf(installed))
        phase == SelfUpdatePhase.Available && latest != null -> StatusLine(R.string.self_update_available_build, listOf(latest))
        phase == SelfUpdatePhase.Ready && latest != null -> StatusLine(R.string.self_update_ready_build, listOf(latest))
        else -> selfUpdateMessage(phase)?.let { StatusLine(it) }
    }
}

/** This phone's builds, under a status that names none and leaves the update stuck or waiting. */
internal fun phoneBuildsLine(state: SelfUpdateState): StatusLine? {
    val phase = state.phase
    val stuck = phase is SelfUpdatePhase.Failed || phase == SelfUpdatePhase.SignedDifferently ||
        phase == SelfUpdatePhase.Confirm || (phase == SelfUpdatePhase.Ready && state.busy)
    if (!stuck) return null
    val installed = state.installed.toInt()
    val latest = state.latest?.toInt()?.takeIf { it != installed }
    return if (latest != null) {
        StatusLine(R.string.update_builds_phone, listOf(installed, latest))
    } else {
        StatusLine(R.string.update_builds_phone_only, listOf(installed))
    }
}

/**
 * Android 11 kills an app when "Install unknown apps" is granted to it (from Android 12 only on
 * revoke), so the row is not offered while that would cut off a cast or the TV.
 */
internal fun installPermissionRowShown(state: SelfUpdateState): Boolean =
    !state.installAllowed && !state.busy && !(grantRestartsApp() && state.tvInUse)

private fun grantRestartsApp(): Boolean = Build.VERSION.SDK_INT == Build.VERSION_CODES.R

@Composable
internal fun InstallPermissionRow() {
    val colors = LocalFlickColors.current
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { openInstallSettings(context) }
            .settingsRow(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.self_update_allow_title),
            style = FlickText.titleMedium.copy(color = colors.primary),
        )
        Text(
            text = stringResource(R.string.self_update_allow_summary),
            style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
        )
        if (grantRestartsApp()) {
            Text(
                text = stringResource(R.string.self_update_allow_restarts),
                style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            )
        }
    }
}

@Composable
internal fun AutoInstallRow(state: SelfUpdateState, controller: SelfUpdateController) {
    SwitchRow(
        title = stringResource(R.string.self_update_auto_title),
        summary = stringResource(R.string.self_update_auto_summary),
        checked = state.autoInstall,
        onSelect = controller::setAutoInstall,
        modifier = Modifier.settingsRow(),
    )
}

@Composable
internal fun CheckForUpdatesRow(state: SelfUpdateState, controller: SelfUpdateController) {
    val colors = LocalFlickColors.current
    val phase = state.phase
    val working = phase == SelfUpdatePhase.Checking || phase is SelfUpdatePhase.Downloading ||
        phase == SelfUpdatePhase.Installing
    // The button's own 12 dp inset plus this 4 dp lines its label up with the rows' text.
    Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        TextButton(
            onClick = controller::checkNow,
            enabled = !working,
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(
                text = stringResource(R.string.self_update_check_now),
                style = FlickText.labelMedium.copy(color = if (working) colors.onSurfaceDim else colors.primary),
            )
        }
    }
}

private fun openInstallSettings(context: Context) {
    val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
    runCatching { context.startActivity(intent) }
}

@StringRes
internal fun selfUpdateMessage(phase: SelfUpdatePhase): Int? = when (phase) {
    SelfUpdatePhase.Idle -> null
    SelfUpdatePhase.Checking -> R.string.self_update_checking
    SelfUpdatePhase.UpToDate -> R.string.self_update_up_to_date
    SelfUpdatePhase.Available -> R.string.self_update_available
    SelfUpdatePhase.SignedDifferently -> R.string.self_update_signed_differently
    is SelfUpdatePhase.Downloading -> null
    SelfUpdatePhase.Ready -> R.string.self_update_ready
    SelfUpdatePhase.Installing -> R.string.self_update_installing
    SelfUpdatePhase.Confirm -> R.string.self_update_confirm
    is SelfUpdatePhase.Failed -> selfUpdateProblemMessage(phase.problem)
}

/** The message for [phase] when it is a failure the person is shown, else null. */
@StringRes
internal fun selfUpdateErrorMessage(phase: SelfUpdatePhase): Int? = when (phase) {
    SelfUpdatePhase.SignedDifferently, is SelfUpdatePhase.Failed -> selfUpdateMessage(phase)
    else -> null
}

@StringRes
internal fun selfUpdateProblemMessage(problem: SelfUpdateProblem): Int = when (problem) {
    SelfUpdateProblem.NETWORK -> R.string.self_update_failed_network
    SelfUpdateProblem.NOT_PUBLISHED -> R.string.self_update_failed_not_published
    SelfUpdateProblem.MANIFEST -> R.string.self_update_failed_manifest
    SelfUpdateProblem.DOWNLOAD -> R.string.self_update_failed_download
    SelfUpdateProblem.TOO_LARGE -> R.string.self_update_failed_too_large
    SelfUpdateProblem.HASH -> R.string.self_update_failed_hash
    SelfUpdateProblem.STORAGE -> R.string.self_update_failed_storage
    SelfUpdateProblem.PARSE -> R.string.self_update_failed_parse
    SelfUpdateProblem.PACKAGE -> R.string.self_update_failed_package
    SelfUpdateProblem.SIGNATURE -> R.string.self_update_failed_signature
    SelfUpdateProblem.VERSION -> R.string.self_update_failed_version
    SelfUpdateProblem.INSTALL -> R.string.self_update_failed_install
}

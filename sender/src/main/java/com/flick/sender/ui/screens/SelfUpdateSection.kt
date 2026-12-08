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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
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
import com.flick.sender.ui.theme.FlickText
import com.flick.sender.ui.theme.LocalFlickColors
import com.flick.sender.ui.theme.PillMorphShape
import com.flick.sender.ui.theme.PressedPillShape

/** Flick updates. Drawn only by a build with BuildConfig.SELF_UPDATE. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SelfUpdateSection(controller: SelfUpdateController) {
    val colors = LocalFlickColors.current
    val context = LocalContext.current
    val state by controller.state.collectAsState()

    // Each resume re-reads "Install unknown apps", which the person may just have turned on.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) controller.panelShown()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.self_update_title),
                style = FlickText.titleMedium.copy(color = colors.onSurface),
            )
            Text(
                text = stringResource(R.string.self_update_summary),
                style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.self_update_installed, state.installed.toInt()),
                style = FlickText.bodyMedium.copy(color = colors.onSurface),
            )
            Text(
                text = state.latest?.let { stringResource(R.string.self_update_latest, it.toInt()) }
                    ?: stringResource(R.string.self_update_latest_unknown),
                style = FlickText.bodyMedium.copy(color = colors.onSurface),
            )
        }
        val phase = state.phase
        if (phase is SelfUpdatePhase.Downloading) {
            LinearWavyProgressIndicator(
                progress = { phase.percent / 100f },
                color = colors.primary,
                trackColor = colors.outlineSoft,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        val status = when {
            phase is SelfUpdatePhase.Downloading -> stringResource(R.string.self_update_downloading, phase.percent)
            phase == SelfUpdatePhase.Ready && state.busy -> stringResource(R.string.self_update_busy)
            else -> selfUpdateMessage(phase)?.let { stringResource(it) }
        }
        status?.let { Text(text = it, style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim)) }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val downloadSize = state.downloadSize
            if (downloadSize != null) {
                FilledTonalButton(
                    onClick = controller::downloadNow,
                    shapes = ButtonDefaults.shapes(shape = PillMorphShape, pressedShape = PressedPillShape),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.primaryContainer,
                        contentColor = colors.onPrimaryContainer,
                    ),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = stringResource(R.string.self_update_download, Formatter.formatShortFileSize(context, downloadSize)),
                        style = FlickText.labelMedium,
                    )
                }
            }
            if (state.canUpdateNow) {
                FilledTonalButton(
                    onClick = controller::updateNow,
                    shapes = ButtonDefaults.shapes(shape = PillMorphShape, pressedShape = PressedPillShape),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.primaryContainer,
                        contentColor = colors.onPrimaryContainer,
                    ),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(text = stringResource(R.string.self_update_update_now), style = FlickText.labelMedium)
                }
            }
            val working = phase == SelfUpdatePhase.Checking || phase is SelfUpdatePhase.Downloading ||
                phase == SelfUpdatePhase.Installing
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
        SwitchRow(
            title = stringResource(R.string.self_update_auto_title),
            summary = stringResource(R.string.self_update_auto_summary),
            checked = state.autoInstall,
            onSelect = controller::setAutoInstall,
        )
        // Android 11 kills an app when "Install unknown apps" is granted to it (from Android 12
        // only on revoke), so the row is not offered while that would cut off a cast or the TV.
        val grantRestarts = Build.VERSION.SDK_INT == Build.VERSION_CODES.R
        if (!state.installAllowed && !state.busy && !(grantRestarts && state.tvInUse)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button) { openInstallSettings(context) },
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
                if (grantRestarts) {
                    Text(
                        text = stringResource(R.string.self_update_allow_restarts),
                        style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
                    )
                }
            }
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

package com.flick.sender.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.flick.sender.ui.theme.FlickCorners
import com.flick.sender.ui.theme.FlickIcons
import com.flick.sender.ui.theme.FlickText
import com.flick.sender.ui.theme.LocalFlickColors
import com.flick.sender.ui.theme.PillMorphShape
import com.flick.sender.ui.theme.PressedPillShape

/** Inside a [SettingsGroup] card, which has no padding of its own so each row's touch target meets its edges. */
internal val SettingsRowPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)

internal fun Modifier.settingsRow(): Modifier = heightIn(min = 64.dp).padding(SettingsRowPadding)

/** Rows of one [SettingsGroup], each under a key so a row that comes or goes does not hand its state to its neighbour. */
internal class SettingsRows {
    val rows = mutableListOf<Pair<String, @Composable () -> Unit>>()

    fun row(key: String, content: @Composable () -> Unit) {
        rows += key to content
    }
}

/** A labelled card of rows with hairlines between them. Draws nothing when no row applies. */
@Composable
internal fun SettingsGroup(title: String, build: SettingsRows.() -> Unit) {
    val rows = SettingsRows().apply(build).rows
    if (rows.isEmpty()) return
    val colors = LocalFlickColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsGroupTitle(title)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(FlickCorners.tile))
                .background(colors.fillCard),
        ) {
            rows.forEachIndexed { index, (rowKey, content) ->
                key(rowKey) {
                    if (index > 0) {
                        Box(
                            Modifier
                                .padding(horizontal = 16.dp)
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(colors.outlineHairline),
                        )
                    }
                    content()
                }
            }
        }
    }
}

/** [spoken] replaces the title for TalkBack where the group's current value belongs with its name. */
@Composable
internal fun SettingsGroupTitle(title: String, spoken: String? = null) {
    val colors = LocalFlickColors.current
    Text(
        text = title,
        style = FlickText.labelMedium.copy(color = colors.primary),
        modifier = Modifier
            .padding(start = 4.dp)
            .semantics {
                heading()
                if (spoken != null) contentDescription = spoken
            },
    )
}

/** A row that opens something: a sheet or a screen of its own. */
@Composable
internal fun SettingsNavRow(title: String, summary: String, onClick: () -> Unit) {
    val colors = LocalFlickColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .settingsRow(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = FlickText.titleMedium.copy(color = colors.onSurface))
            Text(summary, style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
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

/** A row that only says something: nothing to switch and nowhere to go. */
@Composable
internal fun SettingsNoteRow(title: String, summary: String) {
    val colors = LocalFlickColors.current
    Column(
        modifier = Modifier.fillMaxWidth().settingsRow().semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, style = FlickText.titleMedium.copy(color = colors.onSurfaceDim))
        Text(summary, style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
    }
}

/** An update row's one line of status: a string and the numbers it formats. */
internal data class StatusLine(@StringRes val res: Int, val args: List<Int> = emptyList())

@Composable
internal fun StatusLine.text(): String = stringResource(res, *args.toTypedArray())

/** One button under an update row's status. [filled] is the row's main action; the rest are text buttons. */
internal data class UpdateAction(val label: String, val onClick: () -> Unit, val filled: Boolean = true)

/**
 * What one app (this phone's Flick or the TV's) is running and what it is doing about updates.
 * [builds] names the builds under a status that does not, where they help someone fix a stuck update.
 * The actions sit under the status rather than beside it: a label such as "Download (24 MB)"
 * beside two lines of status leaves neither room on a 360 dp phone at a raised font scale.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun UpdateRow(
    title: String,
    status: String?,
    progress: Float?,
    actions: List<UpdateAction>,
    builds: String? = null,
) {
    val colors = LocalFlickColors.current
    Column(
        modifier = Modifier.fillMaxWidth().settingsRow(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, style = FlickText.titleMedium.copy(color = colors.onSurface))
        if (!status.isNullOrEmpty()) {
            Text(status, style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim))
        }
        if (!builds.isNullOrEmpty()) {
            Text(builds, style = FlickText.bodySmall.copy(color = colors.onSurfaceDim))
        }
        if (progress != null) {
            LinearWavyProgressIndicator(
                progress = { progress },
                color = colors.primary,
                trackColor = colors.outlineSoft,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            )
        }
        if (actions.isNotEmpty()) {
            Row(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                actions.forEach { action ->
                    if (action.filled) {
                        FilledTonalButton(
                            onClick = action.onClick,
                            shapes = ButtonDefaults.shapes(shape = PillMorphShape, pressedShape = PressedPillShape),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.primaryContainer,
                                contentColor = colors.onPrimaryContainer,
                            ),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(text = action.label, style = FlickText.labelMedium)
                        }
                    } else {
                        TextButton(onClick = action.onClick, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(text = action.label, style = FlickText.labelMedium.copy(color = colors.primary))
                        }
                    }
                }
            }
        }
    }
}

package com.flick.sender.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flick.sender.BuildConfig
import com.flick.sender.R
import com.flick.sender.library.TvConnectMode
import com.flick.sender.net.FilmPosters
import com.flick.sender.net.FlickController
import com.flick.sender.ui.components.LocalNavMetrics
import com.flick.sender.ui.components.navBottomClearance
import com.flick.sender.ui.theme.FlickIcons
import com.flick.sender.ui.theme.FlickText
import com.flick.sender.ui.theme.FlickCorners
import com.flick.sender.ui.theme.LocalFlickColors
import com.flick.sender.ui.theme.PillMorphShape
import com.flick.sender.ui.theme.PressedPillShape
import com.flick.sender.ui.theme.Spark
import com.flick.sender.ui.theme.ThemePreference
import com.flick.sender.ui.theme.flickRipple
import com.flick.sender.ui.theme.pressScale
import com.flick.sender.ui.theme.rememberFlickTouchHaptics

/**
 * S11 as a nav peer of the library and the devices list, not as a modal. Everything on
 * it is optional: the advisories name a condition and its exact fix, and casting is
 * never blocked on one of them being answered.
 */
@Composable
fun PhoneSettingsScreen(
    controller: FlickController,
    supportAvailable: Boolean,
    onOpenSupport: () -> Unit,
    batteryExempt: Boolean,
    notificationsGranted: Boolean,
    themePreference: ThemePreference,
    onSelectTheme: (ThemePreference) -> Unit,
    onOpenWifiSettings: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
) {
    val colors = LocalFlickColors.current
    val castingItem by controller.castingItem.collectAsState()
    val simplifiedVideoNames by controller.simplifiedVideoNames.collectAsState()
    val filmPosters by controller.filmPosters.collectAsState()
    val tvLibrary by controller.tvLibraryEnabled.collectAsState()
    val tvConnectMode by controller.tvConnectMode.collectAsState()
    val tvUpdate by controller.tvUpdateState.collectAsState()
    val tvSetup by controller.tvSetupState.collectAsState()

    // Contract §9: the TV's build is read when this panel opens, and again after each
    // control authentication while it stays open.
    DisposableEffect(controller) {
        controller.openTvUpdatePanel()
        onDispose { controller.closeTvUpdatePanel() }
    }

    // The dock floats over this surface too, above the nav, so the foot of the scroll has
    // to clear both of them while a cast is live — otherwise the screen's final controls sit
    // under a bar that answers taps meant for them. The nav's height is measured rather than
    // assumed, because the label's line box grows with the font scale.
    val bottomClearance = navBottomClearance(
        barHeight = LocalNavMetrics.current.height,
        dockLive = castingItem != null,
    )

    if (tvSetup.screenOpen) {
        TvSetupScreen(
            state = tvSetup,
            actions = remember(controller) {
                TvSetupActions(
                    onBack = controller::closeTvSetup,
                    onShown = controller::tvSetupShown,
                    onLeave = controller::closeTvSetup,
                    onOpenWhenDone = controller::setTvSetupOpenWhenDone,
                    onTurnOffWhenDone = controller::setTvSetupTurnOffWhenDone,
                    onPair = controller::pairTvForSetup,
                    onPairManually = controller::pairTvForSetupManually,
                    onConnectPort = controller::enterTvSetupConnectPort,
                    onConfirmReinstall = controller::confirmTvSetupReinstall,
                    onDeclineReinstall = controller::declineTvSetupReinstall,
                    onCancel = controller::cancelTvSetup,
                    onRetry = controller::resetTvSetup,
                )
            },
            bottomClearance = bottomClearance,
        )
        return
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = bottomClearance),
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_heading),
                    style = FlickText.displayLarge.copy(color = colors.onSurface),
                )
                Text(
                    text = stringResource(R.string.advisories_sub),
                    style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
                )
            }
            FilledTonalButton(
                onClick = { controller.toggleDiagnostics(true) },
                shapes = ButtonDefaults.shapes(shape = PillMorphShape, pressedShape = PressedPillShape),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = colors.primaryContainer,
                    contentColor = colors.onPrimaryContainer,
                ),
                contentPadding = PaddingValues(horizontal = 15.dp, vertical = 15.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.diagnostics_title), style = FlickText.labelMedium)
            }
        }
        // One node, not a run of siblings: the advisories carry their own spacing between
        // the cards, and this screen's 22 dp rhythm must not be inserted between them.
        Advisories(
            batteryExempt = batteryExempt,
            notificationsGranted = notificationsGranted,
            onOpenWifiSettings = onOpenWifiSettings,
            onRequestBatteryExemption = onRequestBatteryExemption,
            onOpenNotificationSettings = onOpenNotificationSettings,
        )
        VideoNamesSection(
            simplified = simplifiedVideoNames,
            onSelect = controller::selectSimplifiedVideoNames,
        )
        if (FilmPosters.available) {
            FilmPostersSection(enabled = filmPosters, onSelect = controller::selectFilmPosters)
        }
        TvLibrarySection(
            enabled = tvLibrary,
            onSelect = controller::selectTvLibrary,
            connectMode = tvConnectMode,
            onSelectConnectMode = controller::selectTvConnectMode,
            batteryExempt = batteryExempt,
            onRequestBatteryExemption = onRequestBatteryExemption,
        )
        if (!tvUpdate.hidden) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TvUpdateSection(
                    state = tvUpdate,
                    onUpdate = controller::updateTv,
                    onCancel = controller::cancelTvUpdate,
                    onOpenSetup = if (tvSetup.available) controller::openTvSetup else null,
                )
                if (tvSetup.available) {
                    TvSetupEntry(running = tvSetup.running, onOpen = controller::openTvSetup)
                }
            }
        }
        if (BuildConfig.SELF_UPDATE) {
            controller.selfUpdate?.let { SelfUpdateSection(it) }
        }
        AppearanceSection(preference = themePreference, onSelect = onSelectTheme)
        if (supportAvailable) {
            SupportFlickSection(onOpen = onOpenSupport)
        }
    }
}

/**
 * Sets the card's height, since it is a little taller than the two lines of type beside it.
 * Big enough to be the first thing on the screen the eye lands on, and stopping there: a
 * disc that cleared the type by much would make this a tile with a caption rather than a row.
 */
private val SupportBadgeSize = 46.dp

/**
 * Larger than the 24 dp an icon usually takes here, and measured against what it replaced: a
 * colour emoji fills nearly the whole of its em box, so the glyph this stands in for read as
 * about 21 dp across inside the disc. The heart's own path occupies 18 of its 24 grid units,
 * so it takes 28 to hold the same room and keep the badge from going timid.
 */
private val SupportHeartSize = 28.dp

/**
 * The support entrance that never goes away, and therefore the only one most people will
 * ever meet: the library's invitation is earned once and can be waved off for good, after
 * which this row is the entire feature.
 *
 * So it is drawn to be found rather than to be discreet. It takes the same spark fill and
 * ink the invitation card uses — one idea wearing one face — which on this screen makes it
 * the single warm block in a column of neutral rows. Sharing the advisories' corner radius
 * does not make it read as a third advisory: those are the saturated caution fill behind a
 * stroke icon with pill buttons inside them, and they are on screen only while something is
 * actually costing the user quality.
 */
@Composable
private fun SupportFlickSection(onOpen: () -> Unit) {
    val colors = LocalFlickColors.current
    val press = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Ahead of the fill, unlike the sheet's tier rows: everything after this rides
            // inside the layer, so the card shrinks as one object under a thumb instead of
            // leaving its own background standing still behind the type.
            .pressScale(press)
            .clip(RoundedCornerShape(FlickCorners.warning))
            .background(colors.sparkPale)
            .clickable(
                interactionSource = press,
                indication = flickRipple(colors.onSpark),
                role = Role.Button,
                onClick = onOpen,
            )
            .heightIn(min = 48.dp)
            .padding(horizontal = 17.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SupportBadge()
        Spacer(Modifier.width(14.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_support_title),
                // A weight step above the screen's other section titles rather than a size
                // step above them. The fill and the badge are what make this card loud;
                // 23 sp here would buy very little of that and would wrap "Support Flick"
                // onto two nearly-solid lines on a 360 dp frame at any raised font scale.
                style = FlickText.titleMediumEmphasized.copy(color = colors.onSpark),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.settings_support_summary),
                style = FlickText.bodyMedium.copy(color = colors.onSpark.copy(alpha = 0.82f)),
            )
        }
        Spacer(Modifier.width(10.dp))
        Icon(
            imageVector = FlickIcons.ChevronRight,
            contentDescription = null,
            tint = colors.onSpark.copy(alpha = 0.72f),
            modifier = Modifier.size(24.dp),
        )
    }
}

/**
 * The mark on a disc rather than loose on the fill: `onSpark` is a dark ground in every set
 * — deep brown under Light and Dark, near-black navy under Cinematic — and it is what gives
 * the glyph an edge on the cinematic card, where the fill is nearly white.
 *
 * The heart is a fixed [Spark] rather than the scheme's own accent token, which is the one
 * place this card steps outside its palette and does it deliberately. `spark` is amber in
 * Light and Dark and BLUE in the cinematic set, where `primary` has taken the warm end;
 * tinting from it would recolour this heart on one theme only. A mark that is the card's
 * single warm note cannot be warm on two screens out of three, and the ground it stands on
 * is dark in every set, so a constant is safe here in a way it would not be on the fill.
 */
@Composable
private fun SupportBadge() {
    val colors = LocalFlickColors.current
    Box(
        modifier = Modifier
            .size(SupportBadgeSize)
            .clip(CircleShape)
            .background(colors.onSpark),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = FlickIcons.Heart,
            // The title beside it already names the card; a second description of the same
            // thing is one more stop between a screen reader and the row's purpose.
            contentDescription = null,
            tint = Spark,
            modifier = Modifier.size(SupportHeartSize),
        )
    }
}

@Composable
internal fun VideoNamesSection(simplified: Boolean, onSelect: (Boolean) -> Unit) {
    SwitchRow(
        title = stringResource(R.string.settings_video_names_title),
        summary = stringResource(R.string.settings_video_names_summary),
        checked = simplified,
        onSelect = onSelect,
    )
}

/**
 * The TMDB credit sits under the switch rather than on a credits page this app does not
 * have: TMDB's terms ask for their logo and notice wherever the app names its sources, and
 * this row is the only place Flick does.
 */
@Composable
internal fun FilmPostersSection(enabled: Boolean, onSelect: (Boolean) -> Unit) {
    val colors = LocalFlickColors.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SwitchRow(
            title = stringResource(R.string.settings_film_posters_title),
            summary = stringResource(R.string.settings_film_posters_summary),
            checked = enabled,
            onSelect = onSelect,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(R.drawable.tmdb_logo),
                contentDescription = stringResource(R.string.settings_film_posters_tmdb),
                modifier = Modifier.height(12.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.settings_film_posters_notice),
                style = FlickText.bodyMedium.copy(fontSize = 11.sp, color = colors.onSurfaceDim),
            )
        }
    }
}

@Composable
internal fun TvLibrarySection(
    enabled: Boolean,
    onSelect: (Boolean) -> Unit,
    connectMode: TvConnectMode,
    onSelectConnectMode: (TvConnectMode) -> Unit,
    batteryExempt: Boolean,
    onRequestBatteryExemption: () -> Unit,
) {
    val colors = LocalFlickColors.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SwitchRow(
            title = stringResource(R.string.settings_tv_library_title),
            summary = stringResource(R.string.settings_tv_library_summary),
            checked = enabled,
            onSelect = onSelect,
        )
        if (enabled) {
            ConnectModeChoice(selected = connectMode, onSelect = onSelectConnectMode)
            Text(
                text = stringResource(R.string.settings_tv_library_wake),
                style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            )
            if (!batteryExempt) {
                FilledTonalButton(
                    onClick = onRequestBatteryExemption,
                    shapes = ButtonDefaults.shapes(shape = PillMorphShape, pressedShape = PressedPillShape),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.primaryContainer,
                        contentColor = colors.onPrimaryContainer,
                    ),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(text = stringResource(R.string.advisory_battery_primary), style = FlickText.labelMedium)
                }
            }
        }
    }
}

@Composable
internal fun SwitchRow(title: String, summary: String, checked: Boolean, onSelect: (Boolean) -> Unit) {
    val colors = LocalFlickColors.current
    val spoken = stringResource(R.string.settings_video_names_a11y, title, summary)
    val state = stringResource(
        if (checked) R.string.settings_video_names_on else R.string.settings_video_names_off,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = spoken
                stateDescription = state
            }
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onSelect,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = FlickText.titleMedium.copy(color = colors.onSurface))
            Text(
                text = summary,
                style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            )
        }
        Spacer(Modifier.width(16.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

/**
 * Below the advisories, not above them: the line under the heading is a claim about the
 * cards, and each of those names a condition that is costing the user quality right now.
 * Appearance answers nothing and blocks nothing, so it takes the seat after them.
 *
 * No container of its own. The advisory cards already carry this screen's one containment
 * gesture, and a second tinted box competing with them would read as a third advisory.
 */
@Composable
private fun AppearanceSection(preference: ThemePreference, onSelect: (ThemePreference) -> Unit) {
    val colors = LocalFlickColors.current
    // The title carries the live value for TalkBack. Each segment announces its own
    // selected state, but a reader arriving at the section wants the answer once, up
    // front, without walking all three.
    val spoken = stringResource(R.string.settings_theme_a11y, stringResource(labelOf(preference)))
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.settings_appearance_title),
                style = FlickText.titleMedium.copy(color = colors.onSurface),
                modifier = Modifier.semantics { contentDescription = spoken },
            )
            Text(
                text = stringResource(R.string.settings_appearance_summary),
                style = FlickText.bodyMedium.copy(color = colors.onSurfaceDim),
            )
        }
        ThemeChoice(selected = preference, onSelect = onSelect)
        // onSurfaceDim rather than the fainter caption ink: this sentence is the only
        // warning a Light user gets that the remote will still be dark, so it has to
        // clear the 4.5:1 floor for body copy — InkFaint reaches 3.9:1 on the pale
        // canvas, onSurfaceDim reaches 6.3:1.
        Text(
            text = stringResource(R.string.settings_theme_note),
            style = FlickText.bodySmall.copy(color = colors.onSurfaceDim),
        )
    }
}

/**
 * The three options as a connected button group — Material Expressive's own answer for a
 * handful of mutually exclusive choices, and the same `ButtonGroup` the remote's transport
 * is built from.
 */
@Composable
private fun ThemeChoice(selected: ThemePreference, onSelect: (ThemePreference) -> Unit) {
    SegmentedChoice(
        options = ThemePreference.entries,
        selected = selected,
        label = { labelOf(it) },
        onSelect = onSelect,
    )
}

/**
 * "When your TV opens Flick", under the library switch it only means anything with. Its own
 * label rather than a SwitchRow: both answers are ways of connecting, not on and off.
 */
@Composable
private fun ConnectModeChoice(selected: TvConnectMode, onSelect: (TvConnectMode) -> Unit) {
    val colors = LocalFlickColors.current
    val title = stringResource(R.string.settings_tv_connect_title)
    val spoken = stringResource(R.string.settings_tv_connect_a11y, title, stringResource(connectModeLabel(selected)))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = FlickText.bodyMedium.copy(color = colors.onSurface),
            modifier = Modifier.semantics { contentDescription = spoken },
        )
        SegmentedChoice(
            options = TvConnectMode.entries,
            selected = selected,
            label = { connectModeLabel(it) },
            onSelect = onSelect,
        )
    }
}

/**
 * [ToggleButton] is a toggle rather than a radio, so a tap on the segment that is already
 * lit arrives as `false`. Dropping it is what keeps the group from landing on no choice at
 * all, and it also means the haptic only fires when something actually moved.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun <T> SegmentedChoice(
    options: List<T>,
    selected: T,
    label: (T) -> Int,
    onSelect: (T) -> Unit,
) {
    val haptics = rememberFlickTouchHaptics()
    // One source per segment, held for the life of the control: the group reads the
    // press off it to widen that segment and squeeze its neighbours, and a fresh
    // instance per recomposition would leave the squeeze with nothing to follow.
    val sources = remember(options.size) { List(options.size) { MutableInteractionSource() } }
    ButtonGroup(
        // A few fixed options that are the whole preference. There is nothing to overflow
        // into a menu, and a choice the user cannot see offered is not a choice.
        overflowIndicator = {},
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        options.forEachIndexed { index, option ->
            val source = sources[index]
            customItem(
                buttonGroupContent = {
                    ToggleButton(
                        checked = option == selected,
                        onCheckedChange = { checked ->
                            if (checked) {
                                haptics.toggle(true)
                                onSelect(option)
                            }
                        },
                        shapes = when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        // Tighter than the Material default because a third of a 360 dp
                        // screen has to hold "Match system": the segment spends its width
                        // on the label rather than on air beside it.
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 14.dp),
                        interactionSource = source,
                        modifier = Modifier
                            .weight(1f)
                            .animateWidth(source)
                            .heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = stringResource(label(option)),
                            style = FlickText.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                menuContent = {},
            )
        }
    }
}

@StringRes
private fun labelOf(preference: ThemePreference): Int = when (preference) {
    ThemePreference.SYSTEM -> R.string.settings_theme_system
    ThemePreference.LIGHT -> R.string.settings_theme_light
    ThemePreference.DARK -> R.string.settings_theme_dark
}

@StringRes
private fun connectModeLabel(mode: TvConnectMode): Int = when (mode) {
    TvConnectMode.ASK -> R.string.settings_tv_connect_ask
    TvConnectMode.AUTO -> R.string.settings_tv_connect_auto
}

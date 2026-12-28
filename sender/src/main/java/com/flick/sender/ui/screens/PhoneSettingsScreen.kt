package com.flick.sender.ui.screens

import android.os.Build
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
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flick.sender.BuildConfig
import com.flick.sender.R
import com.flick.sender.library.TvConnectMode
import com.flick.sender.library.TvWakeStatus
import com.flick.sender.net.FilmPosters
import com.flick.sender.net.FlickController
import com.flick.sender.ui.components.LocalNavMetrics
import com.flick.sender.ui.components.navBottomClearance
import com.flick.sender.ui.theme.FlickIcons
import com.flick.sender.ui.theme.FlickText
import com.flick.sender.ui.theme.FlickCorners
import com.flick.sender.ui.theme.LocalFlickColors
import com.flick.sender.ui.theme.Spark
import com.flick.sender.ui.theme.ThemePreference
import com.flick.sender.ui.theme.flickRipple
import com.flick.sender.ui.theme.pressScale
import com.flick.sender.ui.theme.rememberFlickTouchHaptics
import com.flick.sender.util.ReportUiError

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
    onOpenAppSettings: () -> Unit,
) {
    val colors = LocalFlickColors.current
    val castingItem by controller.castingItem.collectAsState()
    val simplifiedVideoNames by controller.simplifiedVideoNames.collectAsState()
    val filmPosters by controller.filmPosters.collectAsState()
    val tvLibrary by controller.tvLibraryEnabled.collectAsState()
    val tvConnectMode by controller.tvConnectMode.collectAsState()
    val tvUpdate by controller.tvUpdateState.collectAsState()
    val tvSetup by controller.tvSetupState.collectAsState()
    val selfUpdate = if (BuildConfig.SELF_UPDATE) controller.selfUpdate else null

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

    val selfUpdateState = selfUpdate?.state?.collectAsState()?.value
    if (selfUpdate != null) SelfUpdateResumeWatcher(selfUpdate)
    // Samsung puts apps to sleep on its own list, apart from Android's battery optimisation.
    val samsung = remember { Build.MANUFACTURER.equals("samsung", ignoreCase = true) }
    val tvRowsShown = !tvUpdate.hidden

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = bottomClearance),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Text(
            text = stringResource(R.string.settings_heading),
            style = FlickText.displayLarge.copy(color = colors.onSurface),
            modifier = Modifier.semantics { heading() },
        )
        Advisories(
            batteryExempt = batteryExempt,
            notificationsGranted = notificationsGranted,
            tvLibraryEnabled = tvLibrary,
            onOpenWifiSettings = onOpenWifiSettings,
            onRequestBatteryExemption = onRequestBatteryExemption,
            onOpenNotificationSettings = onOpenNotificationSettings,
        )
        SettingsGroup(title = stringResource(R.string.settings_group_library)) {
            row("names") {
                VideoNamesSection(simplified = simplifiedVideoNames, onSelect = controller::selectSimplifiedVideoNames)
            }
            if (FilmPosters.available) {
                row("posters") { FilmPostersSection(enabled = filmPosters, onSelect = controller::selectFilmPosters) }
            } else {
                // Said, not hidden: a build with no key and none stored draws no art anywhere,
                // and a missing row gave no hint why.
                row("posters") {
                    SettingsNoteRow(
                        title = stringResource(R.string.settings_film_posters_title),
                        summary = stringResource(R.string.settings_film_posters_no_key),
                    )
                }
            }
        }
        SettingsGroup(title = stringResource(R.string.settings_group_tv)) {
            row("library") {
                TvLibrarySection(
                    enabled = tvLibrary,
                    onSelect = controller::selectTvLibrary,
                    connectMode = tvConnectMode,
                    onSelectConnectMode = controller::selectTvConnectMode,
                    showSamsungNote = samsung,
                )
            }
            if (tvRowsShown) {
                row("wake") {
                    TvWakeRow(
                        controller = controller,
                        batteryExempt = batteryExempt,
                        onRequestBatteryExemption = onRequestBatteryExemption,
                        onOpenAppSettings = onOpenAppSettings,
                    )
                }
            }
            if (tvRowsShown && tvSetup.available) {
                row("setup") {
                    SettingsNavRow(
                        title = stringResource(R.string.tv_setup_entry_title),
                        summary = stringResource(
                            if (tvSetup.running) R.string.tv_setup_entry_running else R.string.tv_setup_entry_summary,
                        ),
                        onClick = controller::openTvSetup,
                    )
                }
            }
        }
        SettingsGroup(title = stringResource(R.string.settings_group_updates)) {
            if (selfUpdate != null && selfUpdateState != null) {
                row("phone") { PhoneUpdateRow(selfUpdateState, selfUpdate) }
                if (installPermissionRowShown(selfUpdateState)) row("allow") { InstallPermissionRow() }
            }
            if (tvRowsShown) {
                row("tv") {
                    TvUpdateSection(
                        state = tvUpdate,
                        onUpdate = controller::updateTv,
                        onCancel = controller::cancelTvUpdate,
                        onOpenSetup = if (tvSetup.available) controller::openTvSetup else null,
                    )
                }
            }
            if (selfUpdate != null && selfUpdateState != null) {
                row("auto") { AutoInstallRow(selfUpdateState, selfUpdate) }
                row("check") { CheckForUpdatesRow(selfUpdateState, selfUpdate) }
            }
        }
        AppearanceSection(preference = themePreference, onSelect = onSelectTheme)
        if (supportAvailable) {
            SupportFlickSection(onOpen = onOpenSupport)
        }
        SettingsGroup(title = stringResource(R.string.settings_group_about)) {
            row("diagnostics") {
                SettingsNavRow(
                    title = stringResource(R.string.diagnostics_title),
                    summary = stringResource(R.string.settings_diagnostics_summary),
                    onClick = { controller.toggleDiagnostics(true) },
                )
            }
            if (FilmPosters.available) row("tmdb") { TmdbCredit() }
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
        modifier = Modifier.settingsRow(),
    )
}

@Composable
internal fun FilmPostersSection(enabled: Boolean, onSelect: (Boolean) -> Unit) {
    SwitchRow(
        title = stringResource(R.string.settings_film_posters_title),
        summary = stringResource(R.string.settings_film_posters_summary),
        checked = enabled,
        onSelect = onSelect,
        modifier = Modifier.settingsRow(),
    )
}

/**
 * TMDB's terms ask for their logo and this notice in the app's About or Credits section,
 * which in Flick is the foot of Settings.
 */
@Composable
private fun TmdbCredit() {
    val colors = LocalFlickColors.current
    Row(
        modifier = Modifier.fillMaxWidth().settingsRow(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painter = painterResource(R.drawable.tmdb_logo),
            contentDescription = stringResource(R.string.settings_film_posters_tmdb),
            modifier = Modifier.height(12.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = stringResource(R.string.settings_film_posters_notice),
            style = FlickText.bodySmall.copy(color = colors.onSurfaceDim),
        )
    }
}

/**
 * Whether the TV can wake this phone, or the one thing stopping it with its fix one tap away.
 * Everything it reads can change in system settings, so it is read again on every resume.
 */
@Composable
private fun TvWakeRow(
    controller: FlickController,
    batteryExempt: Boolean,
    onRequestBatteryExemption: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    val context = LocalContext.current
    // Read so the row recomposes when either changes; the status itself reads them again.
    controller.tvLibraryEnabled.collectAsState().value
    controller.mediaAccess.collectAsState().value
    var restricted by remember { mutableStateOf(appRestricted(context)) }
    var resumes by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                restricted = appRestricted(context)
                resumes++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val status = remember(resumes, batteryExempt, restricted, controller.tvLibraryEnabled.value, controller.mediaAccess.value) {
        controller.tvWakeStatus(batteryExempt, restricted)
    }
    val title = stringResource(R.string.settings_tv_wake_title)
    ReportUiError(
        where = "settings",
        what = when (status) {
            TvWakeStatus.LIBRARY_OFF -> R.string.settings_tv_wake_library_off
            TvWakeStatus.MEDIA_ACCESS -> R.string.settings_tv_wake_media
            TvWakeStatus.BATTERY -> R.string.settings_tv_wake_battery
            TvWakeStatus.RESTRICTED -> R.string.settings_tv_wake_restricted
            TvWakeStatus.NOT_LISTENING -> R.string.settings_tv_wake_not_listening
            else -> null
        },
        cause = status,
    )
    val summary = stringResource(
        when (status) {
            TvWakeStatus.READY -> R.string.settings_tv_wake_ready
            TvWakeStatus.LIBRARY_OFF -> R.string.settings_tv_wake_library_off
            TvWakeStatus.NO_TV -> R.string.settings_tv_wake_no_tv
            TvWakeStatus.MEDIA_ACCESS -> R.string.settings_tv_wake_media
            TvWakeStatus.BATTERY -> R.string.settings_tv_wake_battery
            TvWakeStatus.RESTRICTED -> R.string.settings_tv_wake_restricted
            TvWakeStatus.ON_LEAVE -> R.string.settings_tv_wake_on_leave
            TvWakeStatus.AWAY -> R.string.settings_tv_wake_away
            TvWakeStatus.NOT_LISTENING -> R.string.settings_tv_wake_not_listening
        },
    )
    val fix: (() -> Unit)? = when (status) {
        TvWakeStatus.READY, TvWakeStatus.NO_TV, TvWakeStatus.ON_LEAVE, TvWakeStatus.AWAY,
        TvWakeStatus.NOT_LISTENING -> null
        TvWakeStatus.LIBRARY_OFF -> { { controller.selectTvLibrary(true) } }
        TvWakeStatus.MEDIA_ACCESS, TvWakeStatus.RESTRICTED -> onOpenAppSettings
        TvWakeStatus.BATTERY -> onRequestBatteryExemption
    }
    if (fix == null) SettingsNoteRow(title = title, summary = summary)
    else SettingsNavRow(title = title, summary = summary, onClick = fix)
}

/** Android's restricted standby bucket (API 30+), where background starts and alarms are held back. */
private fun appRestricted(context: android.content.Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
    return runCatching {
        context.getSystemService(android.app.usage.UsageStatsManager::class.java)?.appStandbyBucket ==
            android.app.usage.UsageStatsManager.STANDBY_BUCKET_RESTRICTED
    }.getOrDefault(false)
}

/**
 * The battery side of the TV waking Flick lives in the battery advisory, which names it while
 * this switch is on. [showSamsungNote] adds the step Samsung needs on top of that, which
 * Android cannot report and so cannot be asked about only when it is missing.
 */
@Composable
internal fun TvLibrarySection(
    enabled: Boolean,
    onSelect: (Boolean) -> Unit,
    connectMode: TvConnectMode,
    onSelectConnectMode: (TvConnectMode) -> Unit,
    showSamsungNote: Boolean,
) {
    val colors = LocalFlickColors.current
    Column {
        SwitchRow(
            title = stringResource(R.string.settings_tv_library_title),
            summary = stringResource(R.string.settings_tv_library_summary),
            checked = enabled,
            onSelect = onSelect,
            modifier = Modifier.settingsRow(),
        )
        if (enabled) {
            Column(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ConnectModeChoice(selected = connectMode, onSelect = onSelectConnectMode)
                if (showSamsungNote) {
                    Text(
                        text = stringResource(R.string.settings_tv_library_samsung),
                        style = FlickText.bodySmall.copy(color = colors.onSurfaceDim),
                    )
                }
            }
        }
    }
}

@Composable
internal fun SwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    onSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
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
            )
            // After the toggle, so padding a caller adds stays inside the touch target.
            .then(modifier),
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
 * No card of its own: one control needs no rows around it, and the group title above it
 * already carries the live value for TalkBack.
 */
@Composable
private fun AppearanceSection(preference: ThemePreference, onSelect: (ThemePreference) -> Unit) {
    val colors = LocalFlickColors.current
    // The title carries the live value for TalkBack. Each segment announces its own
    // selected state, but a reader arriving at the section wants the answer once, up
    // front, without walking all three.
    val spoken = stringResource(R.string.settings_theme_a11y, stringResource(labelOf(preference)))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsGroupTitle(title = stringResource(R.string.settings_appearance_title), spoken = spoken)
        ThemeChoice(selected = preference, onSelect = onSelect)
        // onSurfaceDim rather than the fainter caption ink: this sentence is the only
        // warning a Light user gets that the remote will still be dark, so it has to
        // clear the 4.5:1 floor for body copy — InkFaint reaches 3.9:1 on the pale
        // canvas, onSurfaceDim reaches 6.3:1.
        Text(
            text = stringResource(R.string.settings_theme_note),
            style = FlickText.bodySmall.copy(color = colors.onSurfaceDim),
            modifier = Modifier.padding(horizontal = 4.dp),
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

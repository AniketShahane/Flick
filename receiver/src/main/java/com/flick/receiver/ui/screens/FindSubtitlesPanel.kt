package com.flick.receiver.ui.screens

import com.flick.receiver.util.LogUiError
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.flick.receiver.R
import com.flick.receiver.net.OnlineSubtitleFailure
import com.flick.receiver.net.OnlineSubtitleLanguage
import com.flick.receiver.net.OnlineSubtitleResult
import com.flick.receiver.subtitles.OnlineSubtitlePhase
import com.flick.receiver.subtitles.OnlineSubtitleState
import com.flick.receiver.ui.components.CrossfadeIcon
import com.flick.receiver.ui.components.FlickTvIconButton
import com.flick.receiver.ui.components.FlickTvRow
import com.flick.receiver.ui.components.FocusBeaconHost
import com.flick.receiver.ui.components.GlassPanel
import com.flick.receiver.ui.components.GlassPanelTone
import com.flick.receiver.ui.components.InkText
import com.flick.receiver.ui.components.landTvFocus
import com.flick.receiver.ui.theme.FlickColor
import com.flick.receiver.ui.theme.FlickDimens
import com.flick.receiver.ui.theme.FlickIcons
import com.flick.receiver.ui.theme.FlickShape
import com.flick.receiver.ui.theme.FlickSpace
import com.flick.receiver.ui.theme.FlickType
import java.util.Locale

/**
 * Wide enough for a release file name to break over two lines rather than ellipsize
 * after its title: `Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.Atmos.srt` at 16 sp bold
 * needs about 420 dp on one line.
 */
val FindSubtitlesPanelWidth: Dp = 448.dp

/**
 * Inset for the reason [SubtitlesPanelWidth]'s neighbour gives, solved for this
 * width: the scroll box is 414 dp, so `(207 + 5.5 − b) × 1.06 ≤ 207` needs b ≥ 17.2 dp.
 */
private val FindRingBleed: Dp = 19.dp

/**
 * Find subtitles (tv-subtitle-search.md §5, receiver-expressive-spec.md §5.4.1): the
 * phone's OpenSubtitles results for the film being cast, picked with the remote.
 *
 * Focus enters on the first result when there are results, else on the language row,
 * which is always there. The language row opens an in-panel list; Back there closes
 * the list, and Back anywhere else (or the close key) calls [onDismiss], which returns
 * to the Subtitles panel. While a download runs every other pick is ignored.
 */
@Composable
fun FindSubtitlesPanel(
    state: OnlineSubtitleState,
    onChooseLanguage: (String) -> Unit,
    onPick: (String) -> Unit,
    onRetry: () -> Unit,
    onAttached: () -> Unit,
    onDismiss: () -> Unit,
    /** Changes for every open, including a reopen while an exit is retained. */
    entryKey: Int = 0,
    modifier: Modifier = Modifier,
) {
    var languageListOpen by remember { mutableStateOf(false) }
    // Bumped whenever the list opens or closes, so focus re-enters the view shown.
    var viewKey by remember { mutableIntStateOf(0) }
    val closeFocus = remember { FocusRequester() }
    val languageFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val resultFocus = remember { mutableMapOf<String, FocusRequester>() }
    val languageItemFocus = remember { mutableMapOf<String, FocusRequester>() }
    val entered = remember { mutableStateOf(false) }

    val phase = state.phase
    val downloadingId = (phase as? OnlineSubtitlePhase.Downloading)?.id
    val showResults = phase is OnlineSubtitlePhase.Results ||
        phase is OnlineSubtitlePhase.Downloading ||
        (phase is OnlineSubtitlePhase.Failed && phase.duringFetch)
    val results = if (showResults) state.results else emptyList()
    val retryShown = phase is OnlineSubtitlePhase.Failed && !phase.duringFetch && retryable(phase.reason)
    val currentCode = state.searchedLanguage ?: state.language

    LaunchedEffect(phase) {
        if (phase is OnlineSubtitlePhase.Attached) onAttached()
    }

    val firstResultFocus = results.firstOrNull()?.let { resultFocus.getOrPut(it.id) { FocusRequester() } }
    val resultIds = results.map { it.id }
    val rowFocus = remember { FindRowFocus() }
    LaunchedEffect(entryKey, viewKey) {
        rowFocus.parked = false
        entered.value = false
        if (languageListOpen) {
            val chosen = state.languages.firstOrNull { it.code.equals(currentCode, ignoreCase = true) }
                ?: state.languages.firstOrNull()
            val target = chosen?.let { languageItemFocus.getOrPut(it.code) { FocusRequester() } } ?: closeFocus
            landTvFocus(target, closeFocus) { entered.value }
        } else {
            landTvFocus(firstResultFocus ?: languageFocus, languageFocus) { entered.value }
        }
    }

    // Try again and a result row both vanish under the viewer when a search starts
    // (an OK on Try again, the re-search after an `unknown_id` fetch). Compose then
    // parks focus on whatever is left, the close key in the playback chrome, where one
    // more OK leaves the panel. As in SubtitlesPanel, the answer to "was the focused
    // row taken away" exists only during the composition that drops it.
    val displaced = !languageListOpen && rowFocus.displacedBy(retryShown, resultIds)
    LaunchedEffect(retryShown, resultIds) {
        if (languageListOpen) return@LaunchedEffect
        val promote = firstResultFocus
        when {
            displaced -> {
                landTvFocus(languageFocus, languageFocus) { rowFocus.current == FindLanguageChoice }
                // Set after the landing: Compose's own move onto the close key reports
                // first, and must not read as the viewer walking away.
                rowFocus.parked = true
            }
            rowFocus.parked && promote != null -> {
                rowFocus.parked = false
                landTvFocus(promote, languageFocus) { rowFocus.current is FindResultChoice }
            }
        }
    }

    fun closeLanguageList() {
        languageListOpen = false
        viewKey++
    }

    FocusBeaconHost(modifier = modifier) {
        GlassPanel(
            modifier = Modifier
                .width(FindSubtitlesPanelWidth)
                .onFocusChanged { entered.value = it.hasFocus }
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Back) {
                        if (languageListOpen) closeLanguageList() else onDismiss()
                        true
                    } else {
                        false
                    }
                },
            shape = FlickShape.Xl,
            tone = GlassPanelTone.Panel,
            contentPadding = PaddingValues(horizontal = 17.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(FlickSpace.Sm),
            animateEntrance = false,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(
                        if (languageListOpen) R.string.find_subtitles_languages_title else R.string.find_subtitles_title,
                    ),
                    style = FlickType.display(sizeSp = 22),
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FlickTvIconButton(
                    imageVector = FlickIcons.Close,
                    contentDescription = stringResource(R.string.find_subtitles_close),
                    onClick = { if (languageListOpen) closeLanguageList() else onDismiss() },
                    modifier = Modifier.reportFindFocus(rowFocus, FindCloseChoice),
                    focusRequester = closeFocus,
                )
            }

            if (languageListOpen) {
                LanguageList(
                    languages = state.languages,
                    currentCode = currentCode,
                    focusFor = { code -> languageItemFocus.getOrPut(code) { FocusRequester() } },
                    rowFocus = rowFocus,
                    onChoose = { code ->
                        closeLanguageList()
                        onChooseLanguage(code)
                    },
                )
            } else {
                LanguageRow(
                    name = state.languageName ?: displayLanguage(state.language),
                    focusRequester = languageFocus,
                    rowFocus = rowFocus,
                    downFocusRequester = when {
                        retryShown -> retryFocus
                        firstResultFocus != null -> firstResultFocus
                        else -> FocusRequester.Cancel
                    },
                    onClick = {
                        if (state.languages.isNotEmpty() && downloadingId == null) {
                            languageListOpen = true
                            viewKey++
                        }
                    },
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(FlickSpace.Xs),
                ) {
                    Spacer(Modifier.height(FlickSpace.Xs))
                    statusLine(state)?.let { line ->
                        InkText(
                            text = line,
                            style = FlickType.body(sizeSp = 16),
                            color = FlickColor.OnSurfaceDim,
                            modifier = Modifier.padding(horizontal = FindRingBleed + 12.dp),
                        )
                    }
                    if (retryShown) {
                        PlainRow(
                            label = stringResource(R.string.find_subtitles_try_again),
                            focusRequester = retryFocus,
                            upFocusRequester = languageFocus,
                            downFocusRequester = FocusRequester.Cancel,
                            onClick = onRetry,
                            modifier = Modifier.reportFindFocus(rowFocus, FindRetryChoice),
                        )
                    }
                    results.forEachIndexed { index, result ->
                        key(result.id) {
                            ResultRow(
                                result = result,
                                downloading = result.id == downloadingId,
                                focusRequester = resultFocus.getOrPut(result.id) { FocusRequester() },
                                upFocusRequester = results.getOrNull(index - 1)
                                    ?.let { resultFocus.getOrPut(it.id) { FocusRequester() } }
                                    ?: languageFocus,
                                downFocusRequester = results.getOrNull(index + 1)
                                    ?.let { resultFocus.getOrPut(it.id) { FocusRequester() } }
                                    ?: FocusRequester.Cancel,
                                onClick = { if (downloadingId == null) onPick(result.id) },
                                modifier = Modifier.reportFindFocus(rowFocus, FindResultChoice(result.id)),
                            )
                        }
                    }
                    Spacer(Modifier.height(FlickSpace.Xs))
                }
            }
        }
    }
}

/** Whether Try again can help: the phone or OpenSubtitles may answer differently later. */
internal fun retryable(reason: OnlineSubtitleFailure): Boolean = when (reason) {
    OnlineSubtitleFailure.PhoneTooOld,
    OnlineSubtitleFailure.NoKey,
    OnlineSubtitleFailure.BadKey,
    -> false
    else -> true
}

@StringRes
internal fun failureSentence(reason: OnlineSubtitleFailure): Int = when (reason) {
    OnlineSubtitleFailure.PhoneTooOld -> R.string.find_subtitles_error_phone_too_old
    OnlineSubtitleFailure.Unreachable -> R.string.find_subtitles_error_unreachable
    OnlineSubtitleFailure.NoKey -> R.string.find_subtitles_error_no_key
    OnlineSubtitleFailure.Offline -> R.string.find_subtitles_error_offline
    OnlineSubtitleFailure.BadKey -> R.string.find_subtitles_error_bad_key
    OnlineSubtitleFailure.Rate -> R.string.find_subtitles_error_rate
    OnlineSubtitleFailure.Quota -> R.string.find_subtitles_error_quota
    OnlineSubtitleFailure.Link -> R.string.find_subtitles_error_link
    OnlineSubtitleFailure.TooLarge -> R.string.find_subtitles_error_too_large
    OnlineSubtitleFailure.NotSaved -> R.string.find_subtitles_error_not_saved
    OnlineSubtitleFailure.Unreadable -> R.string.find_subtitles_error_unreadable
    OnlineSubtitleFailure.Busy -> R.string.find_subtitles_error_busy
    OnlineSubtitleFailure.Stale -> R.string.find_subtitles_error_stale
    OnlineSubtitleFailure.UnknownId,
    OnlineSubtitleFailure.Unavailable,
    -> R.string.find_subtitles_error_unavailable
}

/** `182K`, `1.2M`: the count is a hint of popularity, not a figure to read exactly. */
internal fun compactCount(count: Long): String = when {
    count < 1_000 -> count.toString()
    count < 1_000_000 -> "${count / 1_000}K"
    else -> {
        val tenths = count / 100_000
        if (tenths % 10 == 0L || tenths >= 100) "${tenths / 10}M" else "${tenths / 10}.${tenths % 10}M"
    }
}

@Composable
private fun statusLine(state: OnlineSubtitleState): String? = when (val phase = state.phase) {
    OnlineSubtitlePhase.Idle, OnlineSubtitlePhase.Searching -> stringResource(R.string.find_subtitles_searching)
    OnlineSubtitlePhase.Results -> if (state.results.isEmpty()) {
        state.languageName?.let { stringResource(R.string.find_subtitles_none, it) }
            ?: stringResource(R.string.find_subtitles_none_plain)
    } else {
        null
    }
    is OnlineSubtitlePhase.Failed -> {
        LogUiError(where = "find_subtitles", what = failureSentence(phase.reason), cause = phase.reason.name)
        stringResource(failureSentence(phase.reason))
    }
    is OnlineSubtitlePhase.Downloading, is OnlineSubtitlePhase.Attached -> null
}

/** The TV's own name for a tag, until the phone has named its languages. */
private fun displayLanguage(tag: String): String {
    val locale = Locale.forLanguageTag(tag)
    val name = locale.getDisplayLanguage(locale)
    return if (name.isNullOrBlank()) tag else name.replaceFirstChar { it.titlecase(locale) }
}

/** `IN SYNC · TRUSTED · DUNE: PART TWO 2024 · 182K DOWNLOADS`; unknown parts drop out. */
@Composable
internal fun resultMeta(result: OnlineSubtitleResult): String? {
    val resources = LocalContext.current.resources
    val parts = buildList {
        if (result.match) add(resources.getString(R.string.find_subtitles_meta_match))
        if (result.trusted) add(resources.getString(R.string.find_subtitles_meta_trusted))
        if (result.sdh) add(resources.getString(R.string.find_subtitles_meta_sdh))
        if (result.forced) add(resources.getString(R.string.find_subtitles_meta_forced))
        if (result.machine) add(resources.getString(R.string.find_subtitles_meta_machine))
        val season = result.season
        val episode = result.episode
        if (season != null && episode != null) {
            add(resources.getString(R.string.find_subtitles_meta_episode, season, episode))
        } else {
            listOfNotNull(result.work?.uppercase(Locale.ROOT), result.year?.toString())
                .joinToString(" ")
                .takeIf(String::isNotEmpty)
                ?.let(::add)
        }
        result.downloads?.let { add(resources.getString(R.string.find_subtitles_meta_downloads, compactCount(it))) }
    }
    return parts.reduceOrNull { a, b -> resources.getString(R.string.subtitles_track_meta, a, b) }
}

@Composable
private fun LanguageRow(
    name: String,
    focusRequester: FocusRequester,
    rowFocus: FindRowFocus,
    downFocusRequester: FocusRequester,
    onClick: () -> Unit,
) {
    FlickTvRow(
        onClick = onClick,
        modifier = Modifier
            .reportFindFocus(rowFocus, FindLanguageChoice)
            .focusProperties { down = downFocusRequester }
            .fillMaxWidth()
            .padding(horizontal = FindRingBleed),
        focusRequester = focusRequester,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(FlickSpace.Sm),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            InkText(
                text = stringResource(R.string.find_subtitles_language_label),
                style = FlickType.monoEyebrow(trackingEm = 0.18f),
                color = FlickColor.OnPanelLabel,
                maxLines = 1,
            )
            InkText(
                text = name,
                style = FlickType.body(sizeSp = 16, weight = FontWeight.Bold),
                color = FlickColor.OnChrome,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ColumnScope.LanguageList(
    languages: List<OnlineSubtitleLanguage>,
    currentCode: String,
    focusFor: (String) -> FocusRequester,
    rowFocus: FindRowFocus,
    onChoose: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f, fill = false)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(FlickSpace.Xs),
    ) {
        Spacer(Modifier.height(FlickSpace.Xs))
        languages.forEachIndexed { index, language ->
            key(language.code) {
                val selected = language.code.equals(currentCode, ignoreCase = true)
                FlickTvRow(
                    onClick = { onChoose(language.code) },
                    modifier = Modifier
                        .reportFindFocus(rowFocus, FindListChoice)
                        .focusProperties {
                            if (index == languages.lastIndex) down = FocusRequester.Cancel
                        }
                        .fillMaxWidth()
                        .padding(horizontal = FindRingBleed),
                    focusRequester = focusFor(language.code),
                    selected = selected,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(FlickSpace.Sm),
                ) {
                    CrossfadeIcon(
                        on = selected,
                        onVector = FlickIcons.CheckCircle,
                        offVector = FlickIcons.RadioButtonUnchecked,
                        onTint = FlickColor.Spark,
                        offTint = FlickColor.OnSurfaceFaint,
                        modifier = Modifier.size(FlickDimens.GlyphSmall),
                    )
                    InkText(
                        text = language.name,
                        style = FlickType.body(sizeSp = 16, weight = FontWeight.Bold),
                        color = if (selected) FlickColor.SparkLight else FlickColor.OnChrome,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.height(FlickSpace.Xs))
    }
}

@Composable
private fun PlainRow(
    label: String,
    focusRequester: FocusRequester,
    upFocusRequester: FocusRequester,
    downFocusRequester: FocusRequester,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FlickTvRow(
        onClick = onClick,
        modifier = modifier
            .focusProperties {
                up = upFocusRequester
                down = downFocusRequester
            }
            .fillMaxWidth()
            .padding(horizontal = FindRingBleed),
        focusRequester = focusRequester,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
    ) {
        InkText(
            text = label,
            style = FlickType.body(sizeSp = 16, weight = FontWeight.Bold),
            color = FlickColor.OnChrome,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ResultRow(
    result: OnlineSubtitleResult,
    downloading: Boolean,
    focusRequester: FocusRequester,
    upFocusRequester: FocusRequester,
    downFocusRequester: FocusRequester,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val meta = if (downloading) stringResource(R.string.find_subtitles_downloading) else resultMeta(result)
    FlickTvRow(
        onClick = onClick,
        modifier = modifier
            .focusProperties {
                up = upFocusRequester
                down = downFocusRequester
            }
            .fillMaxWidth()
            .padding(horizontal = FindRingBleed),
        focusRequester = focusRequester,
        selected = downloading,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            InkText(
                text = result.name,
                style = FlickType.body(sizeSp = 16, weight = FontWeight.Bold),
                color = if (downloading) FlickColor.SparkLight else FlickColor.OnChrome,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta != null) {
                InkText(
                    text = meta,
                    style = FlickType.monoEyebrow(trackingEm = 0.1f),
                    color = if (downloading) FlickColor.SparkLightDim else FlickColor.OnSurfaceFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Keys for [FindRowFocus]: each focusable row of the panel, so any walk is seen. */
private object FindCloseChoice
private object FindLanguageChoice
private object FindRetryChoice
private object FindListChoice
private data class FindResultChoice(val id: String)

/**
 * [ChoiceFocus] for this panel: which row holds focus, plus whether focus sits on the
 * language row only because its own row was taken away. Not snapshot state, for
 * [ChoiceFocus]'s reason.
 */
internal class FindRowFocus {
    private val choice = ChoiceFocus()

    val current: Any? get() = choice.current

    /**
     * Focus was moved to the language row because its row vanished, so the first
     * result may take it when results arrive. Any row the viewer focuses after that
     * clears it: a deliberate move is never overridden.
     */
    var parked = false

    fun report(key: Any, focused: Boolean) {
        choice.report(key, focused)
        if (focused && key != FindLanguageChoice) parked = false
    }

    /** True only when focus sits on Try again or a result that is no longer drawn. */
    fun displacedBy(retryShown: Boolean, resultIds: List<String>): Boolean = when (val held = current) {
        FindRetryChoice -> !retryShown
        is FindResultChoice -> held.id !in resultIds
        else -> false
    }
}

private fun Modifier.reportFindFocus(rowFocus: FindRowFocus, key: Any): Modifier =
    this.onFocusChanged { rowFocus.report(key, it.isFocused) }

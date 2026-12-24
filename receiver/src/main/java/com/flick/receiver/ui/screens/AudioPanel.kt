package com.flick.receiver.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.flick.receiver.player.AudioTrackInfo
import com.flick.receiver.player.audioTrackLanguageName
import com.flick.receiver.player.audioTrackTitle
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

/**
 * Inset on each row, for the reason [SubtitlesPanelWidth]'s neighbour gives: the
 * scroll box clips the focused row's scaled ring on the cross axis.
 */
private val AudioRingBleed: Dp = 15.dp

/**
 * The audio-track panel — the subtitles panel's sibling, at its width and with its
 * reveal, focus and dismissal rules, minus the Off row and the size selector: a film
 * always plays one of its audio tracks.
 *
 * Every row is a track Media3 reports. A track this TV cannot play stays listed —
 * dimmed, saying so, and out of the focus order — because a film whose second
 * language is DTS should say why it cannot be picked rather than look like a film
 * with one language.
 *
 * Focus enters on the playing track; with none playing, on the first track that can.
 * A pick goes through the session, so it becomes the cast's choice and reaches the
 * phone. The panel must be measured with a bounded height; the list scrolls inside it.
 */
@Composable
fun AudioPanel(
    tracks: List<AudioTrackInfo>,
    onSelectTrack: (Int) -> Unit,
    onDismiss: () -> Unit,
    /** Changes for every open, including a reopen while an exit is retained. */
    entryKey: Int = 0,
    modifier: Modifier = Modifier,
) {
    val focusByIndex = remember { mutableMapOf<Int, FocusRequester>() }
    val playable = tracks.filter { it.supported }
    val entryIndex = (tracks.firstOrNull { it.selected && it.supported } ?: playable.firstOrNull())?.index
    val closeFocus = remember { FocusRequester() }
    val entryFocus = entryIndex?.let { focusByIndex.getOrPut(it) { FocusRequester() } } ?: closeFocus
    val entered = remember { mutableStateOf(false) }
    LaunchedEffect(entryKey, entryFocus) {
        landTvFocus(entryFocus, closeFocus) { entered.value }
    }

    FocusBeaconHost(modifier = modifier) {
        GlassPanel(
            modifier = Modifier
                .width(SubtitlesPanelWidth)
                .onFocusChanged { entered.value = it.hasFocus }
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Back) {
                        onDismiss()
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
                    text = stringResource(R.string.audio_panel_title),
                    style = FlickType.display(sizeSp = 22),
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FlickTvIconButton(
                    imageVector = FlickIcons.Close,
                    contentDescription = stringResource(R.string.audio_close),
                    onClick = onDismiss,
                    focusRequester = closeFocus,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(FlickSpace.Xs),
            ) {
                Spacer(Modifier.height(FlickSpace.Xs))
                tracks.forEach { track ->
                    key(track.index) {
                        val position = playable.indexOf(track)
                        AudioTrackRow(
                            label = audioTrackRowLabel(track),
                            meta = audioTrackRowMeta(track),
                            selected = track.selected,
                            enabled = track.supported,
                            focusRequester = if (track.supported) focusByIndex.getOrPut(track.index) { FocusRequester() } else null,
                            // The last playable row is the modal's bottom edge.
                            downFocusRequester = if (track.supported && position == playable.lastIndex) FocusRequester.Cancel else null,
                            onClick = { onSelectTrack(track.index) },
                        )
                    }
                }
                Spacer(Modifier.height(FlickSpace.Xs))
            }
        }
    }
}

/** The row's headline: the language in its own script, else the container's title, else "Track N". */
@Composable
internal fun audioTrackRowLabel(track: AudioTrackInfo): String =
    audioTrackLanguageName(track.language)
        ?: audioTrackTitle(track.label)
        ?: stringResource(R.string.audio_track_fallback, track.index + 1)

/**
 * `DIRECTOR'S COMMENTARY · AAC · STEREO`: the title when the headline is the language
 * (two tracks in one language differ by it), then format and channels. Unnamed parts
 * drop out rather than print a guess. An unsupported track says only that.
 */
@Composable
internal fun audioTrackRowMeta(track: AudioTrackInfo): String? {
    if (!track.supported) return stringResource(R.string.audio_track_unsupported)
    val title = audioTrackTitle(track.label)?.takeIf { audioTrackLanguageName(track.language) != null }
    val format = audioCodecRes(track.mimeType)?.let { stringResource(it) }
    val channels = channelsChipLabel(track.channelCount)
    val resources = LocalContext.current.resources
    return listOfNotNull(title, format, channels).reduceOrNull { a, b -> resources.getString(R.string.audio_track_meta, a, b) }
}

@Composable
private fun AudioTrackRow(
    label: String,
    meta: String?,
    selected: Boolean,
    enabled: Boolean,
    focusRequester: FocusRequester?,
    downFocusRequester: FocusRequester?,
    onClick: () -> Unit,
) {
    FlickTvRow(
        onClick = onClick,
        modifier = Modifier
            .focusProperties { if (downFocusRequester != null) down = downFocusRequester }
            .fillMaxWidth()
            .padding(horizontal = AudioRingBleed),
        focusRequester = focusRequester,
        selected = selected,
        enabled = enabled,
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
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            InkText(
                text = label,
                style = FlickType.body(sizeSp = 16, weight = FontWeight.Bold),
                color = if (selected) FlickColor.SparkLight else FlickColor.OnChrome,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta != null) {
                InkText(
                    text = meta,
                    style = FlickType.monoEyebrow(trackingEm = 0.1f),
                    color = if (selected) FlickColor.SparkLightDim else FlickColor.OnSurfaceFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

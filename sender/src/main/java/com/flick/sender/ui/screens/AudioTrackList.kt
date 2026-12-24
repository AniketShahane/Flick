@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.flick.sender.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flick.sender.R
import com.flick.sender.net.AudioTrack
import com.flick.sender.ui.theme.FlickCorners
import com.flick.sender.ui.theme.FlickIcons
import com.flick.sender.ui.theme.FlickText
import com.flick.sender.ui.theme.LocalFlickColors
import com.flick.sender.ui.theme.flickRipple
import com.flick.sender.ui.theme.pressScale
import com.flick.sender.ui.theme.rememberReduceMotion

/**
 * The TV's audio tracks as a single-choice list. Stateless: what is selected is what the
 * TV last listed, and [pendingIndex] is a pick the TV has not confirmed yet — the check
 * never moves on a tap alone, because the TV is the one that has to switch.
 *
 * A track the TV cannot play is shown, dimmed and inert, rather than hidden: a viewer
 * who knows the file has a DTS track would otherwise read its absence as Flick having
 * missed it.
 */
@Composable
internal fun AudioTrackList(
    tracks: List<AudioTrack>,
    pendingIndex: Int?,
    onPick: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val words = audioTrackWords()
    val locale = LocalConfiguration.current.locales[0]
    val labels = remember(tracks, words, locale) { AudioTrackLabels.labels(tracks, words, locale) }
    Column(
        modifier.fillMaxWidth().selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tracks.forEachIndexed { position, track ->
            AudioTrackRow(
                label = labels[position],
                selected = track.selected,
                pending = pendingIndex == track.index,
                playable = track.ok,
                onClick = { onPick(track.index) },
            )
        }
    }
}

@Composable
private fun AudioTrackRow(
    label: AudioTrackLabel,
    selected: Boolean,
    pending: Boolean,
    playable: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalFlickColors.current
    val interaction = remember { MutableInteractionSource() }
    val unsupported = stringResource(R.string.audio_track_unsupported)
    val state = when {
        !playable -> unsupported
        pending -> stringResource(R.string.a11y_audio_track_switching)
        selected -> stringResource(R.string.a11y_audio_track_selected)
        else -> null
    }
    // One phrase per fact, so TalkBack pauses between "Hindi", "5.1" and the codec
    // instead of reading the dots that separate them on screen.
    val spoken = (listOf(label.title) + label.detail).joinToString(", ")
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (playable) Modifier.pressScale(interaction) else Modifier)
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(FlickCorners.statCard))
            .background(colors.fillCard)
            .selectable(
                selected = selected,
                enabled = playable,
                interactionSource = interaction,
                indication = flickRipple(colors.onSurface),
                role = Role.RadioButton,
                onClick = onClick,
            )
            // The role, selection, click and disabled state come from `selectable`; only
            // the text the row is read as is replaced.
            .clearAndSetSemantics {
                contentDescription = spoken
                state?.let { stateDescription = it }
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).alpha(if (playable) 1f else UnplayableAlpha)) {
            Text(
                label.title,
                style = FlickText.bodyMedium.copy(color = colors.onSurface),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (label.detail.isNotEmpty()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    label.detail.joinToString(" · "),
                    style = FlickText.monoSmall.copy(color = colors.onSurfaceDim),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!playable) {
                Spacer(Modifier.height(3.dp))
                Text(unsupported, style = FlickText.bodySmall.copy(color = colors.onSurfaceFaint))
            }
        }
        Spacer(Modifier.width(10.dp))
        // A fixed seat, so a row does not reflow as its mark comes and goes.
        Box(Modifier.size(MarkSize), contentAlignment = Alignment.Center) {
            when {
                pending -> PendingMark()
                selected -> Icon(
                    FlickIcons.CheckCircle,
                    contentDescription = null,
                    tint = colors.spark,
                    modifier = Modifier.size(MarkSize),
                )
            }
        }
    }
}

@Composable
private fun PendingMark() {
    val colors = LocalFlickColors.current
    if (rememberReduceMotion()) {
        // A loop never reaches an end state, so reduce motion gets the resting shape.
        Box(
            Modifier
                .size(16.dp)
                .clip(MaterialShapes.Cookie9Sided.toShape())
                .background(colors.primary),
        )
    } else {
        LoadingIndicator(modifier = Modifier.size(MarkSize), color = colors.primary)
    }
}

@Composable
private fun audioTrackWords(): AudioTrackWords {
    val track = stringResource(R.string.audio_track_number)
    val mono = stringResource(R.string.audio_track_mono)
    val stereo = stringResource(R.string.audio_track_stereo)
    val s51 = stringResource(R.string.audio_track_51)
    val s71 = stringResource(R.string.audio_track_71)
    val channels = stringResource(R.string.audio_track_channels)
    val formats = AudioFormat.entries.associateWith { stringResource(formatRes(it)) }
    return remember(track, mono, stereo, s51, s71, channels, formats) {
        AudioTrackWords(
            track = { String.format(track, it) },
            mono = mono,
            stereo = stereo,
            surround51 = s51,
            surround71 = s71,
            channels = { String.format(channels, it) },
            format = { formats.getValue(it) },
        )
    }
}

private fun formatRes(format: AudioFormat): Int = when (format) {
    AudioFormat.DOLBY_ATMOS -> R.string.audio_format_atmos
    AudioFormat.DOLBY_DIGITAL_PLUS -> R.string.audio_format_ddp
    AudioFormat.DOLBY_DIGITAL -> R.string.audio_format_dd
    AudioFormat.DOLBY_TRUEHD -> R.string.audio_format_truehd
    AudioFormat.DTS -> R.string.audio_format_dts
    AudioFormat.DTS_HD -> R.string.audio_format_dtshd
    AudioFormat.DTS_X -> R.string.audio_format_dtsx
    AudioFormat.AAC -> R.string.audio_format_aac
    AudioFormat.OPUS -> R.string.audio_format_opus
    AudioFormat.FLAC -> R.string.audio_format_flac
    AudioFormat.MP3 -> R.string.audio_format_mp3
    AudioFormat.PCM -> R.string.audio_format_pcm
}

private val MarkSize = 20.dp

/** A track this TV cannot play: still legible, unmistakably not on offer. */
private const val UnplayableAlpha = 0.5f

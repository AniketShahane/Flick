package com.flick.receiver.ui

import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.flick.receiver.player.AudioTrackInfo
import com.flick.receiver.player.HdrType
import com.flick.receiver.player.PlaybackPhase
import com.flick.receiver.ui.screens.AudioPanel
import com.flick.receiver.ui.screens.PlaybackPanel
import com.flick.receiver.ui.screens.PlaybackScreen
import com.flick.receiver.ui.theme.FlickTvTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The Audio key and panel driven from the remote, modelled on SubtitlesPanelFocusTest. */
class AudioPanelFocusTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun the_panel_opens_on_the_playing_track_walks_playable_rows_and_back_returns_to_the_key() {
        var panel = PlaybackPanel.None
        setPlayback(
            tracks = listOf(track(0, "en", selected = true), track(1, "es")),
            initialPanel = PlaybackPanel.Audio,
            onPanel = { panel = it },
        )

        val english = composeRule.onNodeWithText("English").assertIsFocused()
        composeRule.onNodeWithText("END SESSION").assertDoesNotExist()
        english.press(Key.DirectionDown)
        val spanish = composeRule.onNodeWithText("Español").assertIsFocused()
        // The last playable row is the modal's bottom edge.
        spanish.press(Key.DirectionDown)
        spanish.assertIsFocused()

        spanish.press(Key.Back)
        composeRule.runOnIdle { assertEquals(PlaybackPanel.None, panel) }
        val key = composeRule.onNodeWithContentDescription("Audio track: English").assertIsFocused()
        composeRule.onNodeWithText("END SESSION").assertExists()

        key.performClick()
        composeRule.onNodeWithText("English").assertIsFocused()
    }

    @Test
    fun an_unsupported_track_is_listed_dimmed_and_skipped_by_focus() {
        setPanel(listOf(track(0, "en", selected = true), track(1, "fr", supported = false), track(2, "es")))

        composeRule.onNodeWithText("Not supported on this TV").assertIsDisplayed()
        composeRule.onNode(hasText("Français")).assertIsNotEnabled()
        composeRule.onNodeWithText("English").assertIsFocused().press(Key.DirectionDown)
        composeRule.onNodeWithText("Español").assertIsFocused()
    }

    @Test
    fun a_pick_reports_the_tracks_ordinal() {
        var picked: Int? = null
        setPanel(listOf(track(0, "en", selected = true), track(1, "es")), onSelect = { picked = it })

        composeRule.onNodeWithText("Español").performClick()
        composeRule.runOnIdle { assertEquals(1, picked) }
    }

    @Test
    fun with_nothing_playable_selected_focus_enters_on_the_first_playable_track() {
        setPanel(listOf(track(0, "fr", selected = true, supported = false), track(1, "es"), track(2, "en")))
        composeRule.onNodeWithText("Español").assertIsFocused()
    }

    @Test
    fun two_tracks_in_one_language_are_told_apart_by_their_meta_line() {
        setPanel(
            listOf(
                track(0, "en", selected = true),
                track(1, "en", label = "Commentary"),
            ),
        )
        composeRule.onNode(hasText("Commentary", substring = true)).assertIsDisplayed()
    }

    @Test
    fun the_close_button_is_the_top_edge_of_the_modal() {
        setPlayback(tracks = listOf(track(0, "en", selected = true), track(1, "es")), initialPanel = PlaybackPanel.Audio)

        val close = composeRule.onNodeWithContentDescription("Close audio")
        close.performSemanticsAction(SemanticsActions.RequestFocus)
        close.assertIsFocused()
        close.press(Key.DirectionUp)
        close.assertIsFocused()
    }

    @Test
    fun the_key_is_absent_for_a_film_with_one_track() {
        setPlayback(tracks = listOf(track(0, "en", selected = true)), initialPanel = PlaybackPanel.None)
        composeRule.onNodeWithContentDescription("Audio track: English").assertDoesNotExist()
        composeRule.onNodeWithText("SUBS").assertExists()
    }

    private fun setPlayback(
        tracks: List<AudioTrackInfo>,
        initialPanel: PlaybackPanel,
        onPanel: (PlaybackPanel) -> Unit = {},
    ) {
        composeRule.setContent {
            var openPanel by remember { mutableStateOf(initialPanel) }
            val playFocusRequester = remember { FocusRequester() }
            FlickTvTheme {
                PlaybackScreen(
                    playing = false,
                    phase = PlaybackPhase.Paused,
                    positionMs = { 20_000L },
                    durationMs = 120_000L,
                    bufferedMs = { 30_000L },
                    targetMs = { 20_000L },
                    seeking = false,
                    volume = 0.5f,
                    title = "A Film",
                    deviceLabel = "Phone",
                    hdr = HdrType.NONE,
                    chromeVisible = true,
                    quality = null,
                    onBack10 = {},
                    onPlayPause = {},
                    onForward10 = {},
                    onSetVolume = {},
                    playFocusRequester = playFocusRequester,
                    audioTracks = tracks,
                    openPanel = openPanel,
                    onOpenPanel = { openPanel = it; onPanel(it) },
                    onEndSession = {},
                    videoContent = {},
                )
            }
        }
    }

    private fun setPanel(tracks: List<AudioTrackInfo>, onSelect: (Int) -> Unit = {}) {
        composeRule.setContent {
            FlickTvTheme {
                AudioPanel(
                    tracks = tracks,
                    onSelectTrack = onSelect,
                    onDismiss = {},
                    modifier = Modifier.height(360.dp),
                )
            }
        }
    }

    private fun track(
        index: Int,
        language: String,
        selected: Boolean = false,
        supported: Boolean = true,
        label: String? = null,
    ) = AudioTrackInfo(
        index = index,
        groupIndex = index,
        trackIndex = 0,
        language = language,
        label = label,
        mimeType = "audio/mp4a-latm",
        channelCount = 2,
        supported = supported,
        selected = selected,
    )

    private fun SemanticsNodeInteraction.press(key: Key) {
        performKeyInput {
            keyDown(key)
            keyUp(key)
        }
    }
}

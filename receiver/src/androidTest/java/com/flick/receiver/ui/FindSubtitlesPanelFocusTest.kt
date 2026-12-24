package com.flick.receiver.ui

import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.unit.dp
import com.flick.receiver.net.OnlineSubtitleFailure
import com.flick.receiver.net.OnlineSubtitleLanguage
import com.flick.receiver.net.OnlineSubtitleResult
import com.flick.receiver.player.HdrType
import com.flick.receiver.player.PlaybackPhase
import com.flick.receiver.subtitles.OnlineSubtitlePhase
import com.flick.receiver.subtitles.OnlineSubtitleState
import com.flick.receiver.ui.screens.FindSubtitlesPanel
import com.flick.receiver.ui.screens.PlaybackPanel
import com.flick.receiver.ui.screens.PlaybackScreen
import com.flick.receiver.ui.screens.SubtitleSize
import com.flick.receiver.ui.theme.FlickTvTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class FindSubtitlesPanelFocusTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val languages = listOf(OnlineSubtitleLanguage("en", "English"), OnlineSubtitleLanguage("fr", "French"))

    private fun result(id: String, downloads: Long? = null) = OnlineSubtitleResult(
        id = id, name = "Film.$id.srt", lang = "en", match = id == "1", trusted = true, sdh = false,
        machine = false, forced = false, downloads = downloads, work = "A Film", year = 2024, season = null, episode = null,
    )

    private fun results(phase: OnlineSubtitlePhase = OnlineSubtitlePhase.Results) = OnlineSubtitleState(
        phase = phase,
        language = "en",
        searchedLanguage = "en",
        languages = languages,
        results = listOf(result("1", 182_345), result("2"), result("3")),
    )

    @Test
    fun focus_enters_on_the_first_result_and_walks_the_rows() {
        setPanel({ results() })

        val first = composeRule.onNodeWithText("Film.1.srt").assertIsFocused()
        composeRule.onNodeWithText("IN SYNC · TRUSTED · A FILM 2024 · 182K DOWNLOADS").assertIsDisplayed()
        first.press(Key.DirectionDown)
        composeRule.onNodeWithText("Film.2.srt").assertIsFocused().press(Key.DirectionDown)
        val last = composeRule.onNodeWithText("Film.3.srt").assertIsFocused()
        // The last result is the modal's bottom edge.
        last.press(Key.DirectionDown)
        last.assertIsFocused()
        last.press(Key.DirectionUp)
        composeRule.onNodeWithText("Film.2.srt").assertIsFocused().press(Key.DirectionUp)
        composeRule.onNodeWithText("Film.1.srt").assertIsFocused().press(Key.DirectionUp)
        val language = composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused()
        language.press(Key.DirectionUp)
        composeRule.onNodeWithContentDescription("Back to subtitles").assertIsFocused()
    }

    @Test
    fun focus_enters_on_the_language_row_while_searching() {
        setPanel({ OnlineSubtitleState(phase = OnlineSubtitlePhase.Searching, language = "en") })
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused()
        composeRule.onNodeWithText("Searching…").assertIsDisplayed()
    }

    @Test
    fun a_failed_search_says_so_and_offers_try_again() {
        var retried = 0
        setPanel(
            { OnlineSubtitleState(phase = OnlineSubtitlePhase.Failed(OnlineSubtitleFailure.Unreachable, false), language = "en") },
            onRetry = { retried++ },
        )
        composeRule.onNodeWithText("Couldn't reach your phone.").assertIsDisplayed()
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused().press(Key.DirectionDown)
        composeRule.onNodeWithText("Try again").assertIsFocused().performClick()
        composeRule.runOnIdle { assertEquals(1, retried) }
    }

    @Test
    fun an_old_phone_gets_the_update_sentence_and_no_try_again() {
        setPanel({ OnlineSubtitleState(phase = OnlineSubtitlePhase.Failed(OnlineSubtitleFailure.PhoneTooOld, false), language = "en") })
        composeRule.onNodeWithText("Update Flick on your phone to find subtitles from the TV.").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertDoesNotExist()
    }

    @Test
    fun a_download_in_flight_blocks_a_second_pick() {
        val picks = mutableListOf<String>()
        setPanel({ results(OnlineSubtitlePhase.Downloading("1")) }, onPick = { picks += it })

        composeRule.onNodeWithText("DOWNLOADING…").assertIsDisplayed()
        composeRule.onNodeWithText("Film.1.srt").assertIsFocused().press(Key.DirectionDown)
        composeRule.onNodeWithText("Film.2.srt").assertIsFocused().performClick()
        composeRule.runOnIdle { assertEquals(emptyList<String>(), picks) }
    }

    @Test
    fun a_pick_reports_its_id_and_a_failed_fetch_keeps_the_results() {
        val picks = mutableListOf<String>()
        var state by mutableStateOf(results())
        setPanel({ state }, onPick = { picks += it })
        composeRule.onNodeWithText("Film.1.srt").assertIsFocused().press(Key.DirectionDown)
        composeRule.onNodeWithText("Film.2.srt").assertIsFocused().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("2"), picks)
            state = results(OnlineSubtitlePhase.Failed(OnlineSubtitleFailure.Quota, duringFetch = true))
        }
        composeRule.onNodeWithText("Today's subtitle downloads are used up. Try again tomorrow.").assertIsDisplayed()
        composeRule.onNodeWithText("Film.2.srt").assertIsDisplayed()
    }

    @Test
    fun the_language_list_chooses_and_back_closes_only_the_list() {
        val chosen = mutableListOf<String>()
        var dismissed = 0
        setPanel({ results() }, onChooseLanguage = { chosen += it }, onDismiss = { dismissed++ })

        composeRule.onNodeWithText("Film.1.srt").assertIsFocused().press(Key.DirectionUp)
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused().performClick()
        composeRule.onNodeWithText("Choose a language").assertIsDisplayed()
        val english = composeRule.onNodeWithText("English").assertIsFocused()
        english.press(Key.Back)
        composeRule.onNodeWithText("Find subtitles").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, dismissed) }
        composeRule.onNodeWithText("Film.1.srt").assertIsFocused().press(Key.DirectionUp)

        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused().performClick()
        composeRule.onNodeWithText("English").assertIsFocused().press(Key.DirectionDown)
        composeRule.onNodeWithText("French").assertIsFocused().performClick()
        composeRule.runOnIdle { assertEquals(listOf("fr"), chosen) }
        composeRule.onNodeWithText("Find subtitles").assertIsDisplayed()

        composeRule.onNodeWithText("Film.1.srt").press(Key.Back)
        composeRule.runOnIdle { assertEquals(1, dismissed) }
    }

    @Test
    fun back_returns_to_the_subtitles_panel_on_the_find_online_row() {
        setPlayback(initialPanel = PlaybackPanel.FindSubtitles, state = { results() })

        composeRule.onNodeWithText("Film.1.srt").assertIsFocused().press(Key.Back)
        composeRule.onNodeWithText("Subtitles").assertIsDisplayed()
        composeRule.onNodeWithText("Find online").assertIsFocused()
        composeRule.onNodeWithText("END SESSION").assertDoesNotExist()

        composeRule.onNodeWithText("Find online").performClick()
        composeRule.onNodeWithText("Find subtitles").assertIsDisplayed()
        composeRule.onNodeWithText("Film.1.srt").assertIsFocused()
    }

    @Test
    fun an_attached_pick_returns_to_the_subtitles_panel() {
        var state by mutableStateOf(results(OnlineSubtitlePhase.Downloading("1")))
        var acknowledged = 0
        setPlayback(initialPanel = PlaybackPanel.FindSubtitles, state = { state }, onAttached = { acknowledged++ })

        composeRule.onNodeWithText("Film.1.srt").assertIsFocused()
        composeRule.runOnIdle { state = results(OnlineSubtitlePhase.Attached("English")) }
        composeRule.onNodeWithText("Subtitles").assertIsDisplayed()
        composeRule.onNodeWithText("Find online").assertIsFocused()
        composeRule.runOnIdle { assertEquals(1, acknowledged) }
    }

    private val searching = OnlineSubtitleState(
        phase = OnlineSubtitlePhase.Searching,
        language = "en",
        languages = languages,
    )

    private val unreachable = OnlineSubtitleState(
        phase = OnlineSubtitlePhase.Failed(OnlineSubtitleFailure.Unreachable, false),
        language = "en",
        languages = languages,
    )

    /** Try again, from the playback chrome, where the close key is what Compose falls back to. */
    private fun retryIntoSearching(): () -> Unit {
        var state by mutableStateOf(unreachable)
        setPlayback(
            initialPanel = PlaybackPanel.FindSubtitles,
            state = { state },
            onRetry = { state = searching },
        )
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused().press(Key.DirectionDown)
        composeRule.onNodeWithText("Try again").assertIsFocused().performClick()
        composeRule.onNodeWithText("Searching…").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").assertDoesNotExist()
        return { state = results() }
    }

    @Test
    fun try_again_keeps_focus_in_the_panel_and_hands_it_to_the_first_result() {
        val answer = retryIntoSearching()
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused()
        composeRule.onNodeWithContentDescription("Back to subtitles").assertIsNotFocused()

        composeRule.runOnIdle { answer() }
        composeRule.onNodeWithText("Film.1.srt").assertIsFocused()
        composeRule.onNodeWithContentDescription("Back to subtitles").assertIsNotFocused()
    }

    @Test
    fun a_research_after_unknown_id_hands_focus_to_the_first_new_result() {
        var state by mutableStateOf(results())
        setPlayback(
            initialPanel = PlaybackPanel.FindSubtitles,
            state = { state },
            onPick = { state = results(OnlineSubtitlePhase.Downloading(it)) },
        )
        composeRule.onNodeWithText("Film.1.srt").assertIsFocused().press(Key.DirectionDown)
        composeRule.onNodeWithText("Film.2.srt").assertIsFocused().performClick()
        composeRule.onNodeWithText("DOWNLOADING…").assertIsDisplayed()

        // The phone answered unknown_id: the state holder drops the list and searches again.
        composeRule.runOnIdle { state = searching }
        composeRule.onNodeWithText("Film.2.srt").assertDoesNotExist()
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused()

        composeRule.runOnIdle { state = results() }
        composeRule.onNodeWithText("Film.1.srt").assertIsFocused()
        composeRule.onNodeWithContentDescription("Back to subtitles").assertIsNotFocused()
    }

    @Test
    fun a_viewer_who_walks_back_to_the_language_row_keeps_it_when_results_arrive() {
        val answer = retryIntoSearching()
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused().press(Key.DirectionUp)
        composeRule.onNodeWithContentDescription("Back to subtitles").assertIsFocused().press(Key.DirectionDown)
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused()

        composeRule.runOnIdle { answer() }
        composeRule.onNodeWithText("Film.1.srt").assertIsDisplayed()
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused()
    }

    @Test
    fun a_viewer_on_the_close_key_keeps_it_when_results_arrive() {
        val answer = retryIntoSearching()
        composeRule.onNodeWithText("LANGUAGE", substring = true).assertIsFocused().press(Key.DirectionUp)
        composeRule.onNodeWithContentDescription("Back to subtitles").assertIsFocused()

        composeRule.runOnIdle { answer() }
        composeRule.onNodeWithText("Film.1.srt").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back to subtitles").assertIsFocused()
    }

    private fun setPanel(
        state: () -> OnlineSubtitleState,
        onChooseLanguage: (String) -> Unit = {},
        onPick: (String) -> Unit = {},
        onRetry: () -> Unit = {},
        onDismiss: () -> Unit = {},
    ) {
        composeRule.setContent {
            FlickTvTheme {
                FindSubtitlesPanel(
                    state = state(),
                    onChooseLanguage = onChooseLanguage,
                    onPick = onPick,
                    onRetry = onRetry,
                    onAttached = {},
                    onDismiss = onDismiss,
                    modifier = Modifier.height(420.dp),
                )
            }
        }
    }

    private fun setPlayback(
        initialPanel: PlaybackPanel,
        state: () -> OnlineSubtitleState,
        onAttached: () -> Unit = {},
        onPick: (String) -> Unit = {},
        onRetry: () -> Unit = {},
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
                    subtitleTracks = emptyList(),
                    subtitleSize = SubtitleSize.Medium,
                    findSubtitles = state(),
                    onPickOnlineSubtitle = onPick,
                    onRetryOnlineSubtitles = onRetry,
                    onOnlineSubtitleAttached = onAttached,
                    openPanel = openPanel,
                    onOpenPanel = { openPanel = it },
                    onEndSession = {},
                    videoContent = {},
                )
            }
        }
    }

    private fun SemanticsNodeInteraction.press(key: Key) {
        performKeyInput {
            keyDown(key)
            keyUp(key)
        }
    }
}

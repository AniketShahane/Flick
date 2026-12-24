package com.flick.sender.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flick.sender.R
import com.flick.sender.net.AudioTrack
import com.flick.sender.ui.screens.AudioTrackList
import com.flick.sender.ui.theme.FlickCinematicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Track section's rows, as TalkBack and a finger meet them. Languages are given as
 * `und` with container titles so the spoken text does not depend on the emulator's locale.
 */
@RunWith(AndroidJUnit4::class)
class AudioTrackListSemanticsTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private val tracks = listOf(
        AudioTrack(0, "und", "Theatrical", "audio/eac3", 6, ok = true, selected = true),
        AudioTrack(1, "und", "Commentary", "audio/mp4a-latm", 2, ok = true, selected = false),
        AudioTrack(2, "und", "Lossless", "audio/vnd.dts", 6, ok = false, selected = false),
    )

    private val stereo = context.getString(R.string.audio_track_stereo)
    private val surround = context.getString(R.string.audio_track_51)
    private fun spoken(title: String, vararg detail: String) = (listOf(title) + detail).joinToString(", ")

    @Test fun eachRowIsOneRadioButtonReadAsItsFacts() {
        composeRule.setContent {
            FlickCinematicTheme { AudioTrackList(tracks = tracks, pendingIndex = null, onPick = {}) }
        }
        composeRule.onNodeWithContentDescription(spoken("Theatrical", surround, "Dolby Digital Plus"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.a11y_audio_track_selected)))
            .assertIsSelected()
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription(spoken("Commentary", stereo, "AAC"))
            .assertIsNotSelected()
            .assertIsEnabled()
            .assertHasClickAction()
    }

    @Test fun aPlayableRowReportsItsTrackAndAnUnplayableOneCannotBePicked() {
        val picks = mutableListOf<Int>()
        composeRule.setContent {
            FlickCinematicTheme { AudioTrackList(tracks = tracks, pendingIndex = null, onPick = { picks += it }) }
        }
        composeRule.onNodeWithContentDescription(spoken("Commentary", stereo, "AAC")).performClick()
        composeRule.onNodeWithContentDescription(spoken("Lossless", surround, "DTS"))
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.audio_track_unsupported)))
            .performClick()
        composeRule.runOnIdle { assertEquals(listOf(1), picks) }
    }

    @Test fun thePendingRowSaysItIsSwitchingAndTheCheckStaysWithTheTv() {
        val pending = mutableStateOf<Int?>(null)
        composeRule.setContent {
            FlickCinematicTheme { AudioTrackList(tracks = tracks, pendingIndex = pending.value, onPick = { pending.value = it }) }
        }
        composeRule.onNodeWithContentDescription(spoken("Commentary", stereo, "AAC")).performClick()
        composeRule.onNodeWithContentDescription(spoken("Commentary", stereo, "AAC"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.a11y_audio_track_switching)))
            .assertIsNotSelected()
        composeRule.onNodeWithContentDescription(spoken("Theatrical", surround, "Dolby Digital Plus")).assertIsSelected()
    }
}

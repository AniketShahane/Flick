package com.flick.receiver.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.flick.receiver.player.DiagnosticsSnapshot
import com.flick.receiver.player.HdrType
import com.flick.receiver.player.PlaybackPhase
import com.flick.receiver.ui.screens.PlaybackPanel
import com.flick.receiver.ui.screens.PlaybackScreen
import com.flick.receiver.ui.theme.FlickTvTheme
import org.junit.Rule
import org.junit.Test

/**
 * The owner's rule for the playback screen: no technical readout goes over the film
 * unless the viewer asks for one. The Stream metrics panel and the opt-in dev HUD are
 * the asking; nothing else may put a measurement on screen by itself.
 *
 * Every case here is handed the full telemetry the verified TV really reports, so a
 * playback-screen surface that starts drawing it again fails here rather than over a
 * film. Overlays `ReceiverApp` draws beside this screen are outside its reach.
 */
class FilmStaysClearTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun with_the_chrome_down_nothing_is_written_over_a_playing_film() {
        setScreen(chromeVisible = { false }, diagnostics = { telemetry() })
        composeRule.waitForIdle()

        composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .assertCountEquals(0)
    }

    @Test
    fun the_chrome_over_a_healthy_link_carries_no_measurement() {
        setScreen(chromeVisible = { true }, diagnostics = { telemetry() })
        composeRule.waitForIdle()

        // Not vacuous: the chrome is up and drawing.
        composeRule.onNodeWithText(TITLE, useUnmergedTree = true).assertExists()
        for (reading in listOf("GHz", "dBm", "Mb/s", DECODER)) {
            composeRule.onAllNodes(hasText(reading, substring = true), useUnmergedTree = true)
                .assertCountEquals(0)
        }
    }

    @Test
    fun a_2_4_ghz_link_raises_the_wifi_pill() {
        setScreen(chromeVisible = { true }, diagnostics = { telemetry(band = "2.4 GHz", rssiDbm = -50) })
        composeRule.waitForIdle()

        composeRule.onAllNodes(hasText("2.4 GHz", substring = true), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    @Test
    fun a_weak_signal_raises_the_wifi_pill() {
        setScreen(chromeVisible = { true }, diagnostics = { telemetry(rssiDbm = -78) })
        composeRule.waitForIdle()

        composeRule.onAllNodes(hasText("-78 dBm", substring = true), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    /**
     * A signal hovering at the threshold must not make the pill blink in and out while
     * the chrome is up, and a raised pill must not outlive the reveal it was raised in.
     */
    @Test
    fun a_raised_pill_holds_for_its_reveal_and_not_the_next() {
        var chrome by mutableStateOf(true)
        var snapshot by mutableStateOf(telemetry(rssiDbm = -78))
        setScreen(chromeVisible = { chrome }, diagnostics = { snapshot })
        composeRule.waitForIdle()
        composeRule.onAllNodes(hasText("dBm", substring = true), useUnmergedTree = true).assertCountEquals(1)

        composeRule.runOnIdle { snapshot = telemetry(rssiDbm = -52) }
        composeRule.waitForIdle()
        composeRule.onAllNodes(hasText("dBm", substring = true), useUnmergedTree = true).assertCountEquals(1)

        composeRule.runOnIdle { chrome = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { chrome = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(TITLE, useUnmergedTree = true).assertExists()
        composeRule.onAllNodes(hasText("dBm", substring = true), useUnmergedTree = true).assertCountEquals(0)
    }

    /** The other half of the rule: a viewer who asks still gets every reading. */
    @Test
    fun the_stream_metrics_panel_still_reads_out_the_signal_on_request() {
        setScreen(chromeVisible = { true }, diagnostics = { telemetry() }, openPanel = PlaybackPanel.Metrics)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("WI-FI SIGNAL", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("-52 dBm", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("TCP · 5 GHz", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(DECODER, useUnmergedTree = true).assertExists()
    }

    private fun setScreen(
        chromeVisible: () -> Boolean,
        diagnostics: () -> DiagnosticsSnapshot,
        openPanel: PlaybackPanel = PlaybackPanel.None,
    ) {
        composeRule.setContent {
            FlickTvTheme {
                PlaybackScreen(
                    playing = true,
                    phase = PlaybackPhase.Playing,
                    positionMs = { 1_312_000L },
                    durationMs = 8_076_000L,
                    bufferedMs = { 1_352_000L },
                    targetMs = { 1_312_000L },
                    seeking = false,
                    volume = 0.6f,
                    title = TITLE,
                    deviceLabel = "Pixel 9 Pro",
                    hdr = HdrType.DOLBY_VISION,
                    chromeVisible = chromeVisible(),
                    onBack10 = {},
                    onPlayPause = {},
                    onForward10 = {},
                    onSetVolume = {},
                    playFocusRequester = remember { FocusRequester() },
                    diagnostics = diagnostics,
                    openPanel = openPanel,
                    onEndSession = {},
                ) { Box(Modifier.fillMaxSize()) }
            }
        }
    }

    private companion object {
        const val TITLE = "A Film"

        /** The verified TV's Dolby Vision decoder. */
        const val DECODER = "c2.mtk.dvhe.sth.decoder"

        /** What the verified TV reports for a 4K Dolby Vision film on a good 5 GHz link. */
        fun telemetry(band: String = "5 GHz", rssiDbm: Int = -52) = DiagnosticsSnapshot.EMPTY.copy(
            isPlaying = true,
            playbackStarted = true,
            width = 3840,
            height = 2160,
            frameRate = 23.976f,
            bufferedAheadMs = 40_000L,
            bitrateEstimateBps = 38_400_000L,
            decoderName = DECODER,
            videoMimeType = "video/dolby-vision",
            audioMimeType = "audio/eac3-joc",
            audioChannelCount = 6,
            wifiBand = band,
            wifiRssiDbm = rssiDbm,
            wifiLinkSpeedMbps = 866,
        )
    }
}

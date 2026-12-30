package com.flick.receiver.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.flick.receiver.R
import com.flick.receiver.player.BandNotice
import com.flick.receiver.session.ReceiverErrorFace
import com.flick.receiver.ui.components.LocalShellRetained
import com.flick.receiver.ui.screens.BandNoticeSlot
import com.flick.receiver.ui.screens.ErrorScreen
import com.flick.receiver.ui.theme.FlickTvTheme
import com.flick.receiver.util.LogUiError
import com.flick.receiver.util.UiError
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** log-upload §3: a `ui_error` per appearance, never per recomposition, and never for a card on its way out. */
class UiErrorOnceTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val seen = CopyOnWriteArrayList<String>()

    @Before fun observe() {
        UiError.observer = { fields -> seen += fields.toMap()["what"].toString() }
    }

    @After fun stop() {
        UiError.observer = null
    }

    @Test
    fun anErrorScreenIsLoggedOnceAndNotAgainOnItsRetainedExit() {
        var retained by mutableStateOf(false)
        var tick by mutableStateOf(0)
        composeRule.setContent {
            FlickTvTheme {
                CompositionLocalProvider(LocalShellRetained provides retained) {
                    ErrorScreen(
                        face = ReceiverErrorFace.LINK_LOST,
                        deviceLabel = "Pixel $tick",
                        onDismiss = {},
                        beforeReady = false,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        tick++
        composeRule.waitForIdle()
        retained = true
        composeRule.waitForIdle()
        assertEquals(listOf("error_link_lost_title"), seen.toList())
    }

    @Test
    fun anErrorThatAppearsWhileStoppedIsLoggedOnlyOnceTheScreenIsBack() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        composeRule.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        var lost by mutableStateOf(false)
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (lost) LogUiError(where = "library", what = R.string.libui_reconnecting)
            }
        }
        // Flick on the TV is in the background: the link drops and comes back unseen.
        lost = true
        composeRule.waitForIdle()
        lost = false
        composeRule.waitForIdle()
        lost = true
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), seen.toList())
        composeRule.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        composeRule.waitForIdle()
        assertEquals(listOf("libui_reconnecting"), seen.toList())
    }

    @Test
    fun aRetainedCopyComposedFreshIsNotLogged() {
        composeRule.setContent {
            FlickTvTheme {
                CompositionLocalProvider(LocalShellRetained provides true) {
                    ErrorScreen(face = ReceiverErrorFace.LINK_LOST, deviceLabel = "Pixel", onDismiss = {}, beforeReady = false)
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), seen.toList())
    }

    @Test
    fun aBandNoticeIsLoggedOncePerAppearanceAndNeverForThePreviousOne() {
        var notice by mutableStateOf<BandNotice?>(BandNotice.AudioRestart)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            FlickTvTheme { BandNoticeSlot(bandNotice = notice, reducedMotion = false) }
        }
        composeRule.mainClock.advanceTimeBy(2_000L)
        notice = null
        composeRule.mainClock.advanceTimeBy(2_000L)
        notice = BandNotice.SubtitleDropped
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(2_000L)
        assertEquals(listOf("notice_audio_restart_title", "notice_subtitle_dropped_title"), seen.toList())
    }
}

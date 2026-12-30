package com.flick.sender.util

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import com.flick.sender.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UiErrorsTest {
    @get:Rule val rule = createComposeRule()

    private val lines = mutableListOf<Map<String, Any?>>()
    private val original = UiErrors.sink

    @Before fun capture() {
        UiErrors.sink = { event, fields ->
            assertEquals(UiErrors.EVENT, event)
            lines += fields.toMap()
        }
    }

    @After fun restore() {
        UiErrors.sink = original
        UiErrors.forgetShownOnce()
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun aLineNamesTheStringResourceAndNeverItsText() {
        UiErrors.shown(context, "cast_error", R.string.error_no_player_toast)
        assertEquals(
            listOf(mapOf("where" to "cast_error", "what" to "error_no_player_toast", "cause" to "none")),
            lines,
        )
    }

    @Test fun aCauseIsAClassNameAnEnumNameOrAToken() {
        UiErrors.shown(context, "support", R.string.support_checkout_unavailable, IllegalStateException("a path /sdcard/x"))
        UiErrors.shown(context, "tv_setup", R.string.tv_setup_failed_lost, Thread.State.BLOCKED)
        UiErrors.shown(context, "subtitles", R.string.subs_error_offline, "Offline")
        assertEquals(listOf("IllegalStateException", "BLOCKED", "Offline"), lines.map { it["cause"] })
        assertEquals("none", UiErrors.causeToken(null))
        // Any other class is renamed by R8, so its name is never written.
        assertEquals("other", UiErrors.causeToken(object {}))
        assertEquals("other", UiErrors.causeToken(com.flick.sender.net.SubtitleSearchOutcome.Offline))
    }

    @Test fun anIdThatIsNotAResourceIsRecordedAsInvalid() {
        UiErrors.shown(context, "x", 0x7f_ff_ff_ff)
        assertEquals(IncidentLine.INVALID, lines.single()["what"])
    }

    @Test fun theJournalLineKeepsOnlyTokens() {
        val line = IncidentLine.format(
            0L,
            UiErrors.EVENT,
            arrayOf("where" to "cast_error", "what" to "error_busy_title", "cause" to UiErrors.causeToken(RuntimeException())),
        )
        assertEquals("1970-01-01T00:00:00.000Z ui_error where=cast_error what=error_busy_title cause=RuntimeException", line)
    }

    @Test fun composedErrorsRecordOncePerAppearanceNotPerRecomposition() {
        val shown = mutableStateOf<Int?>(R.string.subs_online_no_key)
        val noise = mutableIntStateOf(0)
        rule.setContent {
            noise.intValue
            ReportUiError(where = "subtitles", what = shown.value)
        }
        rule.waitForIdle()
        repeat(3) {
            noise.intValue++
            rule.waitForIdle()
        }
        assertEquals(1, lines.size)

        shown.value = null
        rule.waitForIdle()
        shown.value = R.string.subs_online_no_key
        rule.waitForIdle()
        shown.value = R.string.subs_error_rate
        rule.waitForIdle()
        assertEquals(listOf("subs_online_no_key", "subs_online_no_key", "subs_error_rate"), lines.map { it["what"] })
    }

    @Test fun anErrorThatAppearsOffScreenIsRecordedOnlyOnceTheScreenIsBack() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        rule.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        val shown = mutableStateOf<Int?>(null)
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                ReportUiError(where = "connect", what = shown.value)
            }
        }
        // Stopped: an error that comes and goes was never seen.
        shown.value = R.string.subs_error_rate
        rule.waitForIdle()
        shown.value = null
        rule.waitForIdle()
        // Stopped again: this one is still there when the screen comes back.
        shown.value = R.string.subs_online_no_key
        rule.waitForIdle()
        assertEquals(0, lines.size)
        rule.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        rule.waitForIdle()
        assertEquals(listOf("subs_online_no_key"), lines.map { it["what"] })
        // Going away and back with the same message on screen is not a new appearance.
        rule.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        rule.waitForIdle()
        assertEquals(1, lines.size)
    }

    @Test fun aNewKeyIsANewAppearanceOfTheSameMessage() {
        val key = mutableIntStateOf(1)
        rule.setContent { ReportUiError(where = "cast_error", what = R.string.error_generic_title, key = key.intValue) }
        rule.waitForIdle()
        key.intValue = 2
        rule.waitForIdle()
        assertEquals(2, lines.size)
    }

    @Test fun aStandingAdvisoryIsRecordedOncePerProcessPerValue() {
        val status = mutableStateOf(Thread.State.BLOCKED)
        val open = mutableStateOf(true)
        rule.setContent {
            if (open.value) {
                ReportUiError(where = "settings", what = R.string.settings_tv_wake_battery, cause = status.value, key = status.value, oncePerProcess = true)
            }
        }
        rule.waitForIdle()
        repeat(2) {
            open.value = false
            rule.waitForIdle()
            open.value = true
            rule.waitForIdle()
        }
        status.value = Thread.State.WAITING
        rule.waitForIdle()
        assertEquals(listOf("BLOCKED", "WAITING"), lines.map { it["cause"] })
    }
}

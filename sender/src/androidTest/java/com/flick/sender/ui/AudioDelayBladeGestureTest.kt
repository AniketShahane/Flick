package com.flick.sender.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.flick.sender.net.AudioDelayPolicy
import com.flick.sender.ui.screens.AudioDelayBlade
import com.flick.sender.ui.theme.FlickCinematicTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The A/V blade inside a scrolling sheet, which is where the Track section puts it: a
 * vertical swipe that starts on the blade is the sheet's scroll and must leave the offset
 * alone; a sideways drag and a tap are the blade's.
 */
@RunWith(AndroidJUnit4::class)
class AudioDelayBladeGestureTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var delayMs by mutableIntStateOf(AudioDelayPolicy.IN_SYNC_MS)
    private var reports = 0
    private lateinit var scroll: ScrollState

    private fun setUp() {
        composeRule.setContent {
            scroll = rememberScrollState()
            FlickCinematicTheme {
                Column(Modifier.height(240.dp).width(320.dp).verticalScroll(scroll)) {
                    Spacer(Modifier.height(96.dp))
                    AudioDelayBlade(
                        delayMs = delayMs,
                        onDelayChange = {
                            reports++
                            delayMs = it
                        },
                        modifier = Modifier.fillMaxWidth().testTag(BLADE),
                    )
                    Spacer(Modifier.height(800.dp))
                }
            }
        }
    }

    @Test fun aVerticalSwipeStartingOnTheBladeScrollsAndLeavesTheDelay() {
        setUp()
        composeRule.onNodeWithTag(BLADE).performTouchInput {
            // Off centre, where a finger-down used to jump the offset by seconds.
            val start = Offset(width * 0.85f, centerY)
            swipe(start, Offset(start.x, start.y - 600f), durationMillis = 300)
        }
        composeRule.runOnIdle {
            assertTrue("the sheet should have scrolled", scroll.value > 0)
            assertEquals(AudioDelayPolicy.IN_SYNC_MS, delayMs)
            assertEquals(0, reports)
        }
    }

    @Test fun aSidewaysDragMovesTheDelayAndNotTheSheet() {
        setUp()
        composeRule.onNodeWithTag(BLADE).performTouchInput {
            swipe(center, Offset(width * 0.9f, centerY), durationMillis = 300)
        }
        composeRule.runOnIdle {
            assertTrue("dragging right should delay the sound, was $delayMs", delayMs > 0)
            assertEquals(0, scroll.value)
        }
    }

    @Test fun aTapSetsTheDelayWhereItLands() {
        setUp()
        composeRule.onNodeWithTag(BLADE).performTouchInput { click(Offset(width * 0.25f, centerY)) }
        composeRule.runOnIdle {
            assertTrue("a tap left of centre should bring the sound earlier, was $delayMs", delayMs < 0)
            assertEquals(0, scroll.value)
        }
    }

    @Test fun aTapOnTheCurrentValueSaysNothing() {
        setUp()
        composeRule.onNodeWithTag(BLADE).performTouchInput { click(center) }
        composeRule.runOnIdle {
            assertEquals(AudioDelayPolicy.IN_SYNC_MS, delayMs)
            assertEquals(0, reports)
        }
    }

    private companion object {
        const val BLADE = "audio-delay-blade"
    }
}

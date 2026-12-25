package com.flick.e2e

import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith

private const val TV_PACKAGE = "com.flick.receiver"

// Copied from receiver/src/main/res/values/strings.xml; the comment names each resource.
/** pair_manual_code_label, drawn uppercase by PairScreen.ManualField. */
private const val CODE_LABEL = "PAIRING CODE"
/** receiver_eyebrow ("RECEIVER · %1$s"), drawn with the TV's name uppercased. */
private const val EYEBROW_PREFIX = "RECEIVER · "
/** pair_confirm_title */
private const val CONFIRM_TITLE = "Allow this phone?"
/** pair_confirm_allow */
private const val ALLOW = "Allow"
/** pair_confirm_deny */
private const val DENY = "Don't allow"
private val ONE_DIGIT = Regex("^[0-9]$")

/** Runs on the TV emulator against the receiver's first-run pairing screen. */
@RunWith(AndroidJUnit4::class)
class TvScreen {

    @get:Rule
    val rules: TestRule = phaseRules()

    private val e2e = E2e(TV_PACKAGE).apply {
        // The code's glyphs are single-digit nodes; a failure message must never carry them.
        redact = { ONE_DIGIT.matches(it) }
    }

    /**
     * The code is not one node. RollingGlyphs lays the spaced code out as one Text per
     * character (digits and the two spaces between each), so it is read as the single-digit
     * nodes under the "PAIRING CODE" label, ordered left to right. A cell that is mid-roll
     * holds two glyphs at once; such a read is discarded, and only two equal reads in a row
     * are believed.
     */
    @Test
    fun readPairing() {
        var previous: String? = null
        val code = e2e.await("Reading the TV's pairing code", 60_000L, intervalMs = 700L) { screen ->
            val label = screen.find { it.pkg == TV_PACKAGE && it.textValue == CODE_LABEL }
            if (label == null) {
                previous = null
                return@await null
            }
            val read = readCode(screen, label)
            val stable = read?.takeIf { it == previous }
            previous = read
            stable
        }
        e2e.report("code", code)
        val name = e2e.screen().find { it.pkg == TV_PACKAGE && it.textValue.startsWith(EYEBROW_PREFIX) }
            ?.textValue?.removePrefix(EYEBROW_PREFIX)?.trim()
        if (!name.isNullOrEmpty()) e2e.report("tvName", name)
    }

    /**
     * Answers the on-TV confirmation the way a remote does. The screen puts focus on
     * "Don't allow" on purpose and Allow is one step right, so this presses RIGHT, checks
     * that Allow now holds focus, and presses CENTER.
     */
    @Test
    fun allowPhone() {
        // This "TV" is a phone image, which boots in touch mode, and Compose lets a clickable
        // take focus only outside touch mode — so the screen's own focus landing would find
        // nothing to land on. A real TV has no touch mode. A typing key leaves touch mode
        // without moving focus (a navigation key would be consumed or move it), and the
        // receiver ignores letter keys outside playback.
        e2e.device.pressKeyCode(KeyEvent.KEYCODE_Z)

        // Started before the phone dials, so it outlasts the phone's discovery and code entry.
        e2e.await("Waiting for the TV to ask \"$CONFIRM_TITLE\"", 150_000L) { screen ->
            screen.find { it.pkg == TV_PACKAGE && it.textValue == CONFIRM_TITLE }
        }

        // The landing is the product's own, and it retries for a few frames only; if this
        // phase started after the prompt was already up, it may have spent them in touch mode.
        val landed = e2e.awaitOrNull(8_000L) { screen -> button(screen, DENY)?.takeIf { it.isFocused } }
        if (landed != null) {
            e2e.report("focusLanding", "product")
        } else {
            val deny = button(e2e.screen(), DENY)
                ?: e2e.fail("Finding \"$DENY\" on the confirmation", "there is no such button")
            deny.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            e2e.await("Putting focus on \"$DENY\"", 5_000L) { screen -> button(screen, DENY)?.takeIf { it.isFocused } }
            e2e.report("focusLanding", "assisted")
        }

        e2e.device.pressDPadRight()
        e2e.awaitOrNull(5_000L) { screen -> button(screen, ALLOW)?.takeIf { it.isFocused } }
            ?: run {
                val focused = e2e.screen().find { it.pkg == TV_PACKAGE && it.isFocused }?.spokenLabel() ?: "nothing"
                e2e.fail(
                    "Moving focus to \"$ALLOW\" with one press of RIGHT",
                    "after RIGHT the focused control is \"$focused\", not \"$ALLOW\"",
                )
            }

        e2e.device.pressDPadCenter()
        e2e.await("Allowing the phone (the confirmation should close)", 20_000L) { screen ->
            true.takeIf { screen.none(CONFIRM_TITLE) }
        }
    }

    private fun Screen.none(title: String): Boolean = !has { it.pkg == TV_PACKAGE && it.textValue == title }

    /** FlickTvButton's label is a child of the focusable node, so focus is read on its clickable parent. */
    private fun button(screen: Screen, label: String): AccessibilityNodeInfo? =
        screen.find { it.pkg == TV_PACKAGE && it.textValue == label && it.isVisibleToUser }?.clickable()

    private fun readCode(screen: Screen, label: AccessibilityNodeInfo): String? {
        val anchor = label.bounds
        val band = anchor.height().coerceAtLeast(1)
        val glyphs = screen.all { node ->
            if (node.pkg != TV_PACKAGE || !ONE_DIGIT.matches(node.textValue)) return@all false
            val r = node.bounds
            r.centerY() > anchor.bottom - band / 2 && r.top < anchor.bottom + band * 4 &&
                r.left >= anchor.left - band
        }.sortedBy { it.bounds.centerX() }
        if (glyphs.isEmpty()) return null
        val cells = mutableListOf<MutableList<AccessibilityNodeInfo>>()
        glyphs.forEach { glyph ->
            val last = cells.lastOrNull()
            if (last != null && kotlin.math.abs(last.first().bounds.centerX() - glyph.bounds.centerX()) <= band / 3) {
                last += glyph
            } else {
                cells += mutableListOf(glyph)
            }
        }
        if (cells.size != 4 || cells.any { it.size != 1 }) return null
        return cells.joinToString("") { it.single().textValue }
    }
}

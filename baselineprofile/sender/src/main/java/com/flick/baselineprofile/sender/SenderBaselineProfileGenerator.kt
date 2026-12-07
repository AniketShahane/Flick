package com.flick.baselineprofile.sender

import android.os.Build
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Records the classes and methods ART should compile ahead of time for the phone app.
 *
 * Every interaction here is best-effort. The generator runs against whatever library the
 * connected phone actually has, and it must not fail a journey just because a control was
 * not on screen — a short profile is still a valid profile, an aborted run is not.
 */
@RunWith(AndroidJUnit4::class)
class SenderBaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun startup() {
        assumeTrue(Build.VERSION.SDK_INT >= MIN_CAPTURE_SDK)
        rule.collect(packageName = SENDER_PACKAGE, includeInStartupProfile = true) {
            grantRuntimePermissions()
            device.pressHome()
            startActivityAndWait()
            awaitAppWindow()
            // A paired phone opens on Library, and that is the start nearly every launch
            // makes. The phone generating this is usually unpaired and opens on Devices, so
            // the startup profile walks to Library and waits for its first read; on a paired
            // phone the tap lands on the tab already showing.
            if (tapLabelled("Library")) awaitLibraryRead()
        }
    }

    @Test
    fun journeys() {
        assumeTrue(Build.VERSION.SDK_INT >= MIN_CAPTURE_SDK)
        rule.collect(packageName = SENDER_PACKAGE) {
            grantRuntimePermissions()
            device.pressHome()
            startActivityAndWait()
            awaitAppWindow()
            // With no TV paired the app opens on Devices, where none of the journeys below exist.
            if (tapLabelled("Library")) device.waitForIdle()

            scrollLibraryGrid()
            openFilmDetail()
            openNowPlayingRemote()
            openMetricsAndSubtitlesSheets()
            visitDevicesAndSettings()
        }
    }
}

private const val SENDER_PACKAGE = "com.flick.sender"

/** Below API 28 the platform exposes no way to dump ART's profile. */
private const val MIN_CAPTURE_SDK = 28

private const val WAIT_MS = 5_000L

/**
 * The library is MediaStore-backed, so without these grants every journey after cold start
 * would profile the empty state instead of the grid it exists to warm up.
 */
private fun MacrobenchmarkScope.grantRuntimePermissions() {
    val permissions = listOf(
        "android.permission.READ_MEDIA_VIDEO",
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.POST_NOTIFICATIONS",
    )
    permissions.forEach { permission ->
        runCatching { device.executeShellCommand("pm grant $packageName $permission") }
    }
}

private fun MacrobenchmarkScope.awaitAppWindow() {
    device.wait(Until.hasObject(By.pkg(packageName).depth(0)), WAIT_MS)
    device.waitForIdle()
}

private fun MacrobenchmarkScope.scrollLibraryGrid() {
    val grid = device.wait(Until.findObject(By.pkg(packageName).scrollable(true)), WAIT_MS) ?: return
    // Keep the gesture off the edges: the shell floats a nav pill over the bottom of the
    // route and the system back gesture owns the sides, either of which eats the fling.
    runCatching { grid.setGestureMarginPercentage(0.15f) }
    repeat(3) {
        runCatching { grid.fling(Direction.DOWN) }
        device.waitForIdle()
    }
    repeat(2) {
        runCatching { grid.fling(Direction.UP) }
        device.waitForIdle()
    }
}

/** Best-effort: an empty or unreadable library still yields a profile, just a shorter one. */
private fun MacrobenchmarkScope.awaitLibraryRead() {
    device.wait(Until.gone(By.textContains("READING YOUR LIBRARY")), LIBRARY_WAIT_MS)
    device.waitForIdle()
}

private const val LIBRARY_WAIT_MS = 20_000L

/** Tiles carry the film's own name as their description, so match on shape, not on text. */
private fun MacrobenchmarkScope.openFilmDetail() {
    // Several round trips: the card flip, the page's entrance and the hand-back each run
    // different code on the way in and out, and a second pass reaches the warm-cache paths.
    // Found again each pass: the grid recomposes on the way back and drops the old node.
    repeat(FLIP_ROUND_TRIPS) { pass ->
        // Only a film tile carries a running time; the largest clickable can be a banner instead.
        val tile = device.findObjects(By.pkg(packageName).clickable(true).hasDescendant(By.text(RUNTIME)))
            .maxByOrNull { it.describedArea() }
            ?.takeIf { it.describedArea() > 0 }
            ?: return
        runCatching { tile.click() }
        device.wait(Until.hasObject(By.pkg(packageName).depth(0)), WAIT_MS)
        device.waitForIdle()
        Thread.sleep(FLIP_SETTLE_MS)
        if (pass == 0) openStoryCard()
        device.pressBack()
        device.waitForIdle()
        Thread.sleep(FLIP_SETTLE_MS)
    }
}

/**
 * The story card: drawn in by pushing the detail page's poster left. It exists only for a film
 * TMDB matched with a synopsis (a build with a TMDB key, the posters setting on, a film-named
 * file), so on any other library the swipe is a no-op and the card's code stays unprofiled.
 * Closed by its own disc rather than Back, so the page's Back below still leaves the detail.
 */
private fun MacrobenchmarkScope.openStoryCard() {
    val width = device.displayWidth
    val y = (device.displayHeight * STORY_SWIPE_HEIGHT).toInt()
    runCatching { device.swipe((width * 0.8f).toInt(), y, (width * 0.15f).toInt(), y, STORY_SWIPE_STEPS) }
    device.waitForIdle()
    Thread.sleep(FLIP_SETTLE_MS)
    val close = device.findObject(By.pkg(packageName).desc("Close the synopsis")) ?: return
    runCatching { close.click() }
    device.waitForIdle()
    Thread.sleep(FLIP_SETTLE_MS)
}

/** About where the detail page's poster sits on a portrait phone. */
private const val STORY_SWIPE_HEIGHT = 0.45f
private const val STORY_SWIPE_STEPS = 24

private val RUNTIME = java.util.regex.Pattern.compile("""\d+(:\d\d)+""")

private const val FLIP_ROUND_TRIPS = 3

/** Longer than either leg of the flip, so each pass records a whole open and a whole return. */
private const val FLIP_SETTLE_MS = 1_200L

private fun MacrobenchmarkScope.openNowPlayingRemote() {
    tapLabelled("Remote", "Now playing", "Flicked from")
    device.waitForIdle()
}

private fun MacrobenchmarkScope.openMetricsAndSubtitlesSheets() {
    if (tapLabelled("Metrics", "Stream metrics", "Signal & quality")) {
        device.waitForIdle()
        device.pressBack()
        device.waitForIdle()
    }
    if (tapLabelled("Subs", "Subtitles")) {
        device.waitForIdle()
        device.pressBack()
        device.waitForIdle()
    }
}

private fun MacrobenchmarkScope.visitDevicesAndSettings() {
    tapLabelled("Devices")
    device.waitForIdle()
    tapLabelled("Settings")
    device.waitForIdle()
    tapLabelled("Library")
    device.waitForIdle()
}

/**
 * Clicks the first clickable node whose text or description contains any of the labels,
 * case-insensitively. Returns false when nothing matched so callers can move on: these are
 * product strings and are allowed to change without breaking profile generation.
 */
private fun MacrobenchmarkScope.tapLabelled(vararg labels: String): Boolean {
    val needles = labels.map { it.lowercase() }
    fun List<UiObject2>.labelled() = firstOrNull { node ->
        val haystack = node.labelText()
        needles.any { haystack.contains(it) }
    }
    // A nav tab's label is a child of its clickable node; clicking the label lands on the tab.
    val target = device.findObjects(By.pkg(packageName).clickable(true)).labelled()
        ?: device.findObjects(By.pkg(packageName)).labelled()
        ?: return false
    return runCatching { target.click() }.isSuccess
}

/** UiObject2 reads go through the accessibility tree and throw once the node is recycled. */
private fun UiObject2.labelText(): String = runCatching {
    "${text.orEmpty()} ${contentDescription.orEmpty()}".lowercase()
}.getOrDefault("")

private fun UiObject2.describedArea(): Long = runCatching {
    visibleBounds.width().toLong() * visibleBounds.height().toLong()
}.getOrDefault(0L)

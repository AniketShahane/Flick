package com.flick.sender.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.flick.sender.ui.theme.FlickTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The library's tiles, moved by the screen's own [libraryTileMotion] and [rememberLibraryEntrance]
 * on the screen's own grid state, drawn for real and read back pixel by pixel. Every tile is a
 * solid red card on white, so a sixth of the grid with no red in it is a sixth where the tiles
 * that are there are not being drawn.
 *
 * The 2026-12-24 report: a library read that landed inside the entrance (a resume, a pull, the
 * TV's refresh) left the entrance open for good, and from then on every tile scrolled into view
 * waited its stagger invisible. A fast fling showed an empty page, and scrolling back looked like
 * the library loading every tile again.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h900dp-xxhdpi")
class LibraryEntranceTest {
    @get:Rule val rule = createComposeRule()

    private val loading = mutableStateOf(true)
    private val items = mutableStateOf((0 until TileCount).toList())
    private lateinit var uiState: LibraryUiState
    private lateinit var scope: CoroutineScope

    @Test
    fun aReadLandingInsideTheEntranceNeverHidesTilesScrolledToLater() {
        compose()
        firstPaint()
        rule.mainClock.advanceTimeBy(400)
        reread()
        rule.mainClock.advanceTimeBy(3_000)
        jumpTo(250)

        fling(deltaPx = -160f, frames = 30) { frame -> assertDrawn("frame $frame of a fling up") }
        fling(deltaPx = 160f, frames = 30) { frame -> assertDrawn("frame $frame of a fling down") }
    }

    @Test
    fun aScrollInsideTheEntranceShowsEveryTileAtOnce() {
        compose()
        firstPaint()
        rule.mainClock.advanceTimeBy(100)

        fling(deltaPx = 160f, frames = 30) { frame ->
            // The scroll reaches the window on the frame after it starts, and the tiles waiting
            // their turn on the frame after that.
            if (frame > 3) assertDrawn("frame $frame of a fling started during the entrance")
        }
    }

    @Test
    fun aReadAfterTheEntranceNeverHidesATile() {
        compose()
        firstPaint()
        rule.mainClock.advanceTimeBy(3_000)
        jumpTo(120)

        set(loading, true)
        repeat(6) { frame ->
            rule.mainClock.advanceTimeByFrame()
            assertDrawn("frame $frame of a re-read")
        }
        // A read publishes a new list of the same rows.
        set(items, items.value.toList())
        set(loading, false)
        fling(deltaPx = -160f, frames = 20) { frame -> assertDrawn("frame $frame after a re-read") }
    }

    @Test
    fun theFirstPaintStillArrivesInSequence() {
        compose()
        firstPaint()
        repeat(3) { rule.mainClock.advanceTimeByFrame() }
        val arriving = redShares()
        assertTrue("the first tiles are held for their entrance: $arriving", arriving.average() < 0.4)

        rule.mainClock.advanceTimeBy(StaggerWindowMs + 500)
        assertDrawn("once the entrance is over")
    }

    private fun compose() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            FlickTheme(dynamicColor = false) {
                uiState = rememberLibraryUiState()
                scope = rememberCoroutineScope()
                val rows = items.value
                val entrance = rememberLibraryEntrance(
                    uiState = uiState,
                    ready = !loading.value && rows.isNotEmpty(),
                    reduceMotion = false,
                )
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(150.dp),
                    state = uiState.grid,
                    modifier = Modifier.fillMaxSize().background(Color.White).testTag(GridTag),
                    contentPadding = PaddingValues(20.dp),
                    horizontalArrangement = Arrangement.spacedBy(13.dp),
                    verticalArrangement = Arrangement.spacedBy(13.dp),
                ) {
                    itemsIndexed(rows, key = { _, row -> row }) { index, _ ->
                        Box(
                            Modifier
                                .libraryTileMotion(scope = this, index = index, entrance = entrance)
                                .fillMaxWidth()
                                .aspectRatio(1.4f)
                                .background(Color.Red),
                        )
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(300)
    }

    /** MediaStore answers: the read that the entrance waits for. */
    private fun firstPaint() {
        set(loading, false)
        rule.mainClock.advanceTimeByFrame()
    }

    private fun reread() {
        set(loading, true)
        rule.mainClock.advanceTimeBy(100)
        set(loading, false)
    }

    private fun jumpTo(index: Int) {
        rule.runOnIdle { runBlocking { uiState.grid.scrollToItem(index) } }
        rule.mainClock.advanceTimeBy(1_000)
    }

    /** A scroll the grid knows is in progress, as a finger's is, moving [deltaPx] a frame. */
    private fun fling(deltaPx: Float, frames: Int, onFrame: (Int) -> Unit) {
        rule.runOnUiThread {
            scope.launch {
                uiState.grid.scroll {
                    repeat(frames) {
                        scrollBy(deltaPx)
                        withFrameNanos { }
                    }
                }
            }
        }
        for (frame in 1..frames) {
            rule.mainClock.advanceTimeByFrame()
            onFrame(frame)
        }
        rule.mainClock.advanceTimeBy(500)
    }

    private fun <T> set(state: MutableState<T>, value: T) {
        rule.runOnUiThread {
            state.value = value
            Snapshot.sendApplyNotifications()
        }
    }

    private fun assertDrawn(moment: String) {
        val shares = redShares()
        assertTrue(
            "every part of the grid shows its tiles $moment: ${shares.joinToString { "%.2f".format(it) }}",
            shares.all { it > 0.5 },
        )
    }

    /** The share of red in each sixth of the grid, top to bottom. */
    private fun redShares(): List<Double> {
        val image = rule.onNodeWithTag(GridTag).captureToImage().toPixelMap()
        val red = IntArray(Bands)
        val all = IntArray(Bands)
        for (y in 0 until image.height step SampleStep) {
            val band = (y * Bands / image.height).coerceAtMost(Bands - 1)
            for (x in 0 until image.width step SampleStep) {
                val pixel = image[x, y]
                all[band]++
                if (pixel.red > 0.6f && pixel.green < 0.4f && pixel.blue < 0.4f) red[band]++
            }
        }
        return red.indices.map { red[it].toDouble() / all[it] }
    }

    private companion object {
        const val GridTag = "grid"
        const val TileCount = 400
        const val Bands = 6
        const val SampleStep = 4
    }
}

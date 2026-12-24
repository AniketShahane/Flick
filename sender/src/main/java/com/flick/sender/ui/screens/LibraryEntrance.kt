package com.flick.sender.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The window in which the grid's first tiles arrive in sequence: open on the first paint after
 * MediaStore resolves, closed for good after [StaggerWindowMs] or at the first scroll. A tile
 * composed while it is open waits its turn invisible, so a window left open hides every tile the
 * grid composes from then on and the library reads as loading each one again: it must close
 * however the coroutine that opened it ends.
 */
@Stable
internal class LibraryEntrance {
    /** Tiles composed, or still composed, while this is true join the entrance. */
    var open by mutableStateOf(false)
        private set

    /** A scroll ended the window early: every tile still waiting is shown where it is. */
    var cut by mutableStateOf(false)
        private set

    internal suspend fun play(scrolling: suspend () -> Unit) {
        open = true
        try {
            val scrolled = withTimeoutOrNull(StaggerWindowMs) { scrolling() } != null
            if (scrolled) cut = true
        } finally {
            open = false
        }
    }
}

/**
 * The entrance plays once, on the first paint after MediaStore resolves with something to show,
 * and the latch it spends is [uiState]'s, so a route change cannot replay it.
 *
 * Keyed on [uiState] alone, never on [ready] or [reduceMotion]: a library read can land inside
 * the window (a resume, a pull, the TV asking for a refresh), and an effect restarted by it would
 * find the latch spent and never reach the end of the window it opened.
 */
@Composable
internal fun rememberLibraryEntrance(
    uiState: LibraryUiState,
    ready: Boolean,
    reduceMotion: Boolean,
): LibraryEntrance {
    val entrance = remember(uiState) { LibraryEntrance() }
    val readyNow by rememberUpdatedState(ready)
    val reduceMotionNow by rememberUpdatedState(reduceMotion)
    LaunchedEffect(uiState, entrance) {
        if (uiState.entrancePlayed) return@LaunchedEffect
        snapshotFlow { readyNow }.first { it }
        uiState.entrancePlayed = true
        if (reduceMotionNow) return@LaunchedEffect
        entrance.play { snapshotFlow { uiState.grid.isScrollInProgress }.first { it } }
    }
    return entrance
}

/**
 * Everything that moves a library tile as a whole: the lazy grid's own insert, remove and reorder
 * animation, then the one-time entrance. A tile the grid composes because it was scrolled to must
 * be drawn at full opacity on its first frame.
 */
@Composable
internal fun Modifier.libraryTileMotion(
    scope: LazyGridItemScope,
    index: Int,
    entrance: LibraryEntrance,
): Modifier {
    val motionScheme = MaterialTheme.motionScheme
    return with(scope) {
        this@libraryTileMotion.animateItem(
            fadeInSpec = motionScheme.defaultEffectsSpec(),
            placementSpec = motionScheme.defaultSpatialSpec(),
            fadeOutSpec = motionScheme.fastEffectsSpec(),
        )
    }.staggeredEntrance(index = index, entrance = entrance)
}

/**
 * A graphicsLayer transform only: the lazy grid's own placement must never see moving bounds.
 *
 * The window decides which tiles are part of the entrance, not which of them are allowed to
 * finish it: a tile that has joined keeps its layer until its OWN spring is home, or until a
 * scroll cuts the entrance short, which shows it at once.
 */
@Composable
private fun Modifier.staggeredEntrance(index: Int, entrance: LibraryEntrance): Modifier {
    val spec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val armed = entrance.open
    val progress = remember { Animatable(0f) }
    var rising by remember { mutableStateOf(false) }
    // Keyed on the arming edge and on this tile's own flight, never on the window closing
    // alone: re-keying it while the spring is running would cancel it mid-dip.
    LaunchedEffect(armed || rising) {
        if (!armed) return@LaunchedEffect
        rising = true
        coroutineScope {
            val rise = launch {
                delay(index.coerceAtMost(StaggerCapIndex) * StaggerStepMs)
                progress.animateTo(1f, spec)
            }
            val cut = launch {
                snapshotFlow { entrance.cut }.first { it }
                rise.cancel()
            }
            rise.join()
            cut.cancel()
        }
        progress.snapTo(1f)
        rising = false
    }
    if (!armed && !rising) return this
    return graphicsLayer {
        // Modulated per draw op rather than through a buffer. Under the default strategy an
        // alpha below 1 has the whole tile rasterized offscreen and composited back — a
        // megabyte and a half of RGBA per tile per frame, on up to twelve tiles at once, on
        // the one frame budget in the app's life that is already carrying a MediaStore walk
        // and a 4K frame extract. That buffer is also sized to the tile's bounds, which cuts
        // off the shadow the poster deliberately casts outside them.
        compositingStrategy = CompositingStrategy.ModulateAlpha
        val p = progress.value
        // Clamped: the spatial spring overshoots by design and opacity must not.
        alpha = p.coerceIn(0f, 1f)
        translationY = (1f - p) * StaggerRiseDp.toPx()
    }
}

// Entrance stagger: one step per tile up to the twelfth, which is roughly two screens
// on the widest column count — beyond that the sequence reads as loading, not arrival.
private const val StaggerStepMs = 35L
private const val StaggerCapIndex = 12
private val StaggerRiseDp = 18.dp

// Long enough for the capped sequence plus its settle. After this the grid is a grid:
// a tile the lazy list recomposes on scroll has not just arrived.
internal const val StaggerWindowMs = 1_200L

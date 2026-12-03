package com.flick.sender.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flick.sender.media.EpisodeMark
import com.flick.sender.media.Synopsis
import com.flick.sender.ui.components.RuntimeChip
import com.flick.sender.ui.screens.IntertitleCard
import com.flick.sender.ui.theme.CinemaDeep
import com.flick.sender.ui.theme.FlickCinematicTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The runtime chip and the synopsis intertitle drawn with seeded data, without TMDB. Writes what it draws
 * to the app's external files dir (`looks/`) for judging by eye.
 */
@RunWith(AndroidJUnit4::class)
class FilmFactsLookTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val details = Synopsis(
        year = 1999,
        episode = null,
        title = "The Matrix",
        episodeName = null,
        overview = "A computer hacker learns from mysterious rebels about the true nature of his " +
            "reality and his role in the war against its controllers.",
        tagline = "Believe the unbelievable.",
        episodeOwn = false,
    )

    /** An episode's card: seeded, invented copy in the shape TMDB gives it. */
    private val episode = Synopsis(
        year = null,
        episode = EpisodeMark(season = 2, episode = 1),
        title = "Example Show",
        episodeName = "The Long Way Back to the Office",
        overview = "A year after the incident, a returning employee finds the floor rebuilt, " +
            "a new manager waiting, and a door that was never there before.",
        tagline = null,
        episodeOwn = true,
    )

    @Test
    fun atDoubleFontTheRuntimeChipStaysInsideItsRow() {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                FlickCinematicTheme {
                    Box(Modifier.width(336.dp).background(CinemaDeep).padding(8.dp).testTag("row")) {
                        RuntimeChip(text = "2h 16m", known = true)
                    }
                }
            }
        }
        val row = composeRule.onNodeWithTag("row").getBoundsInRoot()
        val chip = composeRule.onNodeWithContentDescription("Running time 2h 16m").assertIsDisplayed().getBoundsInRoot()
        assertTrue("runtime inside the row", chip.left >= row.left && chip.right <= row.right)
        save("runtime-font2x")
    }

    /** A poster stand-in with a dominant green and a vivid streak, so the inks are the poster's. */
    private fun posterArt(): IntertitleLook {
        val bitmap = Bitmap.createBitmap(300, 450, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.rgb(6, 32, 14))
        val paint = android.graphics.Paint()
        for (x in 0 until 300 step 21) {
            paint.color = android.graphics.Color.rgb(40, 220, 90)
            canvas.drawRect(x.toFloat(), 0f, x + 4f, 450f, paint)
        }
        paint.color = android.graphics.Color.rgb(230, 240, 230)
        canvas.drawRect(40f, 380f, 260f, 410f, paint)
        return IntertitleLook.from(bitmap, IntSize(220, 330))
    }

    @Test
    fun intertitleCardReadsWithEveryPart() {
        val inks = IntertitleInks(posterArt())
        composeRule.setContent {
            FlickCinematicTheme {
                Box(Modifier.size(width = 300.dp, height = 700.dp).background(inks.ground()).padding(30.dp)) {
                    IntertitleCard(synopsis = details, inks = inks)
                }
            }
        }
        composeRule.onNodeWithText("The Matrix").assertIsDisplayed()
        composeRule.onNodeWithText("Believe the unbelievable.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("1999").assertIsDisplayed()
        save("intertitle-card")
    }

    @Test
    fun episodeCardReadsItsPlaceItsShowAndItsOwnName() {
        val inks = IntertitleInks(posterArt())
        composeRule.setContent {
            FlickCinematicTheme {
                // The card's column on a 384 dp phone: 134 dp in, 12 dp from the edge.
                Box(Modifier.size(width = 238.dp, height = 700.dp).background(inks.ground()).testTag("seat")) {
                    IntertitleCard(synopsis = episode, inks = inks, modifier = Modifier.testTag("card"))
                }
            }
        }
        val mark = composeRule.onNodeWithContentDescription("Season 2, episode 1").assertIsDisplayed().getBoundsInRoot()
        // 14 sp on an 18 sp line: two lines would be 36 dp.
        assertTrue("episode line on one line", mark.bottom - mark.top < 30.dp)
        composeRule.onNodeWithText("Example Show").assertIsDisplayed()
        composeRule.onNodeWithText("The Long Way Back to the Office").assertIsDisplayed()
        composeRule.onNodeWithText("About the show").assertDoesNotExist()
        save("intertitle-card-episode")
    }

    @Test
    fun episodeCardOnItsShowsPremiseSaysWhoseItIs() {
        val inks = IntertitleInks(posterArt())
        val fallback = episode.copy(overview = details.overview, tagline = "Believe the unbelievable.", episodeOwn = false)
        composeRule.setContent {
            FlickCinematicTheme {
                Box(Modifier.size(width = 238.dp, height = 700.dp).background(inks.ground())) {
                    IntertitleCard(synopsis = fallback, inks = inks)
                }
            }
        }
        composeRule.onNodeWithText("About the show").assertIsDisplayed()
        composeRule.onNodeWithText("Believe the unbelievable.").assertIsDisplayed()
        save("intertitle-card-episode-fallback")
    }

    @Test
    fun atDoubleFontALongOverviewScrollsInsideTheCard() {
        val inks = IntertitleInks(posterArt())
        val long = details.copy(overview = List(6) { details.overview }.joinToString(" "))
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                FlickCinematicTheme {
                    Box(
                        Modifier.size(width = 300.dp, height = 600.dp).background(inks.ground()).padding(30.dp).testTag("seat"),
                    ) {
                        IntertitleCard(synopsis = long, inks = inks, modifier = Modifier.testTag("card"))
                    }
                }
            }
        }
        val seat = composeRule.onNodeWithTag("seat").getBoundsInRoot()
        val card = composeRule.onNodeWithTag("card").getBoundsInRoot()
        assertTrue("card inside its seat", card.top >= seat.top && card.bottom <= seat.bottom)
        save("intertitle-card-font2x")
    }

    private fun save(name: String) {
        composeRule.waitForIdle()
        val bitmap = composeRule.onNode(isRoot()).captureToImage()
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir("looks") ?: return
        File(dir, "$name.png").outputStream().use { bitmap.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}

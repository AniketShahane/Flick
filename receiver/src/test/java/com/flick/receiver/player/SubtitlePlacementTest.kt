package com.flick.receiver.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SubtitlePlacementTest {

    private val screenWidth = 1920
    private val screenHeight = 1080

    /** The picture rect `RESIZE_MODE_FIT` gives a film of [aspect] on the 1080p screen; `AspectRatioFrameLayout` truncates. */
    private fun fitted(aspect: Float): Pair<Int, Int> {
        val height = minOf(screenHeight, (screenWidth / aspect).toInt())
        val top = (screenHeight - height) / 2
        return top to top + height
    }

    /** Media3's `SubtitlePainter` arithmetic for a cue with no line. */
    private fun textBottom(pictureTop: Int, pictureBottom: Int, fraction: Float): Int =
        pictureBottom - (((pictureBottom - pictureTop) * fraction).toInt())

    private fun place(aspect: Float, line: Int): SubtitlePlacement {
        val (top, bottom) = fitted(aspect)
        return subtitlePlacement(screenHeight, top, bottom, line)
    }

    @Test
    fun theDefaultIsMedia3sOwn() {
        assertEquals(0.08f, PICTURE_BOTTOM_PADDING_FRACTION, 0f)
    }

    @Test
    fun aFullScreenPictureKeepsTodaysPlacement() {
        assertEquals(PICTURE_PLACEMENT, place(16f / 9f, line = 68))
        assertEquals(PICTURE_PLACEMENT, subtitlePlacement(screenHeight, 0, screenHeight, 51))
    }

    @Test
    fun narrowBandsKeepTodaysPlacement() {
        assertEquals(PICTURE_PLACEMENT, place(1.85f, line = 66))
        assertEquals(PICTURE_PLACEMENT, place(2.00f, line = 61))
        // A small line still needs the safe area plus clearance: 2.00 leaves 60 px.
        assertEquals(PICTURE_PLACEMENT, place(2.00f, line = 10))
    }

    @Test
    fun scopeAtMediumGoesIntoTheBandOnTheSafeAreaLine() {
        val placement = subtitlePlacement(screenHeight, pictureTopPx = 138, pictureBottomPx = 941, lineHeightPx = 51)
        assertEquals(SubtitlePlacementMode.Band, placement.mode)
        val bottom = textBottom(138, 941, placement.bottomPaddingFraction)
        assertTrue("text bottom $bottom", abs(bottom - (screenHeight - 54)) <= 1)
        assertTrue(bottom <= screenHeight - 54)
    }

    @Test
    fun scopeAtLargeStillFitsTheBand() {
        assertEquals(SubtitlePlacementMode.Band, place(2.39f, line = 64).mode)
    }

    @Test
    fun aLineTooTallForTheBandStaysOnThePicture() {
        assertEquals(PICTURE_PLACEMENT, place(2.39f, line = 80))
    }

    @Test
    fun theBandNeverRaisesACueAndAlwaysClearsThePicture() {
        for (pictureHeight in 600..1080 step 3) {
            val top = (screenHeight - pictureHeight) / 2
            val bottom = top + pictureHeight
            for (line in 20..90 step 7) {
                val placement = subtitlePlacement(screenHeight, top, bottom, line)
                if (placement.mode != SubtitlePlacementMode.Band) {
                    assertEquals(PICTURE_PLACEMENT, placement)
                    continue
                }
                val today = textBottom(top, bottom, PICTURE_BOTTOM_PADDING_FRACTION)
                val band = textBottom(top, bottom, placement.bottomPaddingFraction)
                assertTrue("picture $pictureHeight line $line: $band above today's $today", band >= today)
                assertTrue("picture $pictureHeight line $line: inside the safe area", band <= screenHeight - 54)
                val clearance = line * BAND_CLEARANCE_LINE_FRACTION
                assertTrue(
                    "picture $pictureHeight line $line: plate top ${band - line} over the picture",
                    band - line >= bottom + clearance - 1,
                )
            }
        }
    }

    @Test
    fun aPillarboxHasNoBottomBand() {
        assertEquals(PICTURE_PLACEMENT, place(4f / 3f, line = 68))
        assertEquals(PICTURE_PLACEMENT, place(9f / 16f, line = 68))
    }

    @Test
    fun degenerateGeometryKeepsTodaysPlacement() {
        assertEquals(PICTURE_PLACEMENT, subtitlePlacement(0, 0, 0, 51))
        assertEquals(PICTURE_PLACEMENT, subtitlePlacement(-1, 0, 10, 51))
        assertEquals(PICTURE_PLACEMENT, subtitlePlacement(screenHeight, 500, 500, 51))
        assertEquals(PICTURE_PLACEMENT, subtitlePlacement(screenHeight, 600, 500, 51))
        assertEquals(PICTURE_PLACEMENT, subtitlePlacement(screenHeight, 138, 941, 0))
        assertEquals(PICTURE_PLACEMENT, subtitlePlacement(screenHeight, 138, 941, -5))
        assertEquals(PICTURE_PLACEMENT, subtitlePlacement(screenHeight, 138, 1200, 51))
    }
}

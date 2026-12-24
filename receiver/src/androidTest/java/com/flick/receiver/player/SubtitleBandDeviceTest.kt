package com.flick.receiver.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.text.TextPaint
import android.util.Log
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.accessibility.CaptioningManager
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import androidx.media3.common.text.Cue
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flick.receiver.R
import com.flick.receiver.ui.screens.SubtitleSize
import com.flick.receiver.ui.theme.FlickColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Where the TV draws cues on a real `PlayerView`, configured exactly as the playback surface
 * configures it, read back from the view's own pixels. No player is needed: the picture rect
 * is the content frame's aspect, and cues are handed to the subtitle view directly. The
 * captions are the only near-white pixels on screen; the picture is the black shutter and the
 * band is the playback canvas.
 */
@RunWith(AndroidJUnit4::class)
class SubtitleBandDeviceTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val sizePreference = SubtitleSizePreference()
    private var hosted: PlayerView? = null
    private var bandFit: SubtitleBandFit? = null
    private var turned by mutableStateOf(false)

    private val player get() = hosted ?: error("the PlayerView was never composed")
    private val subtitles: SubtitleView get() = player.subtitleView ?: error("the PlayerView has no subtitle view")
    private val frame: AspectRatioFrameLayout
        get() = player.findViewById(androidx.media3.ui.R.id.exo_content_frame)

    @Before
    fun hostThePlayerView() {
        composeRule.setContent {
            // The playback surface's two players: SurfaceView under FIT, and the TextureView
            // a turned film plays on, under FILL.
            key(turned) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        val view = if (turned) {
                            LayoutInflater.from(context).inflate(R.layout.player_view_turned, null) as PlayerView
                        } else {
                            PlayerView(context)
                        }
                        view.apply {
                            useController = false
                            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                            resizeMode = if (turned) {
                                AspectRatioFrameLayout.RESIZE_MODE_FILL
                            } else {
                                AspectRatioFrameLayout.RESIZE_MODE_FIT
                            }
                            setBackgroundColor(FlickColor.CanvasPlayback.toArgb())
                            bandFit = configureSubtitles(
                                context.getSystemService(CaptioningManager::class.java),
                                sizePreference,
                            )
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        }.also { hosted = it }
                    },
                )
            }
        }
        composeRule.waitForIdle()
        assertNotNull("configureSubtitles did not take the subtitles out of the content frame", bandFit)
    }

    @Test
    fun theSubtitleViewSitsBesideTheContentFrame() {
        onMain {
            assertSame("subtitle view parent", player, subtitles.parent)
            assertEquals("subtitle view children", 1, subtitles.childCount)
            assertEquals("subtitle view index", player.indexOfChild(frame) + 1, player.indexOfChild(subtitles))
            assertEquals(player.width, subtitles.width)
            assertEquals(player.height, subtitles.height)
        }
        log("structure parent=PlayerView children=1")
    }

    @Test
    fun aPlainLineOnAScopeFilmSitsInTheBand() {
        val picture = showPicture(SCOPE)
        val glyphs = render(listOf(Cue.Builder().setText("Night falls, gently").build()))
        val safeLine = picture.viewHeight - picture.viewHeight * 0.05f
        log("scope-line $picture glyphs=$glyphs mode=${bandFit?.placement?.mode} line=${bandFit?.lineHeightPx}")
        assertEquals(SubtitlePlacementMode.Band, bandFit?.placement?.mode)
        assertTrue("glyph top ${glyphs.top} not below the picture bottom ${picture.bottom}", glyphs.top >= picture.bottom)
        assertTrue("glyph bottom ${glyphs.bottom} below the safe area $safeLine", glyphs.bottom < safeLine)
    }

    @Test
    fun aFullScreenPictureKeepsTodaysPlace() {
        val picture = showPicture(16f / 9f)
        val glyphs = render(listOf(Cue.Builder().setText("HELLO THERE").build()))
        val baseline = todaysBaseline(picture)
        log("full-line $picture glyphs=$glyphs baseline=$baseline mode=${bandFit?.placement?.mode}")
        assertEquals(SubtitlePlacementMode.Picture, bandFit?.placement?.mode)
        assertTrue("capitals end at ${glyphs.bottom}, today's baseline is $baseline", abs(glyphs.bottom - baseline) <= 3)
        val centre = (glyphs.left + glyphs.right) / 2
        assertTrue("line centred at $centre", abs(centre - picture.viewWidth / 2) <= 6)
    }

    @Test
    fun aPositionedCueStaysOnThePicture() {
        val picture = showPicture(SCOPE)
        val cue = Cue.Builder()
            .setText("TOP LINE")
            .setLine(0.1f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .build()
        val glyphs = render(listOf(cue))
        // SubtitlePainter.setupTextLayout for LINE_TYPE_FRACTION / ANCHOR_TYPE_START, in the
        // picture's box; the first line's baseline sits the font's top below the layout's top.
        val textTop = Math.round(picture.height * 0.1f) + picture.top
        val baseline = textTop - metrics().top
        log("positioned $picture glyphs=$glyphs textTop=$textTop baseline=$baseline")
        assertTrue("glyph top ${glyphs.top} above the cue's own line $textTop", glyphs.top >= textTop)
        assertTrue("capitals end at ${glyphs.bottom}, the cue's baseline is $baseline", abs(glyphs.bottom - baseline) <= 2)
    }

    @Test
    fun aTallCueKeepsItsBottomLineInTheBand() {
        val picture = showPicture(SCOPE)
        val glyphs = render(listOf(Cue.Builder().setText("ONE\nTWO\nTHREE").build()))
        val lastLineTop = glyphs.lastLineTop
        log("three-lines $picture glyphs=$glyphs lastLineTop=$lastLineTop")
        assertTrue("bottom line starts at $lastLineTop, over the picture ending ${picture.bottom}", lastLineTop >= picture.bottom)
        assertTrue("top line starts at ${glyphs.top}, not over the picture", glyphs.top < picture.bottom)
        assertTrue("glyphs reach into the top band at ${glyphs.top}", glyphs.top > picture.top)
    }

    @Test
    fun aBitmapCueStaysOnThePicture() {
        val picture = showPicture(SCOPE)
        val image = Bitmap.createBitmap(100, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val cue = Cue.Builder()
            .setBitmap(image)
            .setPosition(0.5f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
            .setLine(0.8f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_END)
            .setSize(0.3f)
            .build()
        val glyphs = render(listOf(cue))
        // SubtitlePainter.setupBitmapLayout, in the picture's box.
        val width = Math.round(picture.width * 0.3f)
        val height = Math.round(width * 40f / 100f)
        val bottom = Math.round(picture.top + picture.height * 0.8f)
        val left = Math.round(picture.left + picture.width * 0.5f - width / 2)
        log("bitmap $picture glyphs=$glyphs expected=$left,${bottom - height}-${left + width},$bottom")
        assertTrue("bitmap top ${glyphs.top}", abs(glyphs.top - (bottom - height)) <= 2)
        assertTrue("bitmap bottom ${glyphs.bottom}", abs(glyphs.bottom + 1 - bottom) <= 2)
        assertTrue("bitmap left ${glyphs.left}", abs(glyphs.left - left) <= 2)
        assertTrue("bitmap right ${glyphs.right}", abs(glyphs.right + 1 - (left + width)) <= 2)
        assertTrue("bitmap outside the picture", glyphs.top >= picture.top && glyphs.bottom < picture.bottom)
    }

    @Test
    fun aLargeLineOnAScopeFilmStillSitsInTheBand() {
        val picture = showPicture(SCOPE)
        val mediumPx = bandFit!!.textSizePx
        onMain { sizePreference.update(SubtitleSize.Large.scale) }
        instrumentation.waitForIdleSync()
        val glyphs = render(listOf(Cue.Builder().setText("Night falls, gently").build()))
        val largePx = bandFit!!.textSizePx
        val safeLine = picture.viewHeight - picture.viewHeight * 0.05f
        log("scope-large $picture glyphs=$glyphs textPx=$mediumPx->$largePx line=${bandFit?.lineHeightPx}")
        assertTrue("Large $largePx is not larger than Medium $mediumPx", largePx > mediumPx * 1.2f)
        assertEquals(SubtitlePlacementMode.Band, bandFit?.placement?.mode)
        assertTrue("glyph top ${glyphs.top} not below the picture bottom ${picture.bottom}", glyphs.top >= picture.bottom)
        assertTrue("glyph bottom ${glyphs.bottom} below the safe area $safeLine", glyphs.bottom < safeLine)
    }

    @Test
    fun theSameViewGoesBackToTodaysPlaceWhenTheBandCloses() {
        val scope = showPicture(SCOPE)
        val inBand = render(listOf(Cue.Builder().setText("HELLO THERE").build()))
        log("band-to-picture scope $scope glyphs=$inBand mode=${bandFit?.placement?.mode}")
        assertEquals(SubtitlePlacementMode.Band, bandFit?.placement?.mode)
        assertTrue("glyph top ${inBand.top} not below the picture bottom ${scope.bottom}", inBand.top >= scope.bottom)
        for (aspect in listOf(16f / 9f, FLAT)) {
            val picture = showPicture(aspect)
            val glyphs = render(listOf(Cue.Builder().setText("HELLO THERE").build()))
            val baseline = todaysBaseline(picture)
            log("band-to-picture $aspect $picture glyphs=$glyphs baseline=$baseline mode=${bandFit?.placement?.mode}")
            assertEquals(SubtitlePlacementMode.Picture, bandFit?.placement?.mode)
            assertTrue("capitals end at ${glyphs.bottom}, today's baseline is $baseline", abs(glyphs.bottom - baseline) <= 2)
        }
    }

    @Test
    fun aPlainLineOnAFlatFilmKeepsTodaysPlace() {
        val picture = showPicture(FLAT)
        val glyphs = render(listOf(Cue.Builder().setText("HELLO THERE").build()))
        val baseline = todaysBaseline(picture)
        log("flat-line $picture glyphs=$glyphs baseline=$baseline mode=${bandFit?.placement?.mode}")
        assertTrue("a 1.85 picture is letterboxed", picture.top > 0)
        assertEquals(SubtitlePlacementMode.Picture, bandFit?.placement?.mode)
        assertTrue("capitals end at ${glyphs.bottom}, today's baseline is $baseline", abs(glyphs.bottom - baseline) <= 2)
    }

    @Test
    fun aCueOverhangingAFlatPictureIsClippedToIt() {
        val picture = showPicture(FLAT)
        val image = Bitmap.createBitmap(100, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val cue = Cue.Builder()
            .setBitmap(image)
            .setPosition(0.5f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
            .setLine(0.95f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setBitmapHeight(0.2f)
            .setSize(0.3f)
            .build()
        val glyphs = render(listOf(cue))
        val clip = onMain { subtitles.getChildAt(0).clipBounds }
        log("overhang $picture glyphs=$glyphs clip=$clip mode=${bandFit?.placement?.mode}")
        assertEquals(SubtitlePlacementMode.Picture, bandFit?.placement?.mode)
        assertTrue("nothing drawn on the picture: glyph top ${glyphs.top}", glyphs.top in picture.top until picture.bottom)
        assertTrue("drawn below the picture bottom ${picture.bottom} at ${glyphs.bottom}", glyphs.bottom < picture.bottom)
    }

    @Test
    fun theTextSizeStillFollowsThePictureHeight() {
        val picture = showPicture(SCOPE)
        val metrics = instrumentation.targetContext.resources.displayMetrics
        val captions = instrumentation.targetContext.getSystemService(CaptioningManager::class.java)
        val captionScale = if (captions?.isEnabled == true) captions.fontScale else 1f
        val sizeSp = reducedSubtitleTextSizeSp(
            viewHeightPx = picture.height,
            scaledDensity = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, metrics),
            captionFontScale = captionScale,
            defaultTextSizeFraction = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION,
        )
        val expected = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            (sizeSp * SubtitleSize.Medium.scale).coerceAtLeast(1f),
            metrics,
        )
        log("text-size $picture textPx=${bandFit?.textSizePx} expected=$expected captionScale=$captionScale")
        assertEquals(SubtitleSize.Medium.scale, sizePreference.scale, 0f)
        assertEquals(expected, bandFit!!.textSizePx, 0.01f)
    }

    @Test
    fun aTurnedFilmKeepsTheWholeViewAsItsBox() {
        val before = player
        composeRule.runOnIdle { turned = true }
        composeRule.waitForIdle()
        assertNotSame("the turned player was never composed", before, player)
        assertNotNull("configureSubtitles did not take the subtitles out of the turned content frame", bandFit)
        val picture = showPicture(SCOPE, fill = true)
        val glyphs = render(listOf(Cue.Builder().setText("HELLO THERE").build()))
        val baseline = todaysBaseline(picture)
        val (padding, clip) = onMain {
            val output = subtitles.getChildAt(0)
            Rect(output.paddingLeft, output.paddingTop, output.paddingRight, output.paddingBottom) to output.clipBounds
        }
        log("turned $picture glyphs=$glyphs baseline=$baseline padding=$padding clip=$clip mode=${bandFit?.placement?.mode}")
        assertEquals(SubtitlePlacementMode.Picture, bandFit?.placement?.mode)
        assertEquals(Rect(0, 0, 0, 0), padding)
        assertEquals(Rect(0, 0, picture.viewWidth, picture.viewHeight), clip)
        assertTrue("capitals end at ${glyphs.bottom}, today's baseline is $baseline", abs(glyphs.bottom - baseline) <= 2)
    }

    private data class Picture(val left: Int, val top: Int, val right: Int, val bottom: Int, val viewWidth: Int, val viewHeight: Int) {
        val width get() = right - left
        val height get() = bottom - top
        override fun toString() = "picture=${width}x$height@$left,$top view=${viewWidth}x$viewHeight"
    }

    private data class Glyphs(val left: Int, val top: Int, val right: Int, val bottom: Int, val lastLineTop: Int) {
        override fun toString() = "$left,$top-$right,$bottom"
    }

    /**
     * Sets the picture's aspect and waits until the frame, the cue box and the placement all
     * follow it. Under FILL the frame stays full-bleed whatever the aspect.
     */
    private fun showPicture(aspect: Float, fill: Boolean = false): Picture {
        onMain { frame.setAspectRatio(aspect) }
        val deadline = SystemClock.uptimeMillis() + LAYOUT_TIMEOUT_MS
        var last = "never laid out"
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            val settled = onMain {
                val output = subtitles.getChildAt(0)
                val expectedHeight = if (fill) player.height.toFloat() else minOf(player.height.toFloat(), player.width / aspect)
                last = "frame=${frame.width}x${frame.height}@${frame.left},${frame.top} " +
                    "view=${player.width}x${player.height} padding=${output.paddingTop},${output.paddingBottom}"
                player.isLaidOut && frame.isLaidOut && player.height > 0 &&
                    abs(frame.height - expectedHeight) <= 2 &&
                    output.paddingTop == frame.top && output.paddingBottom == player.height - frame.bottom &&
                    output.paddingLeft == frame.left && output.paddingRight == player.width - frame.right
            }
            if (settled) {
                return onMain { Picture(frame.left, frame.top, frame.right, frame.bottom, player.width, player.height) }
            }
            SystemClock.sleep(50)
        }
        fail("the picture never settled at aspect $aspect: $last")
        error("unreachable")
    }

    /** Shows [cues] and returns the bounds of the near-white pixels the player view draws. */
    private fun render(cues: List<Cue>): Glyphs {
        onMain { subtitles.setCues(cues) }
        instrumentation.waitForIdleSync()
        val bitmap = onMain {
            Bitmap.createBitmap(player.width, player.height, Bitmap.Config.ARGB_8888).also { player.draw(Canvas(it)) }
        }
        val width = bitmap.width
        val rows = BooleanArray(bitmap.height)
        var left = Int.MAX_VALUE
        var right = -1
        val line = IntArray(width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(line, 0, width, 0, y, width, 1)
            for (x in 0 until width) {
                val pixel = line[x]
                if (Color.red(pixel) >= WHITE && Color.green(pixel) >= WHITE && Color.blue(pixel) >= WHITE) {
                    rows[y] = true
                    if (x < left) left = x
                    if (x > right) right = x
                }
            }
        }
        bitmap.recycle()
        val top = rows.indexOfFirst { it }
        val bottom = rows.indexOfLast { it }
        if (top < 0) fail("nothing near-white was drawn for ${cues.size} cue(s)")
        var lastLineTop = bottom
        while (lastLineTop > top && rows[lastLineTop - 1]) lastLineTop--
        return Glyphs(left, top, right, bottom, lastLineTop)
    }

    /** Media3's arithmetic for a one-line cue with no line of its own, at its default 8%. */
    private fun todaysBaseline(picture: Picture): Int =
        picture.bottom - (0.08f * picture.height).toInt() - metrics().bottom

    private fun metrics(): Paint.FontMetricsInt {
        val textPx = bandFit!!.textSizePx
        val paint = TextPaint().apply {
            isAntiAlias = true
            isSubpixelText = true
            typeface = ResourcesCompat.getFont(instrumentation.targetContext, R.font.geist_semibold)
            textSize = textPx
        }
        return paint.fontMetricsInt
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun log(line: String) {
        Log.i(TAG, line)
    }

    private companion object {
        const val TAG = "FlickSubtitleTest"
        const val SCOPE = 2.39f
        const val FLAT = 1.85f
        const val WHITE = 200
        const val LAYOUT_TIMEOUT_MS = 5_000L
    }
}

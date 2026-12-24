package com.flick.receiver.player

import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.graphics.Rect
import android.graphics.Typeface
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.CaptioningManager
import android.widget.FrameLayout
import androidx.core.content.res.ResourcesCompat
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.flick.receiver.R
import com.flick.receiver.ui.screens.SubtitleSize
import com.flick.receiver.util.FlickLog

/**
 * The Small/Medium/Large caption choice, shared between Compose state and the
 * detached [PlayerView], which lives outside composition. [scale] MULTIPLIES the
 * viewport-relative size the receiver already computes, so the platform caption
 * manager and the layout listeners keep governing the baseline.
 */
internal class SubtitleSizePreference {
    var scale: Float = SubtitleSize.Medium.scale
        private set

    /** Non-null only while a subtitle view is attached, so no view is retained. */
    var reapply: (() -> Unit)? = null

    fun update(newScale: Float) {
        if (newScale == scale) return
        scale = newScale
        reapply?.invoke()
    }
}

/**
 * Lets an unpositioned cue reach the band the TV adds under a film wider than the screen,
 * while every other cue keeps the picture as its box.
 *
 * Media3 draws cues inside its output view's padding, so the subtitle view spans the whole
 * player and the output's padding is kept on the picture rect: positioned and bitmap cues,
 * the wrap width and sizes are laid out exactly as they were inside the content frame. Only
 * the bottom padding fraction, which Media3 applies to cues with no line of their own and
 * does not clamp, carries a cue below the picture.
 */
internal class SubtitleBandFit(
    private val contentFrame: View,
    private val subtitles: SubtitleView,
    typeface: Typeface?,
) {
    // SubtitlePainter's own text paint flags, so the measured line is the line it draws.
    private val paint = TextPaint().apply {
        isAntiAlias = true
        isSubpixelText = true
        this.typeface = typeface
    }

    var textSizePx: Float = 0f
        private set
    var lineHeightPx: Int = 0
        private set
    var placement: SubtitlePlacement = PICTURE_PLACEMENT
        private set

    private val clip = Rect()
    private var clipped = false
    private var loggedMode: SubtitlePlacementMode? = null
    private var loggedBandPx = Int.MIN_VALUE

    fun update(textSizePx: Float) {
        val pictureLeft = contentFrame.left - subtitles.left
        val pictureTop = contentFrame.top - subtitles.top
        val pictureRight = contentFrame.right - subtitles.left
        val pictureBottom = contentFrame.bottom - subtitles.top
        if (textSizePx != this.textSizePx) {
            this.textSizePx = textSizePx
            paint.textSize = textSizePx
            val metrics = paint.fontMetricsInt
            lineHeightPx = metrics.bottom - metrics.top
        }
        val next = subtitlePlacement(
            viewHeightPx = subtitles.height,
            pictureTopPx = pictureTop,
            pictureBottomPx = pictureBottom,
            lineHeightPx = lineHeightPx,
        )
        if (next.bottomPaddingFraction != placement.bottomPaddingFraction) {
            subtitles.setBottomPaddingFraction(next.bottomPaddingFraction)
        }
        placement = next
        val output = if (subtitles.childCount == 1) subtitles.getChildAt(0) else null
        if (output != null) {
            val left = pictureLeft.coerceAtLeast(0)
            val top = pictureTop.coerceAtLeast(0)
            val right = (subtitles.width - pictureRight).coerceAtLeast(0)
            val bottom = (subtitles.height - pictureBottom).coerceAtLeast(0)
            if (left != output.paddingLeft || top != output.paddingTop ||
                right != output.paddingRight || bottom != output.paddingBottom
            ) {
                output.setPadding(left, top, right, bottom)
                output.invalidate()
            }
            fitClip(output, left, top, right, bottom, next.mode)
        }
        val bandPx = subtitles.height - pictureBottom
        if (subtitles.height > 0 && contentFrame.height > 0 &&
            (next.mode != loggedMode || bandPx != loggedBandPx)
        ) {
            loggedMode = next.mode
            loggedBandPx = bandPx
            FlickLog.i(
                "subtitles",
                "placement mode=${next.mode} picture=${contentFrame.width}x${contentFrame.height} " +
                    "band=$bandPx line=$lineHeightPx",
            )
        }
    }

    /**
     * Inside the content frame, cue drawing was clipped to the picture; the output keeps that
     * clip, opened down to its own bottom only while unpositioned cues sit in the band.
     */
    private fun fitClip(output: View, left: Int, top: Int, right: Int, bottom: Int, mode: SubtitlePlacementMode) {
        if (output.width <= 0 || output.height <= 0) {
            // Not laid out yet: the next layout callback sets the real clip.
            if (clipped) {
                output.clipBounds = null
                clipped = false
            }
            return
        }
        val clipBottom = if (mode == SubtitlePlacementMode.Band) output.height else output.height - bottom
        if (!clipped || clip.left != left || clip.top != top ||
            clip.right != output.width - right || clip.bottom != clipBottom
        ) {
            clip.set(left, top, output.width - right, clipBottom)
            output.clipBounds = clip
            clipped = true
        }
    }
}

/**
 * Moves `exo_subtitles` out of `exo_content_frame` to sit directly above it in the player,
 * still under the overlays. Anything but the Media3 structure this was written against
 * leaves the view where it is, and the captions exactly as they always were.
 */
private fun PlayerView.liftSubtitlesOutOfContentFrame(subtitles: SubtitleView): View? {
    val frame = findViewById<AspectRatioFrameLayout?>(androidx.media3.ui.R.id.exo_content_frame)
    if (frame == null || subtitles.parent !== frame || frame.parent !== this || subtitles.childCount != 1) {
        FlickLog.w("subtitles", "band placement off: unexpected player layout")
        return null
    }
    frame.removeView(subtitles)
    addView(
        subtitles,
        indexOfChild(frame) + 1,
        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
    )
    return frame
}

/** Returns the band fit when the subtitles could be lifted out of the content frame. */
internal fun PlayerView.configureSubtitles(
    captions: CaptioningManager?,
    sizePreference: SubtitleSizePreference,
): SubtitleBandFit? {
    val subtitles = subtitleView ?: return null
    // Text cues use one Media3 cue window as the translucent plate. A partially
    // transparent BACKGROUND_COLOR is painted per glyph/run and overlaps into a
    // harsh near-opaque block. Bitmap subtitles (PGS/VobSub/etc.) have styling
    // baked into their pixels and remain unchanged as the safe fallback.
    subtitles.setApplyEmbeddedStyles(false)
    subtitles.setApplyEmbeddedFontSizes(false)
    // Embedded styles are off, so a null typeface here would leave cues on the
    // platform default — Roboto Regular (400), under the module's ten-foot weight
    // floor and a different family from every other glyph on screen. Media3 takes
    // an android.graphics.Typeface, not a Compose FontFamily, so the bundled face
    // is loaded from res/font directly.
    val typeface = ResourcesCompat.getFont(context, R.font.geist_semibold)
    subtitles.setStyle(
        CaptionStyleCompat(
            AndroidColor.WHITE,
            AndroidColor.argb(SUBTITLE_GLYPH_BACKGROUND_ALPHA, 0, 0, 0),
            AndroidColor.argb(SUBTITLE_WINDOW_ALPHA, 0, 0, 0),
            CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
            AndroidColor.BLACK,
            typeface,
        ),
    )
    val contentFrame = liftSubtitlesOutOfContentFrame(subtitles)
    val bandFit = contentFrame?.let { SubtitleBandFit(it, subtitles, typeface) }

    fun applyTextSize(captionScale: Float = if (captions?.isEnabled == true) captions.fontScale else 1f) {
        // The user's size choice multiplies the computed baseline; it never
        // replaces it, so the caption-manager scale keeps its authority.
        val baselineSp = reducedSubtitleTextSizeSp(
            // The picture's height, wherever the subtitle view now sits.
            viewHeightPx = contentFrame?.height ?: subtitles.height,
            scaledDensity = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                1f,
                subtitles.resources.displayMetrics,
            ),
            captionFontScale = captionScale,
            defaultTextSizeFraction = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION,
        )
        val sizeSp = (baselineSp * sizePreference.scale).coerceAtLeast(1f)
        subtitles.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        bandFit?.update(
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, subtitles.resources.displayMetrics),
        )
    }

    val captionListener = object : CaptioningManager.CaptioningChangeListener() {
        override fun onFontScaleChanged(fontScale: Float) {
            applyTextSize(if (captions?.isEnabled == true) fontScale else 1f)
        }
        override fun onEnabledChanged(enabled: Boolean) = applyTextSize()
    }
    val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyTextSize() }
    val configurationListener = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = applyTextSize()
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onLowMemory() = Unit
    }
    var listening = false
    fun startListening() {
        if (listening) return
        captions?.addCaptioningChangeListener(captionListener)
        subtitles.addOnLayoutChangeListener(layoutListener)
        // Out of the content frame, the subtitle view no longer re-lays out when the
        // picture's aspect changes; the frame does.
        contentFrame?.addOnLayoutChangeListener(layoutListener)
        subtitles.context.registerComponentCallbacks(configurationListener)
        // Bound to the same attach window as the platform listeners, so a
        // detached view is never re-measured and never retained.
        sizePreference.reapply = { applyTextSize() }
        listening = true
        applyTextSize()
    }
    fun stopListening() {
        if (!listening) return
        captions?.removeCaptioningChangeListener(captionListener)
        subtitles.removeOnLayoutChangeListener(layoutListener)
        contentFrame?.removeOnLayoutChangeListener(layoutListener)
        subtitles.context.unregisterComponentCallbacks(configurationListener)
        sizePreference.reapply = null
        listening = false
    }
    subtitles.addOnAttachStateChangeListener(
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                startListening()
                applyTextSize()
            }

            override fun onViewDetachedFromWindow(view: View) = stopListening()
        },
    )
    if (subtitles.isAttachedToWindow) startListening()
    return bandFit
}

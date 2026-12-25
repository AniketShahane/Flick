package com.flick.receiver.player

import androidx.media3.ui.SubtitleView

/**
 * Media3's own bottom padding for a cue with no line of its own. Every film whose cues stay
 * on the picture keeps exactly this, so it is read from Media3 rather than restated.
 */
internal const val PICTURE_BOTTOM_PADDING_FRACTION = SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION

/** The TV safe area the app's own chrome keeps to: Android TV overscan guidance and EBU R 95. */
internal const val TV_SAFE_AREA_FRACTION = 0.05f

/** Space kept between the picture's bottom edge and a cue's plate in the band. */
internal const val BAND_CLEARANCE_LINE_FRACTION = 0.2f

internal enum class SubtitlePlacementMode { Picture, Band }

/**
 * Where an unpositioned cue (one with no line of its own) sits, as the fraction
 * [SubtitleView.setBottomPaddingFraction] takes: of the picture's height, measured up from
 * the picture's bottom edge. Negative means below the picture.
 */
internal data class SubtitlePlacement(
    val mode: SubtitlePlacementMode,
    val bottomPaddingFraction: Float,
)

internal val PICTURE_PLACEMENT = SubtitlePlacement(SubtitlePlacementMode.Picture, PICTURE_BOTTOM_PADDING_FRACTION)

/**
 * A cue goes into the band the TV adds under a film wider than the screen only when one line
 * of it fits there whole: above the safe area, with clearance from the picture. Its bottom
 * then sits on the safe-area line, so a taller cue keeps that bottom line and grows up over
 * the picture. Anything else keeps Media3's own placement on the picture.
 *
 * All values are in the subtitle view's pixels; the picture edges are measured from its top.
 */
internal fun subtitlePlacement(
    viewHeightPx: Int,
    pictureTopPx: Int,
    pictureBottomPx: Int,
    lineHeightPx: Int,
): SubtitlePlacement {
    val pictureHeight = pictureBottomPx - pictureTopPx
    if (viewHeightPx <= 0 || pictureHeight <= 0 || lineHeightPx <= 0 || pictureBottomPx > viewHeightPx) {
        return PICTURE_PLACEMENT
    }
    val band = viewHeightPx - pictureBottomPx
    val margin = viewHeightPx * TV_SAFE_AREA_FRACTION
    val clearance = lineHeightPx * BAND_CLEARANCE_LINE_FRACTION
    if (band < margin + lineHeightPx + clearance) return PICTURE_PLACEMENT
    val textBottom = viewHeightPx - margin
    return SubtitlePlacement(
        mode = SubtitlePlacementMode.Band,
        bottomPaddingFraction = (pictureBottomPx - textBottom) / pictureHeight,
    )
}

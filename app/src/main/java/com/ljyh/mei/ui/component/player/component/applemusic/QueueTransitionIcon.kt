package com.ljyh.mei.ui.component.player.component.applemusic

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ljyh.mei.constants.AutoMixMode

/** 22dp icon slot shared with the SfIcon glyphs in the queue mode row. */
private const val TRANSITION_ICON_SIZE_DP = 22f

/**
 * Opacity of the secondary ink relative to the primary tint. In the selected state each glyph is
 * drawn inside a DstOut layer, so primary ink fully cuts the capsule and secondary ink cuts it
 * partially, producing the two-tone look of the reference glyphs.
 */
internal const val TRANSITION_SECONDARY_ALPHA = 0.47f

// Figure 1 (Fixed): two mirrored S-curves. The centreline was fitted to the reference glyph box
// (78x58px at 3x): primary runs lower-left -> upper-right, secondary is its y-mirror.
private const val CROSSFADE_WIDTH_DP = 18f
private const val CROSSFADE_HEIGHT_DP = 13.2f
private const val CROSSFADE_STROKE_DP = 2.05f
private const val CROSSFADE_START_X = 0.072f
private const val CROSSFADE_LOWER_Y = 0.918f
private const val CROSSFADE_UPPER_Y = 0.081f
private const val CROSSFADE_CONTROL_1_X = 0.4963f
private const val CROSSFADE_CONTROL_2_X = 0.521f
private const val CROSSFADE_END_X = 0.9315f

// Figure 2 (Smart): a thin ring on the left and a thick donut on the right with the same outer
// diameter. Reference fit: outer diameter 58.7px, centre distance 41.0px, left ring 8.3px, right
// ring 18.1px (hole 22.3px).
private const val AUTOMIX_DIAMETER_DP = 11.2f
private const val AUTOMIX_CENTER_DISTANCE_DP = 7.8f
private const val AUTOMIX_LEFT_STROKE_DP = 1.6f
private const val AUTOMIX_RIGHT_STROKE_DP = 3.5f

/**
 * Apple Music transition glyph for the fourth queue mode button: crossing fade curves when
 * [AutoMixMode.Fixed] is selected, overlapping rings for [AutoMixMode.Smart].
 *
 * Drawn in a 22dp slot. [tint] supplies the primary ink and, at [TRANSITION_SECONDARY_ALPHA], the
 * secondary ink; when the caller applies a DstOut + Offscreen layer for the selected capsule the
 * two alphas produce the two-tone cutout seen in the reference.
 */
@Composable
internal fun QueueTransitionIcon(
    mode: AutoMixMode,
    tint: Color,
    description: String,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier
            .size(22.dp)
            .semantics { contentDescription = description },
    ) {
        val unit = size.minDimension / TRANSITION_ICON_SIZE_DP
        val secondary = tint.copy(alpha = tint.alpha * TRANSITION_SECONDARY_ALPHA)
        when (mode) {
            AutoMixMode.Fixed -> drawCrossfadeGlyph(unit, primary = tint, secondary = secondary)
            AutoMixMode.Smart -> drawAutomixGlyph(unit, primary = tint, secondary = secondary)
        }
    }
}

private fun DrawScope.drawCrossfadeGlyph(unit: Float, primary: Color, secondary: Color) {
    val left = (TRANSITION_ICON_SIZE_DP - CROSSFADE_WIDTH_DP) / 2f
    val top = (TRANSITION_ICON_SIZE_DP - CROSSFADE_HEIGHT_DP) / 2f
    fun point(x: Float, y: Float) = Offset(
        (left + x * CROSSFADE_WIDTH_DP) * unit,
        (top + y * CROSSFADE_HEIGHT_DP) * unit,
    )
    val stroke = Stroke(
        width = CROSSFADE_STROKE_DP * unit,
        cap = StrokeCap.Round,
        join = StrokeJoin.Round,
    )
    val mirroredUpperY = 1f - CROSSFADE_LOWER_Y
    val mirroredLowerY = 1f - CROSSFADE_UPPER_Y
    val secondaryPath = Path().apply {
        val start = point(CROSSFADE_START_X, mirroredUpperY)
        moveTo(start.x, start.y)
        val firstControl = point(CROSSFADE_CONTROL_1_X, mirroredUpperY)
        val secondControl = point(CROSSFADE_CONTROL_2_X, mirroredLowerY)
        val end = point(CROSSFADE_END_X, mirroredLowerY)
        cubicTo(firstControl.x, firstControl.y, secondControl.x, secondControl.y, end.x, end.y)
    }
    val primaryPath = Path().apply {
        val start = point(CROSSFADE_START_X, CROSSFADE_LOWER_Y)
        moveTo(start.x, start.y)
        val firstControl = point(CROSSFADE_CONTROL_1_X, CROSSFADE_LOWER_Y)
        val secondControl = point(CROSSFADE_CONTROL_2_X, CROSSFADE_UPPER_Y)
        val end = point(CROSSFADE_END_X, CROSSFADE_UPPER_Y)
        cubicTo(firstControl.x, firstControl.y, secondControl.x, secondControl.y, end.x, end.y)
    }
    // Secondary first: where the strokes cross, the primary stroke stays on top.
    drawPath(secondaryPath, color = secondary, style = stroke)
    drawPath(primaryPath, color = primary, style = stroke)
}

private fun DrawScope.drawAutomixGlyph(unit: Float, primary: Color, secondary: Color) {
    val centerX = TRANSITION_ICON_SIZE_DP / 2f * unit
    val centerY = TRANSITION_ICON_SIZE_DP / 2f * unit
    val outerRadius = AUTOMIX_DIAMETER_DP / 2f * unit
    val halfDistance = AUTOMIX_CENTER_DISTANCE_DP / 2f * unit
    val leftStroke = AUTOMIX_LEFT_STROKE_DP * unit
    val rightStroke = AUTOMIX_RIGHT_STROKE_DP * unit
    // The thin left ring sits behind; the thick right donut overlaps its right arc.
    drawCircle(
        color = secondary,
        radius = outerRadius - leftStroke / 2f,
        center = Offset(centerX - halfDistance, centerY),
        style = Stroke(width = leftStroke),
    )
    drawCircle(
        color = primary,
        radius = outerRadius - rightStroke / 2f,
        center = Offset(centerX + halfDistance, centerY),
        style = Stroke(width = rightStroke),
    )
}

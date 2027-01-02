package com.ljyh.mei.ui.component.player.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.core.LocalGlassAppearance
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.glass.render.GlassColorSpaceShaderFunctions
import io.github.neoruaa.glasmio.glass.render.drawBackdrop
import io.github.neoruaa.glasmio.glass.render.effects.blur
import io.github.neoruaa.glasmio.glass.render.effects.runtimeShaderEffect
import io.github.neoruaa.glasmio.glass.render.highlight.Highlight
import io.github.neoruaa.glasmio.glass.render.highlight.HighlightStyle
import io.github.neoruaa.glasmio.glass.render.isRuntimeShaderSupported

// Adapted from HyperAppleGlass 473100f, src/demo_material_shader.h (Apache-2.0).
// Apply the white lift to luminance alone so the MiGlass tint keeps the artwork's hue.
private const val LyricWhiteShader = GlassColorSpaceShaderFunctions + """
uniform shader content;
half4 main(float2 position) {
    float4 sampleColor = content.eval(position);
    float3 rgb = glassWorkingToNativeGamma(sampleColor.rgb / max(sampleColor.a, 0.0001));
    float3 backdrop = clamp(rgb, 0.0, 1.0);
    float3 weights = float3(0.2126, 0.7152, 0.0722);
    float luma = dot(backdrop, weights);
    float burn = luma - 0.5;
    float ratio = 0.8 * mix(luma, 1.0, 1.587 * burn * burn * burn + 0.5);
    float3 tint = mix(float3(1.0), backdrop, ratio);
    float lightness = dot(tint, weights);
    float spread = max(max(tint.r, tint.g), tint.b) - min(min(tint.r, tint.g), tint.b);
    float3 chroma = (tint - lightness) * min(1.0, 0.12 / max(spread, 0.0001));
    float3 white = clamp(mix(1.0, lightness, 0.17) + chroma, 0.0, 1.0);
    return half4(glassNativeGammaToWorking(white), 1.0);
}
"""

// The glass already draws the exterior shadow. Reapply its directional highlight only
// to filled pixels, preserving their alpha for the glyph mask.
private val FillHighlight = Highlight(
    alpha = 0.55f,
    style = HighlightStyle.Default(blendMode = BlendMode.SrcAtop),
)

internal fun lyricFillTop(height: Float, level: Float): Float =
    height * (1f - level.coerceIn(0f, 1f))

/** The glass owns the transform and the rim. Only this foreground participates in the cutout. */
@Composable
internal fun BoxScope.LyricToolForeground(
    backdrop: Backdrop,
    shape: Shape,
    activation: Float,
    level: State<Float>? = null,
    alignment: Alignment = Alignment.Center,
    glyph: @Composable () -> Unit,
) {
    if (activation > 0f) {
        val sampleBackdrop = LocalGlassAppearance.current.usesBackdrop && isRuntimeShaderSupported()
        val tint = remember(backdrop, shape, sampleBackdrop) {
            if (sampleBackdrop) {
                Modifier.drawBackdrop(
                    backdrop = backdrop,
                    shape = { shape },
                    // Preserve the coverage of the antialiased white silhouette underneath.
                    layerBlock = { blendMode = BlendMode.SrcAtop },
                    shadow = null,
                    highlight = { FillHighlight },
                    samplingScale = { _, _ -> 0.5f },
                    effects = {
                        blur(8.dp.toPx())
                        runtimeShaderEffect("LyricWhite", LyricWhiteShader, "content") {}
                    },
                )
            } else {
                Modifier
            }
        }
        Box(
            Modifier.matchParentSize().graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
                // Keep the fill opaque for the glyph mask, then fade the whole foreground.
                alpha = activation * if (sampleBackdrop) 0.985f else 0.92f
            },
            contentAlignment = alignment,
        ) {
            Spacer(
                Modifier.matchParentSize()
                    .drawWithContent {
                        // Clip only the fill. Dragging changes neither the shader nor the glass.
                        val top = level?.let { lyricFillTop(size.height, it.value) } ?: 0f
                        clipRect(top = top) { this@drawWithContent.drawContent() }
                    }
                    // Draw the outline at display resolution. The glass effect's hardware
                    // clip can quantize a continuous capsule at the start of each curve.
                    .background(Color.White, shape)
                    .then(tint),
            )
            // XOR cuts out the glyph over opaque fill and paints it white over the empty
            // track. A single microphone and sparkle mask straddles the moving level.
            Box(
                Modifier.graphicsLayer {
                    compositingStrategy = CompositingStrategy.Offscreen
                    blendMode = BlendMode.Xor
                },
            ) { glyph() }
        }
    }
    if (activation < 1f) {
        Box(Modifier.align(alignment).graphicsLayer { alpha = 1f - activation }) { glyph() }
    }
}

package com.ljyh.mei.ui.component.player.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.core.LocalGlassAppearance
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.glass.render.GlassColorSpaceShaderFunctions
import io.github.neoruaa.glasmio.glass.render.drawPlainBackdrop
import io.github.neoruaa.glasmio.glass.render.effects.blur
import io.github.neoruaa.glasmio.glass.render.effects.runtimeShaderEffect
import io.github.neoruaa.glasmio.glass.render.isRuntimeShaderSupported

// Adapted from HyperAppleGlass 473100f, src/demo_material_shader.h (Apache-2.0).
// MiGlass supplies the white mix and gain per control. Keep a bright, softly tinted
// white over Lumison's dark glass and leave the rim and the cutout to the glass below.
private const val LyricWhiteShader = GlassColorSpaceShaderFunctions + """
uniform shader content;
half4 main(float2 position) {
    float4 sampleColor = content.eval(position);
    float3 rgb = glassWorkingToNativeGamma(sampleColor.rgb / max(sampleColor.a, 0.0001));
    float3 backdrop = mix(clamp(rgb, 0.0, 1.0), float3(1.0), 0.68);
    float luma = dot(backdrop, float3(0.2126, 0.7152, 0.0722));
    float burn = luma - 0.5;
    float ratio = 0.8 * mix(luma, 1.0, 1.587 * burn * burn * burn + 0.5);
    float3 tint = mix(float3(1.0), backdrop, ratio);
    float mean = dot(tint, float3(1.0 / 3.0));
    tint = mix(float3(mean), tint, smoothstep(0.0, 0.4, length(backdrop - mean)));
    tint = mix(tint, float3(1.0), 0.85);
    float opacity = 0.83 + 0.17 * ratio;
    return half4(glassNativeGammaToWorking(tint) * opacity, opacity);
}
"""

// Retain a visible cutout even when the level falls below the microphone.
private const val TrackOpacity = 0.30f

internal fun lyricFillTop(height: Float, level: Float): Float =
    height * (1f - level.coerceIn(0f, 1f))

/** The glass surface owns the transform. Only its foreground is a DST_OUT destination. */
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
        val white = remember(backdrop, shape, sampleBackdrop) {
            if (sampleBackdrop) {
                Modifier.drawPlainBackdrop(
                    backdrop = backdrop,
                    shape = { shape },
                    samplingScale = { _, _ -> 0.5f },
                    effects = {
                        blur(8.dp.toPx())
                        runtimeShaderEffect("LyricWhite", LyricWhiteShader, "content") {}
                    },
                )
            } else {
                Modifier.background(Color.White.copy(alpha = 0.92f), shape)
            }
        }
        Box(
            Modifier.matchParentSize().graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
                alpha = activation
            },
            contentAlignment = alignment,
        ) {
            Spacer(
                Modifier.matchParentSize()
                    .padding(1.dp)
                    .drawWithContent {
                        drawContent()
                        if (level != null) {
                            // Attenuate the unfilled part of one continuous material. The level
                            // is read at draw time so a drag never rebuilds the backdrop shader.
                            drawRect(
                                color = Color.Black.copy(alpha = 1f - TrackOpacity),
                                size = Size(size.width, lyricFillTop(size.height, level.value)),
                                blendMode = BlendMode.DstOut,
                            )
                        }
                    }
                    .then(white),
            )
            Box(Modifier.playerIconCutout(true)) { glyph() }
        }
    }
    if (activation < 1f) {
        Box(Modifier.align(alignment).graphicsLayer { alpha = 1f - activation }) { glyph() }
    }
}

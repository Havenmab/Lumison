package com.ljyh.mei.ui.component.player.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kyant.shapes.Capsule
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.LocalGlassAppearance
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.glass.render.backdrops.rememberCanvasBackdrop
import io.github.neoruaa.glasmio.glass.render.isRuntimeShaderSupported
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LyricToolForegroundTest {
    @get:Rule val compose = createComposeRule()

    // Distinct colors make it possible to detect a cutout that also erases the glass.
    private val artwork = Color(0xFF6B578F)
    private val glass = Color(0xFF806AA9)

    private fun assertColor(expected: Color, actual: Color) {
        assertEquals(expected.red, actual.red, 0.02f)
        assertEquals(expected.green, actual.green, 0.02f)
        assertEquals(expected.blue, actual.blue, 0.02f)
    }

    @Test
    fun buttonGlassKeepsTheArtworkColorAndLightnessAcrossThemes() {
        assumeTrue(isRuntimeShaderSupported())
        val dark = mutableStateOf(false)
        val reduced = mutableStateOf(false)
        val blue = Color(0xFF49626D)
        val olive = Color(0xFF6F712A)
        compose.setContent {
            CompositionLocalProvider(
                LocalGlassColors provides defaultGlassColors(isDark = dark.value),
                LocalGlassAppearance provides GlassAppearance(reduceTransparency = reduced.value),
            ) {
                Row {
                    LyricToolGlassSurface(
                        modifier = Modifier.size(36.dp).background(blue).testTag("translationGlass"),
                        backdrop = rememberCanvasBackdrop(blue),
                        shape = CircleShape,
                        onClick = {},
                    ) {}
                    LyricToolGlassSurface(
                        modifier = Modifier.size(36.dp, 90.dp).background(olive).testTag("singGlass"),
                        backdrop = rememberCanvasBackdrop(olive),
                        shape = Capsule(),
                    ) {}
                }
            }
        }
        // Sample the bare glass away from the rim, using the two iOS reference backgrounds.
        fun center(tag: String): Color {
            val image = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            return image[image.width / 2, image.height / 2]
        }
        val translation = center("translationGlass")
        val sing = center("singGlass")
        assertColor(Color(0xFF627F8C), translation)
        assertColor(Color(0xFF8B8E3F), sing)
        compose.runOnIdle { dark.value = true }
        assertColor(translation, center("translationGlass"))
        assertColor(sing, center("singGlass"))

        // Reduced transparency uses the dark fallback even with a light host.
        compose.runOnIdle {
            dark.value = false
            reduced.value = true
        }
        val solid = defaultGlassColors(isDark = true).container
        assertColor(solid, center("translationGlass"))
        assertColor(solid, center("singGlass"))
    }

    @Test
    fun translationKeepsTheArtworkTintAndRevealsGlassInsideTheGlyph() {
        assumeTrue(isRuntimeShaderSupported())
        val background = mutableStateOf(artwork)
        compose.setContent {
            Box(Modifier.size(36.dp).background(glass).testTag("translation")) {
                LyricToolForeground(rememberCanvasBackdrop(background.value), CircleShape, activation = 1f) {
                    Spacer(Modifier.size(10.dp).background(Color.White))
                }
            }
        }
        val node = compose.onNodeWithTag("translation")
        val purple = node.captureToImage().toPixelMap()
        val y = purple.height / 2
        assertColor(glass, purple[purple.width / 2, y])
        assertColor(glass, purple[0, 0])
        val fill = purple[purple.width / 4, y]
        assertColor(Color(0xFFF4E9FE), fill)
        // The first pixel may be antialiased at the tangent of the circle.
        assertTrue(purple[0, y].green > 0.80f)
        assertColor(fill, purple[1, y])
        compose.runOnIdle { background.value = Color.Gray }
        val neutral = node.captureToImage().toPixelMap()[purple.width / 4, y]
        assertEquals(neutral.blue, neutral.green, 0.01f)
    }

    @Test
    fun tintPreservesTheSmoothBottomCornersAtRestAndWhileDragging() {
        assumeTrue(isRuntimeShaderSupported())
        val dimensions = mutableStateOf(36.dp to 90.dp)
        val reduced = mutableStateOf(false)
        val level = mutableFloatStateOf(0.5f)
        compose.setContent {
            val (width, height) = dimensions.value
            CompositionLocalProvider(LocalGlassAppearance provides GlassAppearance(reduceTransparency = reduced.value)) {
                Box(Modifier.size(width, height).background(Color.Black).testTag("contour")) {
                    // A white sample isolates coverage from artwork hue. Omit the microphone.
                    LyricToolForeground(rememberCanvasBackdrop(Color.White), Capsule(), 1f, level) {}
                }
            }
        }
        val node = compose.onNodeWithTag("contour")
        for (size in listOf(36.dp to 90.dp, 54.dp to 135.dp, 50.dp to 160.dp)) {
            compose.runOnIdle {
                dimensions.value = size
                reduced.value = true
            }
            val plain = node.captureToImage().toPixelMap()
            compose.runOnIdle { reduced.value = false }
            val tinted = node.captureToImage().toPixelMap()
            // Normalize out the different opacity of the two materials.
            val center = plain.width / 2
            val y = plain.height * 3 / 4
            val white = plain[center, y].green
            val peak = tinted[center, y].green
            assertTrue(white > 0.85f && peak > 0.9f)
            for (side in listOf(0 until center, center until plain.width)) {
                var partial = 0
                for (row in plain.height - plain.width until plain.height) {
                    for (x in side) {
                        val expected = plain[x, row].green / white
                        val actual = tinted[x, row].green / peak
                        if (actual in 0.05f..0.95f) partial++
                        assertEquals(expected, actual, 0.035f)
                    }
                }
                assertTrue("No smooth edge on $side at $size", partial >= plain.width / 5)
            }
        }
    }

    @Test
    fun movingLevelSeparatesWhiteInkFromCutoutWithoutWashingOutTheTrack() {
        val level = mutableFloatStateOf(0.2f)
        val reduced = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalGlassAppearance provides GlassAppearance(reduceTransparency = reduced.value)) {
                Box(Modifier.size(36.dp, 90.dp).background(glass).testTag("sing")) {
                    LyricToolForeground(
                        backdrop = rememberCanvasBackdrop(artwork),
                        shape = Capsule(),
                        activation = 1f,
                        level = level,
                        alignment = Alignment.BottomCenter,
                    ) {
                        // A solid probe crosses the level at the centre of the microphone slot.
                        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                            Spacer(Modifier.size(8.dp, 16.dp).background(Color.White))
                        }
                    }
                }
            }
        }
        val node = compose.onNodeWithTag("sing")
        for (reduceTransparency in listOf(false, true)) {
            compose.runOnIdle {
                reduced.value = reduceTransparency
                level.floatValue = 0.2f
            }
            val split = node.captureToImage().toPixelMap()
            val x = split.width / 2
            val y = split.height * 3 / 4
            assertColor(glass, split[split.width / 4, y])
            assertTrue(split[x, y].green > 0.9f)
            assertColor(glass, split[x, split.height * 17 / 20])
            compose.runOnIdle { level.floatValue = 0.5f }
            val raised = node.captureToImage().toPixelMap()
            assertColor(glass, raised[x, y])
            val side = raised.height * 3 / 5
            assertTrue(raised[0, side].green > 0.85f)
            assertColor(raised[0, side], raised[raised.width - 1, side])
        }
    }
}

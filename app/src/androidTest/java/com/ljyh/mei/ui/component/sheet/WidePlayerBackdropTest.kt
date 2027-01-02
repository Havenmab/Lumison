package com.ljyh.mei.ui.component.sheet

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.neoruaa.glasmio.glass.rememberRasterizedBackdrop
import io.github.neoruaa.glasmio.glass.render.drawDirectBackdrop
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WidePlayerBackdropTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun samplesTheMovingCompositeInForegroundCoordinates() {
        val origin = mutableStateOf(48.dp to 72.dp)
        compose.setContent {
            val density = LocalDensity.current
            fun offset() = with(density) { Offset(origin.value.first.toPx(), origin.value.second.toPx()) }
            val source = rememberWidePlayerTransitionBackdrop { offset() }
            val sample = rememberRasterizedBackdrop(source)
            Box(Modifier.size(200.dp, 240.dp).background(Color.Black).testTag("sheet")) {
                Box(Modifier.matchParentSize().capturePlayerBackground(source)) {
                    // The transition glass and translucent mesh move together.
                    Box(Modifier.size(128.dp, 144.dp).graphicsLayer {
                        val position = offset()
                        translationX = position.x
                        translationY = position.y
                    }.background(Color.Blue)) {
                        Spacer(Modifier.size(64.dp, 144.dp).background(Color.Red.copy(alpha = 0.5f)))
                        Spacer(Modifier.offset(x = 64.dp).size(64.dp, 144.dp).background(Color.Green))
                    }
                }
                // As in the full-content recording, these probes have no sheet translation.
                // Mask the real sheet so a missing sample cannot pass where the colors coincide.
                val probe = Modifier.size(16.dp).background(Color.Black).drawDirectBackdrop(sample)
                Spacer(Modifier.offset(8.dp, 8.dp).then(probe))
                Spacer(Modifier.offset(88.dp, 88.dp).then(probe))
            }
        }
        for (position in listOf(48.dp to 72.dp, 24.dp to 36.dp, 0.dp to 0.dp, 48.dp to 72.dp)) {
            compose.runOnIdle { origin.value = position }
            val frame = compose.onNodeWithTag("sheet").captureToImage().toPixelMap()
            val top = frame[frame.width * 16 / 200, frame.height * 16 / 240]
            assertEquals(0.5f, top.red, 0.04f)
            assertEquals(0f, top.green, 0.04f)
            assertEquals(0.5f, top.blue, 0.04f)
            val lower = frame[frame.width * 96 / 200, frame.height * 96 / 240]
            assertEquals(0f, lower.red, 0.04f)
            assertEquals(1f, lower.green, 0.04f)
            assertEquals(0f, lower.blue, 0.04f)
        }
    }
}

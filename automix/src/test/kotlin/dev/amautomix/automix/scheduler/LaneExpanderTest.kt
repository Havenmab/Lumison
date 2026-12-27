package dev.amautomix.automix.scheduler

import dev.amautomix.automix.catalog.Automation
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.Instruction
import dev.amautomix.automix.catalog.Placement
import dev.amautomix.automix.catalog.RelativeTime
import dev.amautomix.automix.catalog.ScalarSpec
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.catalog.StyleDef
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class LaneExpanderTest {
    private val tolerance = 1e-9

    private fun gainStyle(relativeStart: Double = 1.0): StyleDef = StyleDef(
        id = 0,
        name = "Gapless",
        durationBars = null,
        offset = RelativeTime(0.0, 0.0),
        outgoing = listOf(
            Instruction(
                name = "RECEIVE_MIXER",
                placement = Placement(
                    start = RelativeTime(relativeStart, -0.3),
                    end = RelativeTime(1.0, 0.0)
                ),
                automations = listOf(
                    Automation(
                        parameterId = "out_gain",
                        startTime = RelativeTime(0.0, 0.0),
                        endTime = RelativeTime(1.0, 0.0),
                        startValue = ScalarSpec(1.0, null),
                        endValue = ScalarSpec(0.0, null),
                        curve = Curve.EASE_IN_05
                    )
                )
            )
        ),
        incoming = emptyList()
    )

    @Test
    fun placementResolvesRelativeAndAbsoluteTime() {
        assertEquals(9.7, RelativeTime(1.0, -0.3).resolve(0.0, 10.0), tolerance)
        assertEquals(5.0, RelativeTime(0.5, 0.0).resolve(0.0, 10.0), tolerance)
        assertEquals(12.0, RelativeTime(0.5, 2.0).resolve(0.0, 20.0), tolerance)
    }

    @Test
    fun resolvesRampTimesAndValues() {
        val ramps = LaneExpander.resolveRamps(gainStyle(), true, 0.0, 10.0, 120.0, 0.5)
        assertEquals(1, ramps.size)
        val ramp = ramps[0]
        assertEquals(9.7, ramp.startSec, tolerance)
        assertEquals(10.0, ramp.endSec, tolerance)
        assertEquals(1.0, ramp.startValue, tolerance)
        assertEquals(0.0, ramp.endValue, tolerance)
        assertEquals(1.0 - (1.0 - Math.sqrt(0.5)), ramp.sample(9.85), tolerance)
    }

    @Test
    fun evaluatesPiecewiseParameter() {
        val ramps = LaneExpander.resolveRamps(gainStyle(), true, 0.0, 10.0, 120.0, 0.5)
        assertEquals(1.0, LaneExpander.evaluateParameter(ramps, "out_gain", 0.0), tolerance)
        assertEquals(0.0, LaneExpander.evaluateParameter(ramps, "out_gain", 10.0), tolerance)
        assertEquals(0.0, LaneExpander.evaluateParameter(ramps, "out_gain", 99.0), tolerance)
        assertEquals(0.25, LaneExpander.evaluateParameter(ramps, "missing", 5.0, 0.25), tolerance)
    }

    @Test
    fun samplesTracks() {
        val ramps = LaneExpander.resolveRamps(gainStyle(), true, 0.0, 10.0, 120.0, 0.5)
        val tracks = LaneExpander.tracks(ramps, 0.05)
        assertEquals(1, tracks.size)
        val track = tracks[0]
        assertEquals("out_gain", track.parameterId)
        assertEquals("RECEIVE_MIXER", track.instructionName)
        assertTrue(track.points.size > 2)
        assertEquals(9.7, track.startSec, tolerance)
        assertEquals(10.0, track.endSec, tolerance)
        assertEquals(1.0, track.valueAt(0.0), tolerance)
        assertEquals(0.0, track.valueAt(10.0), tolerance)
    }

    @Test
    fun findsTimeStretchRamp() {
        val style = gainStyle().copy(
            outgoing = listOf(
                Instruction(
                    name = "TIME_STRETCHING",
                    placement = Placement(),
                    automations = listOf(
                        Automation(
                            parameterId = "ts_rate",
                            startValue = ScalarSpec(1.0, null),
                            endValue = ScalarSpec(2.0, null)
                        )
                    )
                )
            )
        )
        val ramps = LaneExpander.resolveRamps(style, true, 0.0, 10.0, 120.0, 0.5)
        assertNotNull(LaneExpander.timeStretchRamp(ramps))
    }

    @Test
    fun shippedStylesResolveWithinRegionBoundsC2717() {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "app/src/main/assets/automix/TransitionStyles.json") }
            .firstOrNull { it.isFile }
        assumeTrue(file != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val catalog = file!!.inputStream().use(StyleCatalog::load)
        for (styleId in listOf(8, 9, 12, 15, 16, 17, 18, 19, 20)) {
            val style = catalog.byId(styleId)!!
            for (outgoing in listOf(true, false)) {
                val ramps = LaneExpander.resolveRamps(style, outgoing, 100.0, 108.0, 120.0, 0.5)
                for (r in ramps) {
                    assertTrue(r.startSec >= 100.0 - 1e-9, "style $styleId start: $r")
                    assertTrue(r.endSec <= 108.0 + 1e-9, "style $styleId end: $r")
                    assertTrue(r.endSec >= r.startSec - 1e-9, "style $styleId order: $r")
                }
            }
        }
    }

    @Test
    fun clampsPlacementAndAutomationAndCollapsesReversedWindows() {
        val style = StyleDef(
            id = 99,
            name = "clamp-test",
            durationBars = 4,
            outgoing = listOf(
                Instruction(
                    name = "MIXER",
                    placement = Placement(RelativeTime(0.0, -50.0), RelativeTime(1.0, 50.0)),
                    automations = listOf(
                        Automation(
                            parameterId = "full",
                            startTime = RelativeTime(0.0, -10.0),
                            endTime = RelativeTime(1.0, 10.0),
                            startValue = ScalarSpec(0.0, null),
                            endValue = ScalarSpec(1.0, null)
                        ),
                        Automation(
                            parameterId = "reversed",
                            startTime = RelativeTime(0.8, 0.0),
                            endTime = RelativeTime(0.2, 0.0),
                            startValue = ScalarSpec(0.0, null),
                            endValue = ScalarSpec(1.0, null)
                        ),
                        Automation(
                            parameterId = "nonFiniteValue",
                            startTime = RelativeTime(0.0, 0.0),
                            endTime = RelativeTime(0.5, 0.0),
                            startValue = ScalarSpec(Double.NaN, null),
                            endValue = ScalarSpec(1.0, null)
                        )
                    )
                ),
                Instruction(
                    name = "MIXER",
                    placement = Placement(RelativeTime(0.5, Double.NaN), RelativeTime(0.5, 0.0)),
                    automations = listOf(
                        Automation(
                            parameterId = "nanPlacement",
                            startTime = RelativeTime(0.0, Double.NEGATIVE_INFINITY),
                            endTime = RelativeTime(1.0, 0.0)
                        )
                    )
                )
            )
        )
        val ramps = LaneExpander.resolveRamps(style, true, 100.0, 108.0, 120.0, 0.5)
        assertEquals(3, ramps.size)
        val full = ramps.single { it.parameterId == "full" }
        assertEquals(100.0, full.startSec, tolerance)
        assertEquals(108.0, full.endSec, tolerance)

        val reversed = ramps.single { it.parameterId == "reversed" }
        // aStart = 106.4, aEnd = 101.6 -> collapsed to their midpoint 104.0
        assertEquals(104.0, reversed.startSec, tolerance)
        assertEquals(104.0, reversed.endSec, tolerance)

        val nanPlacement = ramps.single { it.parameterId == "nanPlacement" }
        // Non-finite placement start falls back to lower bound 100.0; pEnd resolves to 104.0.
        assertEquals(100.0, nanPlacement.startSec, tolerance)
        assertEquals(104.0, nanPlacement.endSec, tolerance)
    }
}

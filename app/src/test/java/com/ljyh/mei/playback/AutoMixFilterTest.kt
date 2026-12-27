package com.ljyh.mei.playback

import com.ljyh.mei.playback.automix.AutoMixFilterKind
import com.ljyh.mei.playback.automix.AutoMixStyle8Filter
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneTrack
import dev.amautomix.automix.scheduler.ResolvedRamp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The AutoMix style filters: biquad response, and sampling a lane's LP/HP tracks at a transition
 * progress. The filter values are the DSPGraph ones (lp_cutoff_freq in Hz, resonance 0..1).
 */
class AutoMixFilterTest {
    private val sampleRate = 48_000

    @Test
    fun lowPassKeepsLowsAndCutsHighs() {
        val coefficients = AutoMixBiquadCoefficients.lowPass(200.0, 0.0, sampleRate)

        assertTrue(gainAt(100.0, coefficients) > 0.8)
        assertTrue(gainAt(1_000.0, coefficients) < 0.2)
    }

    @Test
    fun highPassKeepsHighsAndCutsLows() {
        val coefficients = AutoMixBiquadCoefficients.highPass(2_000.0, 0.0, sampleRate)

        assertTrue(gainAt(5_000.0, coefficients) > 0.8)
        assertTrue(gainAt(200.0, coefficients) < 0.2)
    }

    @Test
    fun coefficientsFollowTheAppleBiquadFormula() {
        // And-Mix apple-schedule/style8_filter.c (= AutoMixStyle8Filter): Q = 10^(resonance*0.05),
        // cutoff clamped to >= 10 Hz, coefficients normalized by a0 (a1, a2, b0, b1, b2).
        val lowPass = AutoMixBiquadCoefficients.lowPass(1_000.0, 0.0, 44_100)
        assertEquals(-1.848496916f, lowPass.a1, 1e-6f)
        assertEquals(0.867418586f, lowPass.a2, 1e-6f)
        assertEquals(0.004730417f, lowPass.b0, 1e-6f)
        assertEquals(0.009460835f, lowPass.b1, 1e-6f)
        assertEquals(0.004730417f, lowPass.b2, 1e-6f)

        // HP 5 kHz, resonance 0.5 -> Q = 10^0.025, 48 kHz
        val highPass = AutoMixBiquadCoefficients.highPass(5_000.0, 0.5, 48_000)
        assertEquals(-1.232533378f, highPass.a1, 1e-6f)
        assertEquals(0.553574322f, highPass.a2, 1e-6f)
        assertEquals(0.696526925f, highPass.b0, 1e-6f)
        assertEquals(-1.393053850f, highPass.b1, 1e-6f)
        assertEquals(0.696526925f, highPass.b2, 1e-6f)

        // the Apple formula clamps the cutoff to at least 10 Hz (the old RBJ guess bypassed at 0.45*fs)
        val clamped = AutoMixBiquadCoefficients.lowPass(5.0, 0.0, 44_100)
        val tenHz = AutoMixBiquadCoefficients.lowPass(10.0, 0.0, 44_100)
        assertEquals(tenHz.b0, clamped.b0, 0.0f)
        assertEquals(tenHz.a1, clamped.a1, 0.0f)

        // a non-positive cutoff means "filter off" for the AutoMix settings
        assertEquals(AutoMixBiquadCoefficients.PASSTHROUGH, AutoMixBiquadCoefficients.lowPass(0.0, 0.0, 44_100))
    }

    @Test
    fun remixFiltersUseTheTahoeRemixResonanceMapping() {
        // TahoeDsp27.configureRemixFilter: resonance 0..0.95 -> Q = 0.70710678 / (1 - 0.82*res),
        // unlike the main lane filters' dB formula Q = 10^(res*0.05).
        val remix = AutoMixBiquadCoefficients.remix(highPass = false, cutoffHz = 1_000.0, resonance = 0.3, sampleRate = 48_000)
        val expectedQ = 0.70710678 / (1.0 - 0.82 * 0.3)
        val expected = AutoMixStyle8Filter.coefficientsForQ(AutoMixFilterKind.LOWPASS, 1_000f, expectedQ, 48_000.0)
        assertEquals(expected[2].toFloat(), remix.b0, 1e-6f)
        assertEquals(expected[3].toFloat(), remix.b1, 1e-6f)
        assertEquals(expected[0].toFloat(), remix.a1, 1e-6f)

        // the main-lane Apple formula keeps Q = 10^(0.3 * 0.05) = 1.034 and gives other coefficients
        val main = AutoMixBiquadCoefficients.lowPass(1_000.0, 0.3, 48_000)
        assertTrue(abs(main.b0 - remix.b0) > 1e-5f)
        // resonance is clamped to 0.95 for the remix filters (Q -> ~5.0)
        val clamped = AutoMixBiquadCoefficients.remix(false, 1_000.0, 2.0, 48_000)
        val maxRes = AutoMixBiquadCoefficients.remix(false, 1_000.0, 0.95, 48_000)
        assertEquals(maxRes.b0, clamped.b0, 0.0f)
    }

    @Test
    fun filterAtSamplesInTransitionSeconds() {
        val lowPass = LaneTrack(
            instructionName = "LOW_PASS",
            parameterId = "lp_cutoff_freq",
            points = listOf(AutomationPoint(0.0, 20_000.0), AutomationPoint(10.0, 200.0)),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneFilter(lowPassHz = lowPass),
            incoming = AutoMixLaneFilter(),
        )

        val start = autoMixFilterAt(0f, filters, filters.outgoing)!!
        assertEquals(20_000f, start.lowPassHz, 1f)
        assertEquals(AutoMixFilterState.DEFAULT_HIGH_PASS_HZ, start.highPassHz, 0.01f)

        val middle = autoMixFilterAt(0.5f, filters, filters.outgoing)!!
        assertEquals(10_100f, middle.lowPassHz, 5f)

        val end = autoMixFilterAt(1f, filters, filters.outgoing)!!
        assertEquals(200f, end.lowPassHz, 1f)

        assertNull(autoMixFilterAt(0.5f, filters, filters.incoming))
    }

    @Test
    fun remixFiltersStayOffUntilTheirOnValueCrossesHalf() {
        val on = LaneTrack("REMIX_FX", "remixfx_filter_a_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val cutoff = LaneTrack("REMIX_FX", "remixfx_filter_a_cutoff", listOf(AutomationPoint(0.0, 20.0), AutomationPoint(10.0, 1_000.0)))
        val type = LaneTrack("REMIX_FX", "remixfx_filter_a_type", listOf(AutomationPoint(0.0, 1.0), AutomationPoint(10.0, 1.0)))
        val filters = AutoMixStyleFilters(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneFilter(
                remixFilterAOn = on,
                remixFilterAType = type,
                remixFilterACutoff = cutoff,
            ),
            incoming = AutoMixLaneFilter(),
        )

        // on is below 0.5 at the very start: the cutoff is ignored and the filter stays off
        assertEquals(0f, autoMixFilterAt(0f, filters, filters.outgoing)!!.remixFilterAHz, 1e-3f)
        val half = autoMixFilterAt(0.5f, filters, filters.outgoing)!!
        assertEquals(510f, half.remixFilterAHz, 5f)
        assertTrue(half.remixFilterAHighPass)
        val end = autoMixFilterAt(1f, filters, filters.outgoing)!!
        assertEquals(1_000f, end.remixFilterAHz, 2f)
        // filter B was never mentioned by this lane
        assertEquals(0f, end.remixFilterBHz, 1e-3f)
    }

    @Test
    fun filterSchedulePublishesAsOneImmutableStateAndClearsCleanly() {
        val ramps = listOf(
            ResolvedRamp("HI_PASS", "hp_cutoff_freq", 0.0, 8.0, 20_000.0, 10.0, Curve.EASE_OUT_2),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            incomingRamps = ramps,
        )
        val state = AutoMixFilterState()
        state.armSchedule(filters, filters.incoming, ramps, 0L, 8_000L)
        val armed = state.currentSchedule()
        assertNotNull(armed)
        // Re-arming the same schedule keeps the object identity (the audio thread must not reset
        // its biquad memory on every prepare tick).
        state.armSchedule(filters, filters.incoming, ramps, 0L, 8_000L)
        assertSame(armed, state.currentSchedule())
        // Legacy per-tick writes do not drop an armed schedule.
        state.apply(AutoMixFilterSettings(lowPassHz = 500f, lowPassEnabled = true))
        assertSame(armed, state.currentSchedule())
        state.clearSchedule()
        assertNull(state.currentSchedule())
        assertEquals(AutoMixFilterState.DEFAULT_LOW_PASS_HZ, state.snapshot().lowPassHz, 0.01f)
        state.armSchedule(filters, filters.incoming, ramps, 0L, 8_000L)
        state.reset()
        assertNull(state.currentSchedule())
    }

    @Test
    fun defaultFilterStateIsBypassed() {
        val state = AutoMixFilterState()

        assertEquals(AutoMixFilterState.DEFAULT_LOW_PASS_HZ, state.snapshot().lowPassHz, 0.01f)
        assertEquals(AutoMixFilterState.DEFAULT_HIGH_PASS_HZ, state.snapshot().highPassHz, 0.01f)

        state.apply(AutoMixFilterSettings(lowPassHz = 800f, lowPassResonance = 0.4f, highPassHz = 250f))
        assertEquals(800f, state.snapshot().lowPassHz, 0.01f)
        assertEquals(250f, state.snapshot().highPassHz, 0.01f)

        state.reset()
        assertEquals(AutoMixFilterState.DEFAULT_LOW_PASS_HZ, state.snapshot().lowPassHz, 0.01f)
    }

    /** Steady-state peak amplitude of a unit sine at [frequency] after the biquad. */
    private fun gainAt(frequency: Double, coefficients: AutoMixBiquadCoefficients): Double {
        val state = AutoMixBiquadState()
        val samples = sampleRate
        var peak = 0.0
        for (index in 0 until samples) {
            val input = sin(2.0 * PI * frequency * index / sampleRate).toFloat()
            val output = state.process(input, coefficients)
            if (index > samples / 4) peak = maxOf(peak, abs(output).toDouble())
        }
        return peak
    }

    @Test
    fun highPassResonanceIsSampledAndUsedByTheBiquad() {
        val hpReso = LaneTrack("HIGH_PASS", "hp_reso", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 12.0)))
        val hpHz = LaneTrack("HIGH_PASS", "hp_cutoff_freq", listOf(AutomationPoint(0.0, 2_000.0), AutomationPoint(10.0, 2_000.0)))
        val filters = AutoMixStyleFilters(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneFilter(highPassHz = hpHz, highPassResonance = hpReso),
            incoming = AutoMixLaneFilter(),
        )
        assertEquals(0f, autoMixFilterAt(0f, filters, filters.outgoing)!!.highPassResonance, 1e-4f)
        assertEquals(12f, autoMixFilterAt(1f, filters, filters.outgoing)!!.highPassResonance, 1e-3f)
        assertEquals(0f, AutoMixFilterSettings().highPassResonance, 0f)
        // the resonance changes the high-pass Q: Q = 10^(12 * 0.05) = 3.98 at 12 dB
        val flat = AutoMixBiquadCoefficients.highPass(2_000.0, 0.0, 48_000)
        val peaked = AutoMixBiquadCoefficients.highPass(2_000.0, 12.0, 48_000)
        assertTrue(abs(flat.b1 - peaked.b1) > 1e-4f)
        // the filter state carries the resonance through apply/snapshot
        val state = AutoMixFilterState()
        state.apply(AutoMixFilterSettings(highPassHz = 250f, highPassResonance = 6f))
        assertEquals(6f, state.snapshot().highPassResonance, 1e-4f)
    }

    @Test
    fun remixFilterTypeTwoMapsTheKnobOntoBothFilters() {
        // TahoeDsp27.configureRemixFilter type 2: norm = log10(min(fc,20000)/20)/3; below 0.5 a
        // low-pass at fc^2/20, from 0.5 a high-pass at fc^2/20000.
        fun check(type: Int, cutoff: Float, highPass: Boolean, effective: Double) {
            val shape = remixFilterShapeOf(type, cutoff)
            assertTrue("shape for type " + type + " at " + cutoff + ": " + shape, shape != null)
            assertEquals("high-pass for type " + type + " at " + cutoff, highPass, shape!!.first)
            assertEquals("effective cutoff for type " + type + " at " + cutoff, effective, shape.second, 1e-6)
        }
        check(2, 20f, false, 20.0)
        check(2, 200f, false, 2_000.0)
        check(2, 300f, false, 4_500.0)
        check(2, 2_000f, true, 200.0)
        check(2, 20_000f, true, 20_000.0)
        // type 0 = LP (off >= 19.5 kHz), type 1 = HP (off <= 22 Hz)
        check(0, 1_000f, false, 1_000.0)
        assertNull(remixFilterShapeOf(0, 20_000f))
        check(1, 100f, true, 100.0)
        assertNull(remixFilterShapeOf(1, 20f))
        assertNull(remixFilterShapeOf(2, 0f))
    }

    @Test
    fun remixFilterTypeIsSampledAsAnInteger() {
        val type = LaneTrack("REMIX_FX", "remixfx_filter_a_type", listOf(AutomationPoint(0.0, 2.0), AutomationPoint(10.0, 2.0)))
        val cutoff = LaneTrack("REMIX_FX", "remixfx_filter_a_cutoff", listOf(AutomationPoint(0.0, 200.0), AutomationPoint(10.0, 2_000.0)))
        val filters = AutoMixStyleFilters(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneFilter(remixFilterAType = type, remixFilterACutoff = cutoff),
            incoming = AutoMixLaneFilter(),
        )
        val settings = autoMixFilterAt(0.5f, filters, filters.outgoing)!!
        assertEquals(2, settings.remixFilterAType)
        assertFalse(settings.remixFilterAHighPass)
        // type 2 with a 200 Hz knob is a low-pass at 2 kHz; type 1 with the same knob was a high-pass
        val manual = AutoMixFilterSettings(remixFilterAHz = 200f, remixFilterAType = 2)
        assertEquals(2, manual.remixFilterAType)
        assertFalse(manual.remixFilterAHighPass)
        assertTrue(manual.copy(remixFilterAType = 1).remixFilterAHighPass)
    }

    // --- task-38: the extracted filter DSP used inside AutoMixEffectDsp ---

    @Test
    fun mainFilterDspRunsTheHighPassThenTheLowPass() {
        // TahoeDsp27.processSubBlock L499-505: hp1 then lp1. The old AutoMixFilterProcessor ran the
        // low-pass first; the extracted filter DSP follows the native order.
        val dsp = AutoMixFilterDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixFilterSettings(lowPassHz = 500f, highPassHz = 2_000f))
        assertFalse(dsp.isBypassed)
        val highPassState = AutoMixBiquadState()
        val lowPassState = AutoMixBiquadState()
        val hp = AutoMixBiquadCoefficients.highPass(2_000.0, 0.0, sampleRate)
        val lp = AutoMixBiquadCoefficients.lowPass(500.0, 0.0, sampleRate)
        for (index in 0 until 1_000) {
            val input = sin(2.0 * PI * 300.0 * index / sampleRate).toFloat()
            val expected = lowPassState.process(highPassState.process(input, hp), lp)
            assertEquals("frame $index", expected, dsp.process(input, 0), 1e-6f)
        }
    }

    @Test
    fun extractedFilterDspAppliesTheMainPairThenTheRemixPair() {
        // The standalone AutoMixFilterProcessor order is preserved for callers that still insert
        // it directly: main pair, then remix Filter A/B.
        val dsp = AutoMixFilterDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixFilterSettings(
                highPassHz = 100f,
                lowPassHz = 6_000f,
                remixFilterAHz = 1_000f,
                remixFilterAType = 0,
            )
        )
        val mainHighPass = AutoMixBiquadState()
        val mainLowPass = AutoMixBiquadState()
        val remix = AutoMixBiquadState()
        val hp = AutoMixBiquadCoefficients.highPass(100.0, 0.0, sampleRate)
        val lp = AutoMixBiquadCoefficients.lowPass(6_000.0, 0.0, sampleRate)
        val remixLp = AutoMixBiquadCoefficients.remix(false, 1_000.0, 0.0, sampleRate)
        val fxFadeAlpha = (1.0 - kotlin.math.exp(-1.0 / (sampleRate * 0.010))).toFloat()
        var mixA = 0f
        for (index in 0 until 1_000) {
            val input = if (index == 0) 1f else 0f
            mixA += (1f - mixA) * fxFadeAlpha
            if (mixA <= 1e-5f) mixA = 0f
            val mainOut = mainLowPass.process(mainHighPass.process(input, hp), lp)
            val filtered = remix.process(mainOut, remixLp)
            val expected = mainOut + (filtered - mainOut) * mixA
            assertEquals("frame $index", expected, dsp.process(input, 0), 1e-6f)
        }
        // the defaults bypass every filter
        val idle = AutoMixFilterDsp()
        idle.configure(sampleRate, 1)
        idle.apply(AutoMixFilterSettings())
        assertTrue(idle.isBypassed)
    }

    @Test
    fun remixFilterActivationMatchesExactTenMillisecondCurveOncePerStereoFrame() {
        val dsp = AutoMixFilterDsp()
        dsp.configure(sampleRate, 2)
        dsp.apply(AutoMixFilterSettings(remixFilterAHz = 1_000f, remixFilterAType = 0))
        val expectedAlpha = (1.0 - kotlin.math.exp(-1.0 / (sampleRate * 0.010))).toFloat()
        assertEquals(expectedAlpha, dsp.fxFadeAlpha, 1e-9f)

        val coeff = AutoMixBiquadCoefficients.remix(false, 1_000.0, 0.0, sampleRate)
        val refL = AutoMixBiquadState()
        val refR = AutoMixBiquadState()
        var refMix = 0f
        for (frame in 0 until 4_800) {
            val inputL = sin(2.0 * PI * 5_000.0 * frame / sampleRate).toFloat()
            val inputR = (0.5 * kotlin.math.cos(2.0 * PI * 3_000.0 * frame / sampleRate)).toFloat()
            refMix += (1f - refMix) * expectedAlpha
            if (refMix <= 1e-5f) refMix = 0f
            val fl = refL.process(inputL, coeff)
            val fr = refR.process(inputR, coeff)
            val expectedL = inputL + (fl - inputL) * refMix
            val expectedR = inputR + (fr - inputR) * refMix
            val outL = dsp.processRemix(inputL, 0)
            val outR = dsp.processRemix(inputR, 1)
            assertEquals("left crossfade frame $frame", expectedL, outL, 1e-5f)
            assertEquals("right crossfade shares frame mix frame $frame", expectedR, outR, 1e-5f)
            assertEquals("smoother advances once per stereo frame $frame", refMix, dsp.faMixSmoothed, 1e-6f)
            when (frame + 1) {
                1 -> {
                    // First frame mix ~ 0.00208 (not 1.0): nearly dry output.
                    assertEquals(expectedAlpha.toDouble(), dsp.faMixSmoothed.toDouble(), 1e-7)
                    assertTrue(dsp.faMixSmoothed in 0.002f..0.0022f)
                }
                480 -> {
                    // 10 ms: one-pole reaches 1 - exp(-0.01/0.01) ~ 0.6321, not 1.0.
                    val expected10ms = 1.0 - kotlin.math.exp(-1.0)
                    assertEquals(expected10ms, dsp.faMixSmoothed.toDouble(), 1e-4)
                    assertEquals(0.6321205588285577, dsp.faMixSmoothed.toDouble(), 1e-4)
                }
            }
        }
        assertTrue("100 ms mix > 0.9999, got " + dsp.faMixSmoothed, dsp.faMixSmoothed > 0.9999f)
    }

    @Test
    fun remixFilterFadeOutIsSmoothAndUsesLastCoefficientsBeforeBitExactDry() {
        val dsp = AutoMixFilterDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixFilterSettings(remixFilterAHz = 300f, remixFilterAType = 0))
        val alpha = (1.0 - kotlin.math.exp(-1.0 / (sampleRate * 0.010))).toFloat()
        val coeff = AutoMixBiquadCoefficients.remix(false, 300.0, 0.0, sampleRate)
        val refFilter = AutoMixBiquadState()

        // Step helper matching TahoeDsp27 G2 (advance mix, snap <=1e-5 to 0, run filter iff mix>1e-5).
        fun step(input: Float, targetOn: Boolean, state: AutoMixBiquadState, mixBox: FloatArray): Float {
            mixBox[0] += ((if (targetOn) 1f else 0f) - mixBox[0]) * alpha
            if (mixBox[0] <= 1e-5f) mixBox[0] = 0f
            return if (mixBox[0] > 1e-5f) {
                val f = state.process(input, coeff)
                input + (f - input) * mixBox[0]
            } else {
                input
            }
        }
        val mixBox = floatArrayOf(0f)
        for (i in 0 until 9_600) {
            val input = sin(2.0 * PI * 5_000.0 * i / sampleRate).toFloat()
            step(input, true, refFilter, mixBox)
            dsp.processRemix(input, 0)
        }
        assertTrue(dsp.faMixSmoothed > 0.9999f)

        dsp.configureForSubBlock(AutoMixFilterSettings(), 64)
        var sawNonDry = false
        var outAtFadeStart = 0f
        for (i in 0 until 6_000) {
            val input = sin(2.0 * PI * 5_000.0 * (9_600 + i) / sampleRate).toFloat()
            val expected = step(input, false, refFilter, mixBox)
            val actual = dsp.processRemix(input, 0)
            assertEquals("fade-out crossfade frame $i", expected, actual, 1e-5f)
            if (i == 0) {
                outAtFadeStart = actual
                assertTrue("first off frame must still have mix > 0.99: " + dsp.faMixSmoothed, dsp.faMixSmoothed > 0.99f)
            }
            if (kotlin.math.abs(actual - input) > 0.05f) sawNonDry = true
        }
        assertTrue("fade-out must not jump straight to dry on frame 0 (out=$outAtFadeStart)", sawNonDry)
        assertEquals(0f, dsp.faMixSmoothed, 0f)
        assertTrue("fully faded out filter reports bypassed", dsp.isBypassed)
        val dryInput = 0.37f
        assertEquals(dryInput, dsp.processRemix(dryInput, 0), 0f)
    }

    @Test
    fun remixFilterBiquadMemoryIsRetainedAcrossOffOnAndFreezeThaw() {
        val dsp = AutoMixFilterDsp()
        dsp.configure(sampleRate, 1)
        val onSettings = AutoMixFilterSettings(remixFilterAHz = 1_200f, remixFilterAType = 0)
        val alpha = (1.0 - kotlin.math.exp(-1.0 / (sampleRate * 0.010))).toFloat()
        val coeff = AutoMixBiquadCoefficients.remix(false, 1_200.0, 0.0, sampleRate)
        val neverResetRef = AutoMixBiquadState()
        val mixBox = floatArrayOf(0f)

        fun referenceStep(input: Float, targetOn: Boolean): Float {
            mixBox[0] += ((if (targetOn) 1f else 0f) - mixBox[0]) * alpha
            if (mixBox[0] <= 1e-5f) mixBox[0] = 0f
            return if (mixBox[0] > 1e-5f) {
                val f = neverResetRef.process(input, coeff)
                input + (f - input) * mixBox[0]
            } else {
                input
            }
        }

        var time = 0
        fun runChunk(frames: Int, on: Boolean, settings: AutoMixFilterSettings) {
            dsp.configureForSubBlock(settings, 64)
            repeat(frames) {
                val input = (0.4 * sin(2.0 * PI * 700.0 * time / sampleRate) + 0.2 * sin(0.37 * time)).toFloat()
                val expected = referenceStep(input, on)
                assertEquals("memory continuity t=$time on=$on", expected, dsp.processRemix(input, 0), 1e-5f)
                time++
            }
        }

        runChunk(500, true, onSettings)
        // Brief off (< mix reaching 1e-5): filter keeps running from existing x/y state.
        runChunk(100, false, AutoMixFilterSettings())
        assertTrue(mixBox[0] > 0.4f)
        runChunk(200, true, onSettings)
        // Long off until mix reaches 0 and biquad freezes, then re-open from frozen memory.
        runChunk(20_000, false, AutoMixFilterSettings())
        assertEquals(0f, dsp.faMixSmoothed, 0f)
        assertEquals(0f, mixBox[0], 0f)
        runChunk(500, true, onSettings)
    }

    @Test
    fun remixCutoffSmoothingAdvancesEverySubBlockEvenWithUnchangedSettings() {
        val dsp = AutoMixFilterDsp()
        dsp.configure(sampleRate, 2)
        val alphaCut = 1.0 - kotlin.math.exp(-(64.0 / sampleRate) / 0.050)

        dsp.configureForSubBlock(AutoMixFilterSettings(remixFilterAHz = 1_000f), 64)
        assertEquals(1_000.0, dsp.smoothedCutoffA, 0.0) // first on sub-block snaps

        val moving = AutoMixFilterSettings(remixFilterAHz = 6_000f)
        var expected = 1_000.0
        dsp.configureForSubBlock(moving, 64)
        expected += (6_000.0 - expected) * alphaCut
        assertEquals(expected, dsp.smoothedCutoffA, 1e-9)

        // Identical settings on the next sub-block MUST still advance the 50 ms smoother.
        dsp.configureForSubBlock(moving, 64)
        expected += (6_000.0 - expected) * alphaCut
        assertEquals(expected, dsp.smoothedCutoffA, 1e-9)
        repeat(10) {
            dsp.configureForSubBlock(moving, 64)
            expected += (6_000.0 - expected) * alphaCut
            assertEquals(expected, dsp.smoothedCutoffA, 1e-9)
        }

        // Off resets the cutoff smoother to -1; next on snaps directly to its target.
        dsp.configureForSubBlock(AutoMixFilterSettings(), 64)
        assertEquals(-1.0, dsp.smoothedCutoffA, 0.0)
        dsp.configureForSubBlock(AutoMixFilterSettings(remixFilterAHz = 4_000f), 64)
        assertEquals(4_000.0, dsp.smoothedCutoffA, 0.0)
    }

    @Test
    fun remixCutoffSweepIntoInactiveLpRegionResetsSmootherAndFadesOutInsteadOfHardCut() {
        val dsp = AutoMixFilterDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixFilterSettings(remixFilterAHz = 18_000f, remixFilterAType = 0))
        // Bring mix near full on so the subsequent fade-out is observable.
        repeat(9_600) { dsp.processRemix(0.3f, 0) }
        assertTrue(dsp.faMixSmoothed > 0.99f)

        val sweeping = AutoMixFilterSettings(remixFilterAHz = 25_000f, remixFilterAType = 0)
        var crossed = false
        var mixBeforeCrossing = 0f
        for (block in 0 until 2_000) {
            mixBeforeCrossing = dsp.faMixSmoothed
            dsp.configureForSubBlock(sweeping, 64)
            if (dsp.smoothedCutoffA < 0.0) {
                crossed = true
                break
            }
        }
        assertTrue("LP cutoff 25 kHz target must sweep across 19.5 kHz active boundary", crossed)
        assertEquals(-1.0, dsp.smoothedCutoffA, 0.0)

        // Over the next 64 samples the mix must decay from mixBeforeCrossing by (1-alpha)^64,
        // not drop instantly to 0.
        val alpha = (1.0 - kotlin.math.exp(-1.0 / (sampleRate * 0.010))).toFloat()
        var expectedMix = mixBeforeCrossing
        for (i in 0 until 64) {
            expectedMix += (0f - expectedMix) * alpha
            if (expectedMix <= 1e-5f) expectedMix = 0f
            dsp.processRemix(0.5f, 0)
        }
        assertTrue(expectedMix > 0.5f)
        assertEquals(expectedMix, dsp.faMixSmoothed, 1e-4f)
    }

    @Test
    fun remixCutoffDefaultAtSongTimeWhenOnWithoutCutoffRampIs1000Hz() {
        // Lead updates autoMixFilterSettingsAtSongTime's cutoff fallback to 1000 Hz (G1).
        val onOnly = listOf(
            ResolvedRamp("REMIX_FX", "remixfx_filter_a_on", 0.0, 8.0, 1.0, 1.0, Curve.LINEAR),
        )
        val sampled = autoMixFilterSettingsAtSongTime(onOnly, 1.0)
        assertEquals(1_000f, sampled.remixFilterAHz, 0f)
        assertEquals(0f, sampled.remixFilterBHz, 0f)
    }

}

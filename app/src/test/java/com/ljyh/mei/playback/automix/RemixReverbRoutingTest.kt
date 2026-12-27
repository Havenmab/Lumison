package com.ljyh.mei.playback.automix

import com.ljyh.mei.playback.AutoMixEffectDsp
import com.ljyh.mei.playback.AutoMixEffectSettings
import com.ljyh.mei.playback.AutoMixLaneEffect
import com.ljyh.mei.playback.AutoMixStyleEffects
import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneTrack
import com.ljyh.mei.playback.autoMixEffectAt
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * REMIX_FX reverb routing parity with TahoeDsp27 L279/L327-331/L373-375/L487-490:
 * the remix reverb is an AppleReverb2 (NOT CPlatinumVerb), run as
 * setParams(rxRevTime, rxRevTime * 0.7, 100, 0), with ring layout .008/.05 s and fixed seed 1.
 * rxRevTime defaults to 1 s and clamps 0.2..20; RXvs defaults 0; RXvd/RXvw default 1.
 * Beta44 G6 adds a dedicated 250 Hz first-order high-pass on the wet output and a 10 ms
 * activation wet-mix smoother (off branch adds no wet and decrements smoother linearly).
 */
class RemixReverbRoutingTest {
    private val rate = 48_000

    private fun expectedRings(seed: Int = 1, minimum: Float = 0.008f, maximum: Float = 0.05f): IntArray {
        val lengths = IntArray(AutoMixReverb2.DELAY_COUNT)
        AutoMixReverb2.reverbLengths(lengths, rate.toDouble(), minimum, maximum, AutoMixReverb2.draws(seed))
        return lengths
    }

    private fun reverbOnlyDsp(settings: AutoMixEffectSettings): AutoMixEffectDsp {
        val dsp = AutoMixEffectDsp()
        dsp.configure(rate, 1)
        dsp.apply(settings)
        return dsp
    }

    /** Target setParams: low = time, high = time * 0.7, wet 100%, gain 0 dB. */
    private fun targetReverb(seconds: Float): AutoMixReverb2 {
        val time = seconds.coerceIn(0.2f, 20f)
        return AutoMixReverb2(rate.toDouble(), clampRingWrite = true).also {
            it.initialize(0.008f, 0.05f, 1, time, time * 0.7f, 100f, 0f, randomize = true)
        }
    }

    /** Independent reference of the G6 1st-order 250 Hz HPF (bilinear k=tan(omega/2), DF1). */
    private class ReferenceHighPass(sr: Int) {
        private val omega = minOf(2.0 * PI * 250.0 / sr, 3.1101767270538954)
        private val k = kotlin.math.tan(omega * 0.5)
        private val b0 = 1.0 / (1.0 + k)
        private val b1 = -b0
        private val a1 = (k - 1.0) / (1.0 + k)
        private var x1 = 0.0
        private var y1 = 0.0

        fun process(input: Float): Float {
            val x = input.toDouble()
            val y = b0 * x + b1 * x1 - a1 * y1
            x1 = x
            y1 = y
            return y.toFloat()
        }
    }

    @Test
    fun remixReverbDefaultsMatchTheTarget() {
        val defaults = AutoMixEffectSettings()
        assertFalse(defaults.reverbOn)
        assertEquals("RXvs send default", 0f, defaults.reverbSend, 0f)
        assertEquals("RXvd dry default", 1f, defaults.reverbDry, 0f)
        assertEquals("RXvw wet default", 1f, defaults.reverbWet, 0f)
        assertEquals("RXvt time default", 1f, defaults.reverbSeconds, 0f)
    }

    @Test
    fun remixSamplerClampsTimeAndKeepsTheTargetDefaults() {
        fun track(id: String, start: Float, end: Float) =
            LaneTrack("REMIX_FX", id, listOf(AutomationPoint(0.0, start.toDouble()), AutomationPoint(10.0, end.toDouble())))

        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                reverbOn = track("remixfx_reverb_on", 0f, 1f),
                reverbTime = track("remixfx_reverb_time", 0.01f, 100f),
            ),
            incoming = AutoMixLaneEffect(),
        )
        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertFalse(start.reverbOn)
        assertTrue(end.reverbOn)
        assertEquals("rxRevTime clamp low (TahoeDsp27 L328)", 0.2f, start.reverbSeconds, 1e-5f)
        assertEquals("rxRevTime clamp high (TahoeDsp27 L328)", 20f, end.reverbSeconds, 1e-4f)
        // Missing RXvs/RXvd/RXvw tracks keep the target eval defaults.
        assertEquals(0f, end.reverbSend, 0f)
        assertEquals(1f, end.reverbDry, 0f)
        assertEquals(1f, end.reverbWet, 0f)

        // Missing RXvt keeps default 1 s.
        val missing = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(reverbOn = track("remixfx_reverb_on", 1f, 1f)),
            incoming = AutoMixLaneEffect(),
        )
        assertEquals(1f, autoMixEffectAt(0f, missing, missing.outgoing)!!.reverbSeconds, 0f)
    }

    @Test
    fun remixUsesAppleReverb2SetParamsTimeAndHighDecay() {
        // 6 s: low = 6, high = 4.2 (not 0.99 * 6 both, the old CPlatinum approximation).
        val dsp = reverbOnlyDsp(
            AutoMixEffectSettings(
                dryGain = 1f,
                wetGain = 0f,
                reverbOn = true,
                reverbSend = 1f,
                reverbDry = 0f,
                reverbWet = 1f,
                reverbSeconds = 6f,
            ),
        )
        val expected = targetReverb(6f)
        val hpf = ReferenceHighPass(rate)
        val alpha = (1.0 - exp(-1.0 / (rate * 0.010))).toFloat()
        var mix = 0f
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        val frames = 6_000
        for (index in 0 until frames) {
            val input = if (index == 0) 1f else 0f
            val actual = dsp.process(input, 0)
            expected.renderFrame(input, input, out, scratch)
            mix += (1f - mix) * alpha
            assertEquals("setParams(6, 4.2, 100, 0) + 250Hz HPF frame " + index, hpf.process(out[0]) * mix, actual, 1e-6f)
        }
        assertEquals("ring layout .008/.05 s seed 1", expectedRings().toList(), dsp.remixReverbRingFrames!!.toList())
    }

    @Test
    fun remixTimeChangeUpdatesDecayAndKeepsRingHistory() {
        val initial = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            reverbOn = true,
            reverbSend = 1f,
            reverbDry = 0f,
            reverbWet = 1f,
            reverbSeconds = 6f,
        )
        val dsp = reverbOnlyDsp(initial)
        val rings = dsp.remixReverbRingFrames!!.copyOf()
        val expected = targetReverb(6f)
        val hpf = ReferenceHighPass(rate)
        val alpha = (1.0 - exp(-1.0 / (rate * 0.010))).toFloat()
        var mix = 0f
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        val firstFrames = 400
        for (index in 0 until firstFrames) {
            val input = if (index == 0) 1f else 0f
            expected.renderFrame(input, input, out, scratch)
            mix += (1f - mix) * alpha
            assertEquals("initial frame " + index, hpf.process(out[0]) * mix, dsp.process(input, 0), 1e-6f)
        }
        // rxRevTime changes: 6 -> 2 s; setParams(2, 1.4, 100, 0) keeps ring history and mix smoother.
        dsp.apply(initial.copy(reverbSeconds = 2f))
        assertEquals("time change keeps the ring layout", rings.toList(), dsp.remixReverbRingFrames!!.toList())
        expected.update(2f, 1.4f, 100f, 0f)
        for (index in firstFrames until 8_000) {
            val actual = dsp.process(0f, 0)
            expected.renderFrame(0f, 0f, out, scratch)
            mix += (1f - mix) * alpha
            assertEquals("updated frame " + index, hpf.process(out[0]) * mix, actual, 1e-6f)
        }
    }

    @Test
    fun remixEnsureReverbClampsTimeToPointTwoThroughTwenty() {
        fun outputFor(seconds: Float): FloatArray {
            val dsp = reverbOnlyDsp(
                AutoMixEffectSettings(
                    dryGain = 1f,
                    wetGain = 0f,
                    reverbOn = true,
                    reverbSend = 1f,
                    reverbDry = 0f,
                    reverbWet = 1f,
                    reverbSeconds = seconds,
                ),
            )
            return FloatArray(2_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }
        }
        val alpha = (1.0 - exp(-1.0 / (rate * 0.010))).toFloat()
        fun expectedFor(clampedSeconds: Float): FloatArray {
            val reverb = targetReverb(clampedSeconds)
            val hpf = ReferenceHighPass(rate)
            var mix = 0f
            val scratch = FloatArray(16)
            val out = FloatArray(2)
            return FloatArray(2_000) { index ->
                val input = if (index == 0) 1f else 0f
                reverb.renderFrame(input, input, out, scratch)
                mix += (1f - mix) * alpha
                hpf.process(out[0]) * mix
            }
        }

        val low = outputFor(0.01f)
        val lowExpected = expectedFor(0.2f)
        for (index in low.indices) assertEquals("low clamp frame $index", lowExpected[index], low[index], 1e-6f)

        val high = outputFor(100f)
        val highExpected = expectedFor(20f)
        for (index in high.indices) assertEquals("high clamp frame $index", highExpected[index], high[index], 1e-6f)
    }

    @Test
    fun remixRunsWheneverOnEvenWithZeroSendOrWet() {
        // TahoeDsp27 L373/L487-490: rxRevOn gates the branch; send only scales the reverb input
        // and the dry/wet pair still applies when send = 0 or wet = 0.
        val zeroSend = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            reverbOn = true,
            reverbSend = 0f,
            reverbDry = 0.5f,
            reverbWet = 0.5f,
            reverbSeconds = 2f,
        )
        val dspSend = reverbOnlyDsp(zeroSend)
        assertNotNull("setParams/ensureReverb runs whenever on", dspSend.remixReverbRingFrames)
        assertEquals("dry still applies at send=0", 0.5f, dspSend.process(1f, 0), 1e-6f)

        val zeroWet = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            reverbOn = true,
            reverbSend = 1f,
            reverbDry = 0.5f,
            reverbWet = 0f,
            reverbSeconds = 2f,
        )
        val dspWet = reverbOnlyDsp(zeroWet)
        assertEquals("dry still applies at wet=0", 0.5f, dspWet.process(1f, 0), 1e-6f)
    }

    @Test
    fun remixDryAndWetMixAndSendFollowTarget() {
        // TahoeDsp27 L487-490: reverb input = l * send, output = l * dry + reverb.out * wet.
        val dry = 0.6f
        val wet = 0.4f
        val send = 0.5f
        val settings = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            reverbOn = true,
            reverbSend = send,
            reverbDry = dry,
            reverbWet = wet,
            reverbSeconds = 3f,
        )
        val dsp = reverbOnlyDsp(settings)
        val reverb = targetReverb(3f)
        val hpf = ReferenceHighPass(rate)
        val alpha = (1.0 - exp(-1.0 / (rate * 0.010))).toFloat()
        var mix = 0f
        val scratch = FloatArray(16)
        val out = FloatArray(2)
        for (index in 0 until 4_000) {
            val input = if (index == 0) 1f else 0f
            val actual = dsp.process(input, 0)
            reverb.renderFrame(input * send, input * send, out, scratch)
            mix += (1f - mix) * alpha
            val expected = input * dry + hpf.process(out[0]) * (wet * mix)
            assertEquals("dry/wet/send with G6 HPF and mix smoother frame " + index, expected, actual, 1e-6f)
        }
    }

    @Test
    fun remixReverbHighPassCoefficientsDcRejectionAnd2kHzRetention() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(rate, 2)
        val coeffs = dsp.remixReverbHpfCoefficients()
        val omega = minOf(2.0 * PI * maxOf(10.0, 250.0) / rate, 3.1101767270538954)
        val k = kotlin.math.tan(omega * 0.5)
        val expectedB0 = 1.0 / (1.0 + k)
        val expectedA1 = (k - 1.0) / (1.0 + k)
        assertEquals(expectedB0, coeffs[0], 1e-12)
        assertEquals(-expectedB0, coeffs[1], 1e-12)
        assertEquals(expectedA1, coeffs[2], 1e-12)
        // Exact double values computed from the bilinear formula at 48 kHz.
        assertEquals(0.9838995444653996, coeffs[0], 1e-12)
        assertEquals(-0.9677990889307994, coeffs[2], 1e-12)

        // DC input 1.0 decays below 0.01 after 9600 frames on the pure HPF helper.
        var dcOut = 0f
        repeat(9_600) { dcOut = dsp.processRemixReverbHpf(1f, 0) }
        assertTrue("DC after 9600 frames must decay below 0.01, got $dcOut", kotlin.math.abs(dcOut) < 0.01f)

        // 2 kHz sine RMS retention is ~0.9924 (> 0.95).
        val fresh = AutoMixEffectDsp()
        fresh.configure(rate, 2)
        var inSq = 0.0
        var outSq = 0.0
        for (i in 0 until 48_000) {
            val input = sin(2.0 * PI * 2_000.0 * i / rate).toFloat()
            val out = fresh.processRemixReverbHpf(input, 0)
            if (i >= 2_000) {
                inSq += input * input.toDouble()
                outSq += out * out.toDouble()
            }
        }
        val ratio = kotlin.math.sqrt(outSq / inSq)
        assertTrue("2 kHz RMS retention ratio must exceed 0.95, got $ratio", ratio > 0.95)
    }

    @Test
    fun remixFreezeReverbActivationRampAndOffLinearDecayMatchUpstreamQuirks() {
        val base = AutoMixEffectSettings(
            dryGain = 1f,
            wetGain = 0f,
            reverbOn = false,
            reverbSend = 1f,
            reverbDry = 0f,
            reverbWet = 1f,
            reverbSeconds = 2f,
        )
        val dsp = reverbOnlyDsp(base)
        val alpha = (1.0 - exp(-1.0 / (rate * 0.010))).toFloat()
        assertEquals(alpha, dsp.fxFadeAlpha, 1e-9f)
        assertEquals(0.002081164700700744, dsp.fxFadeAlpha.toDouble(), 1e-9)
        assertEquals(0f, dsp.rxRevMixSmoothed, 0f)

        // First on frame: smoother == fxFadeAlpha (~0.002081, not 1.0), wet scales by smoother.
        dsp.apply(base.copy(reverbOn = true))
        dsp.process(1f, 0)
        assertEquals(alpha.toDouble(), dsp.rxRevMixSmoothed.toDouble(), 1e-9)
        val after100Expected = run {
            var m = alpha
            repeat(99) { m += (1f - m) * alpha }
            m
        }
        repeat(99) { dsp.process(if (it == 0) 0.5f else 0f, 0) }
        assertEquals(after100Expected.toDouble(), dsp.rxRevMixSmoothed.toDouble(), 1e-7)

        // Compare against independent reverb+HPF reference scaled by the smoother to prove wet
        // follows the ramp rather than instant full wet; also run a full-wet reference (smoother=1).
        val refA = targetReverb(2f)
        val hpfA = ReferenceHighPass(rate)
        val refFull = targetReverb(2f)
        val hpfFull = ReferenceHighPass(rate)
        val rampDsp = reverbOnlyDsp(base.copy(reverbOn = true))
        val scratch = FloatArray(16)
        val outA = FloatArray(2)
        val outFull = FloatArray(2)
        var m = 0f
        var earlyEnergyRamp = 0.0
        var earlyEnergyFull = 0.0
        for (i in 0 until 480) {
            val input = if (i == 0) 1f else 0f
            val actual = rampDsp.process(input, 0)
            refA.renderFrame(input, input, outA, scratch)
            refFull.renderFrame(input, input, outFull, scratch)
            m += (1f - m) * alpha
            val expected = hpfA.process(outA[0]) * (1f * m)
            assertEquals("activation wet envelope frame $i", expected, actual, 1e-6f)
            val fullWetSample = hpfFull.process(outFull[0])
            earlyEnergyRamp += actual * actual.toDouble()
            earlyEnergyFull += fullWetSample * fullWetSample.toDouble()
        }
        // At 10 ms (480 frames) mix is ~0.63; accumulated wet energy in first 10 ms is well below full wet.
        assertTrue("ramp energy $earlyEnergyRamp must be < full-wet energy $earlyEnergyFull", earlyEnergyRamp < earlyEnergyFull * 0.9)

        // Off branch: output reverts immediately to input unchanged (dryGain=1 -> output == input),
        // no wet added, and internal smoother decrements linearly by fxFadeAlpha down to 0.
        val residualBeforeOff = rampDsp.rxRevMixSmoothed
        assertTrue(residualBeforeOff > 0f)
        rampDsp.apply(base.copy(reverbOn = false))
        for (i in 0 until 4_800) {
            val dryInput = if (i % 7 == 0) 0.6f else 0.2f
            val out = rampDsp.process(dryInput, 0)
            assertEquals("off frame $i must emit pure input without wet", dryInput, out, 0f)
            if (i < 100) {
                val expectedS = maxOf(0f, residualBeforeOff - alpha * (i + 1))
                assertEquals("linear off decrement frame $i", expectedS.toDouble(), rampDsp.rxRevMixSmoothed.toDouble(), 2e-5)
            }
        }
        // Re-open mid-decay: smoother resumes from current residual, not from 0.
        rampDsp.apply(base.copy(reverbOn = false))
        val dsp2 = reverbOnlyDsp(base)
        dsp2.apply(base.copy(reverbOn = true))
        repeat(50) { dsp2.process(0f, 0) }
        val residual = dsp2.rxRevMixSmoothed
        assertTrue(residual > 0f)
        dsp2.apply(base.copy(reverbOn = false))
        repeat(10) { dsp2.process(0.5f, 0) }
        val decayedResidual = dsp2.rxRevMixSmoothed
        assertTrue(decayedResidual < residual)
        dsp2.apply(base.copy(reverbOn = true))
        dsp2.process(0f, 0)
        val expectedReopen = decayedResidual + (1f - decayedResidual) * alpha
        assertEquals(expectedReopen.toDouble(), dsp2.rxRevMixSmoothed.toDouble(), 1e-7)

        // Long off decays smoother all the way to exact 0 and stays 0 (never negative).
        dsp2.apply(base.copy(reverbOn = false))
        repeat(2_000) { dsp2.process(0.5f, 0) }
        assertEquals(0f, dsp2.rxRevMixSmoothed, 0f)
    }
}

package com.ljyh.mei.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.ljyh.mei.playback.automix.AutoMixFilterKind
import com.ljyh.mei.playback.automix.AutoMixStyle8Filter
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.scheduler.AutomationPoint
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.LaneTrack
import dev.amautomix.automix.scheduler.ResolvedRamp
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The AutoMix send/delay chain: the pure DSP (dry passthrough, an echo after the delay time, the
 * feedback tail) and the per-progress sampling of a lane's AUX_DELAY tracks.
 */
class AutoMixEffectTest {
    private val sampleRate = 48_000

    @Test
    fun processorPublishesTheWriteCursorFromTheStreamOffset() {
        // Media3 hands the processor the content position of the stream in StreamMetadata
        // (positionOffsetUs); frames counted from there are the write cursor - what the device's
        // 1.6 s AudioTrack buffer holds ahead of the audible playhead. The controller samples the
        // style's filters/effects at this cursor so they land with the audible gain envelope.
        val state = AutoMixEffectState()
        val processor = AutoMixEffectProcessor(state)
        val format = AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_16BIT)
        assertEquals(format, processor.configure(format))
        processor.flush(
            AudioProcessor.StreamMetadata.Builder()
                .setPositionOffsetUs(1_263_000L)
                .build()
        )
        assertEquals(Long.MIN_VALUE, state.writtenContentMs())

        fun feed(frames: Int) {
            val buffer = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
            processor.queueInput(buffer)
            processor.getOutput().clear()
        }

        feed(4_800) // 100 ms at 48 kHz
        assertEquals(1_363L, state.writtenContentMs())
        feed(2_400) // 50 ms more
        assertEquals(1_413L, state.writtenContentMs())

        // A new stream restarts the cursor at its own offset (e.g. the transition's incoming start).
        processor.flush(
            AudioProcessor.StreamMetadata.Builder()
                .setPositionOffsetUs(8_940_000L)
                .build()
        )
        assertEquals(Long.MIN_VALUE, state.writtenContentMs())
        feed(4_800)
        assertEquals(9_040L, state.writtenContentMs())
    }

    @Test
    fun missingRemixParametersKeepTheDspGraphDefaults() {
        // DSPGraph.dspg (27.2.1) parameter defaults: DLdw 0 / DLdt 1 / DLfb 50 / DLlf 2500,
        // RXvw 1 / RXvt 1, RXfr 1 / RXfm 1 / RXff 0 / RXfd 0 / RXfc 0, RXgr 1 / RXgd 1,
        // RXpr 1 / RXpm 1, RVdw 0 / RVlf 1. A style that switches an effect on without automating
        // one of its parameters keeps that default. Style 19 (Dance - Any Key) turns the repeater
        // on without remixfx_repeater_mix, so the default of 1 (full loop mix) is what makes the
        // effect audible at all.
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                repeaterOn = LaneTrack(
                    "REMIX_FX", "remixfx_repeater_on",
                    listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)),
                ),
            ),
            incoming = AutoMixLaneEffect(),
        )
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.repeaterOn)
        assertEquals(1f, end.repeaterMix, 1e-4f) // RXpm
        assertEquals(1f, end.repeaterRate, 1e-4f) // RXpr
        assertEquals(1f, end.reverbWet, 1e-4f) // RXvw
        assertEquals(1f, end.reverbSeconds, 1e-3f) // RXvt
        assertEquals(1f, end.reverbDry, 1e-4f) // RXvd
        assertEquals(0f, end.reverbSend, 1e-4f) // RXvs
        assertEquals(0f, end.delayDryWet, 1e-4f) // DLdw
        assertEquals(1f, end.delaySeconds, 1e-4f) // DLdt
        assertEquals(0.5f, end.delayFeedback, 1e-4f) // DLfb 50/100
        assertEquals(2500f, end.delayLowPassHz, 1e-3f) // DLlf
        assertEquals(1f, end.flangerMix, 1e-4f) // RXfm
        assertEquals(1f, end.flangerRate, 1e-4f) // RXfr
        assertEquals(0f, end.flangerDepth, 1e-4f) // RXfd
        assertEquals(0f, end.flangerFeedback, 1e-4f) // RXff
        assertEquals(0f, end.flangerCenter, 1e-4f) // RXfc
        assertEquals(1f, end.gaterDepth, 1e-4f) // RXgd
        assertEquals(1f, end.gaterRateHz, 1e-4f) // RXgr
        assertEquals(0.5f, end.gaterPulseWidth, 1e-4f) // RXgw
        assertEquals(1f, end.auxReverbSeconds, 1e-3f) // RVlf
        assertEquals(0f, end.auxReverbDryWet, 1e-4f) // RVdw
        assertEquals(0.5f, end.auxReverbHighDecay, 1e-4f) // RVhf
        assertEquals(0.008f, end.auxReverbMinDelay, 1e-5f) // RVmi
        assertEquals(0.05f, end.auxReverbMaxDelay, 1e-5f) // RVma
        assertEquals(1f, end.auxReverbRandomize, 1e-4f) // RVrr raw (boolean threshold in DSP)
        assertEquals(0f, end.auxReverbGainDb, 1e-4f) // RVga default 0.0 dB (TahoeDsp27 L366)
    }

    @Test
    fun auxReverbSamplerReadsTheEngineRvParameters() {
        // AutomationEffectParameter table (27.2.1): fx_reverb_* -> RVdw/RVlf/RVhf/RVmi/RVma/RVrr/
        // RVga. Styles 11/13/14/33/44 automate the high decay, min/max delay and randomization
        // separately from the low decay; the old sampler ignored all four and forced RVhf = 0.5*RVlf.
        fun track(name: String, start: Float, end: Float) =
            LaneTrack("AUX_REVERB", name, listOf(AutomationPoint(0.0, start.toDouble()), AutomationPoint(10.0, end.toDouble())))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                auxReverbDryWet = track("fx_reverb_dry_wet", 0f, 100f),
                auxReverbSeconds = track("fx_reverb_low_frequency_decay_time", 0.001f, 5f),
                auxReverbHighDecaySeconds = track("fx_reverb_high_frequency_decay_time", 0.001f, 6f),
                auxReverbMinDelaySeconds = track("fx_reverb_min_delay_time", 0.008f, 0.01f),
                auxReverbMaxDelaySeconds = track("fx_reverb_max_delay_time", 0.106f, 0.03f),
                auxReverbRandomize = track("fx_reverb_randomize_reflections", 333f, 333f),
                auxReverbGainDb = track("fx_reverb_gain", 1f, 1f),
            ),
            incoming = AutoMixLaneEffect(),
        )

        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(1f, end.auxReverbDryWet, 1e-4f) // RVdw 100/100
        assertEquals(5f, end.auxReverbSeconds, 1e-3f) // RVlf
        assertEquals(6f, end.auxReverbHighDecay, 1e-3f) // RVhf (not 0.5 * RVlf)
        assertEquals(0.01f, end.auxReverbMinDelay, 1e-4f) // RVmi
        assertEquals(0.03f, end.auxReverbMaxDelay, 1e-4f) // RVma
        assertEquals(333f, end.auxReverbRandomize, 1e-3f) // RVrr raw; >= 0.5 -> randomize true, seed1
        assertEquals(1f, end.auxReverbGainDb, 1e-4f) // RVga

        // A minimum delay above the default maximum keeps maximumDelay > minimumDelay (AUReverb2).
        val extreme = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                auxReverbMinDelaySeconds = track("fx_reverb_min_delay_time", 0.9f, 0.9f),
            ),
            incoming = AutoMixLaneEffect(),
        )
        val guard = autoMixEffectAt(1f, extreme, extreme.outgoing)!!
        assertEquals(0.9f, guard.auxReverbMinDelay, 1e-3f)
        assertTrue("max delay " + guard.auxReverbMaxDelay, guard.auxReverbMaxDelay > guard.auxReverbMinDelay)
    }

    @Test
    fun dryOnlyIsTransparentWhileWetIsMuted() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixEffectSettings(wetGain = 0f))

        for (index in 0 until 64) {
            val input = (index + 1) / 64f
            assertEquals(input, dsp.process(input, 0), 1e-6f)
        }
    }

    @Test
    fun wetPathEchoesAfterTheDelayTime() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 1f,
                delaySeconds = 0.01f,
                delayFeedback = 0f,
                delayLowPassHz = 20_000f,
            )
        )
        val output = FloatArray(2_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        // 0.01 s at 48 kHz = 480 samples
        assertEquals(0f, output[0], 1e-6f)
        val firstEcho = output.indices.firstOrNull { kotlin.math.abs(output[it]) > 0.05f } ?: -1
        assertEquals("first echo index, output[480]=" + output[480], 480, firstEcho)
        assertTrue("echo amplitude " + output[firstEcho], output[firstEcho] > 0.5f)
        // the one-pole low-pass leaves a short decay tail on the echo,
        assertTrue(output[483] < 0.01f)
    }

    @Test
    fun feedbackRepeatsTheEcho() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 1f,
                delaySeconds = 0.01f,
                delayFeedback = 0.5f,
                delayLowPassHz = 20_000f,
            )
        )
        val output = FloatArray(2_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        assertTrue(output[480] > 0.5f)
        assertTrue(output[960] > 0.25f)
        assertTrue(output[960] < output[480])
    }

    @Test
    fun effectAtScalesTheStylePercentages() {
        val dry = LaneTrack("RECEIVE_MIXER", "fx_mixer_dry", listOf(AutomationPoint(0.0, 1.0), AutomationPoint(10.0, 0.0)))
        val wet = LaneTrack("RECEIVE_MIXER", "fx_mixer_wet", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val send = LaneTrack("SEND_MIXER", "send_mixer_gain", listOf(AutomationPoint(0.0, 0.5), AutomationPoint(10.0, 0.0)))
        val dryWet = LaneTrack("AUX_DELAY", "fx_delay_dry_wet", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 100.0)))
        val feedback = LaneTrack("AUX_DELAY", "fx_delay_feedback", listOf(AutomationPoint(0.0, 35.0), AutomationPoint(10.0, 35.0)))
        val delayTime = LaneTrack("AUX_DELAY", "fx_delay_delay_time", listOf(AutomationPoint(0.0, 0.25), AutomationPoint(10.0, 0.25)))
        val lowPass = LaneTrack("AUX_DELAY", "fx_delay_lp_cutoff_frequency", listOf(AutomationPoint(0.0, 3_000.0), AutomationPoint(10.0, 3_000.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                dryGain = dry,
                wetGain = wet,
                sendGain = send,
                delayDryWet = dryWet,
                delayTime = delayTime,
                delayFeedback = feedback,
                delayLowPassHz = lowPass,
            ),
            incoming = AutoMixLaneEffect(),
        )

        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertEquals(1f, start.dryGain, 1e-4f)
        assertEquals(0f, start.wetGain, 1e-4f)
        assertEquals(0.5f, start.sendGain, 1e-4f)
        assertEquals(0f, start.delayDryWet, 1e-4f)
        assertEquals(0.35f, start.delayFeedback, 1e-4f)
        assertEquals(0.25f, start.delaySeconds, 1e-4f)
        assertEquals(3_000f, start.delayLowPassHz, 1e-2f)

        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(0f, end.dryGain, 1e-4f)
        assertEquals(1f, end.wetGain, 1e-4f)
        assertEquals(0f, end.sendGain, 1e-4f)
        assertEquals(1f, end.delayDryWet, 1e-4f)

        assertNull(autoMixEffectAt(0.5f, effects, effects.incoming))
    }

    @Test
    fun reverbAddsATailThatDecays() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                dryGain = 1f,
                wetGain = 0f,
                reverbOn = true,
                reverbSend = 1f,
                reverbDry = 0f,
                reverbWet = 1f,
                reverbSeconds = 2f,
            )
        )
        val output = FloatArray(24_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        fun energy(from: Int, to: Int): Double {
            var sum = 0.0
            for (index in from until to) sum += output[index] * output[index].toDouble()
            return sum
        }

        // AUReverb2's shortest ring is 389 frames at 48 kHz (0.008 s catalogue minimum delay), so
        // nothing comes out before that (the old Schroeder reverb started at ~1.2k samples).
        assertTrue(energy(0, 300) < 1e-6)
        val early = energy(1_000, 6_000)
        assertTrue("early tail energy " + early, early > 1e-4)
        val late = energy(18_000, 23_000)
        assertTrue("late " + late + " vs early " + early, late > 0.0)
        assertTrue("late " + late + " vs early " + early, late < early)
    }

    @Test
    fun reverbSendScalesTheReverbInput() {
        // remixfx_reverb_send fades the tail in: the reverb input is scaled by it (TahoeDsp27
        // L487-490), so a send of 0.25 yields a quarter of the full-send tail sample by sample.
        fun tail(send: Float): FloatArray {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(
                AutoMixEffectSettings(
                    dryGain = 1f,
                    wetGain = 0f,
                    reverbOn = true,
                    reverbSend = send,
                    reverbDry = 0f,
                    reverbWet = 1f,
                    reverbSeconds = 2f,
                )
            )
            return FloatArray(12_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }
        }

        val full = tail(1f)
        val quarter = tail(0.25f)
        var energy = 0.0
        for (index in 400 until full.size) {
            assertEquals("frame " + index, full[index] * 0.25f, quarter[index], 1e-5f)
            energy += full[index] * full[index].toDouble()
        }
        assertTrue("full-send reverb tail must not be silent", energy > 1e-4)
    }

    @Test
    fun reverbSamplerReadsTheRemixReverbTracks() {
        val on = LaneTrack("REMIX_FX", "remixfx_reverb_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val send = LaneTrack("REMIX_FX", "remixfx_reverb_send", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 0.56)))
        val wet = LaneTrack("REMIX_FX", "remixfx_reverb_wet", listOf(AutomationPoint(0.0, 0.7), AutomationPoint(10.0, 0.7)))
        val time = LaneTrack("REMIX_FX", "remixfx_reverb_time", listOf(AutomationPoint(0.0, 6.0), AutomationPoint(10.0, 6.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                reverbOn = on,
                reverbSend = send,
                reverbWet = wet,
                reverbTime = time,
            ),
            incoming = AutoMixLaneEffect(),
        )

        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertFalse(start.reverbOn)
        assertEquals(0f, start.reverbSend, 1e-4f)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.reverbOn)
        assertEquals(0.56f, end.reverbSend, 1e-3f)
        assertEquals(0.7f, end.reverbWet, 1e-3f)
        assertEquals(6f, end.reverbSeconds, 1e-3f)
        // a track the style does not mention keeps the DSPGraph default (dry = 1)
        assertEquals(1f, end.reverbDry, 1e-3f)
    }

    @Test
    fun flangerMixesTheModulatedCopyWhenSwitchedOn() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                flangerOn = true,
                flangerRate = 2f,
                flangerDepth = 0.5f,
                flangerCenter = 0.5f,
                flangerFeedback = 0f,
                flangerMix = 1f,
            )
        )
        var changed = 0
        for (index in 0 until 4_000) {
            val input = kotlin.math.sin(2.0 * Math.PI * 440.0 * index / sampleRate).toFloat()
            val output = dsp.process(input, 0)
            if (kotlin.math.abs(output - input) > 1e-3f) changed++
        }
        // the flanged copy is delayed/modulated, so a steady tone comes out different
        assertTrue("changed samples " + changed, changed > 1_000)
    }

    @Test
    fun flangerFollowsTheSwitchAndMixTracks() {
        val on = LaneTrack("REMIX_FX", "remixfx_flanger_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val mix = LaneTrack("REMIX_FX", "remixfx_flanger_mix", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 0.45)))
        val rate = LaneTrack("REMIX_FX", "remixfx_flanger_rate", listOf(AutomationPoint(0.0, 2.0), AutomationPoint(10.0, 2.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                flangerOn = on,
                flangerRate = rate,
                flangerMix = mix,
            ),
            incoming = AutoMixLaneEffect(),
        )

        assertFalse(autoMixEffectAt(0f, effects, effects.outgoing)!!.flangerOn)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.flangerOn)
        assertEquals(0.45f, end.flangerMix, 1e-3f)
        assertEquals(2f, end.flangerRate, 1e-3f)
        // DSPGraph default for the flanger centre (RXfc) is 0.0, not the old hand-written 0.5.
        assertEquals(0f, end.flangerCenter, 1e-3f)
    }

    @Test
    fun gaterChopsTheSignalByItsDepth() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixEffectSettings(gaterOn = true, gaterRateHz = 5f, gaterDepth = 1f))

        var minimum = Float.MAX_VALUE
        var maximum = -Float.MAX_VALUE
        for (index in 0 until sampleRate) {
            val output = dsp.process(1f, 0)
            minimum = minOf(minimum, output)
            maximum = maxOf(maximum, output)
        }
        assertEquals("max gate level", 1f, maximum, 0.05f)
        assertTrue("min gate level " + minimum, minimum < 0.2f)
    }

    @Test
    fun repeaterLoopsTheCapturedBeat() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        // remixfx_repeater_rate is an index into REPEATER_BEATS (8,4,2,1,0.5,...): rate 3 loops
        // one beat = 0.5 s = 24 000 samples at 120 bpm (the native table, TahoeDsp27.updateRepeater).
        dsp.apply(
            AutoMixEffectSettings(
                repeaterOn = true,
                repeaterRate = 3f,
                repeaterMix = 1f,
                beatsPerMinute = 120f,
            )
        )
        val output = FloatArray(26_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        assertEquals(1f, output[0], 1e-4f)
        assertEquals(0f, output[100], 1e-4f)
        // the captured beat comes back one loop later instead of the silence
        assertEquals(1f, output[24_000], 1e-4f)
        assertEquals(0f, output[24_001], 1e-4f)
    }

    @Test
    fun repeaterMixBlendsTheLoopWithTheLiveSignal() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                repeaterOn = true,
                repeaterRate = 4f,
                repeaterMix = 0.5f,
                beatsPerMinute = 120f,
            )
        )
        // rate 4 -> 0.5 beats = 12 000 samples; the dry/wet pair is equal-power:
        // dry = cos(mix*pi/2), wet = sin(mix*pi/2), smoothed with 8.7 ms time constant (TahoeDsp27 beta44)
        val output = FloatArray(13_500) { index ->
            val input = if (index == 0) 1f else 0.4f
            dsp.process(input, 0)
        }
        val dry = kotlin.math.cos(kotlin.math.PI / 4.0).toFloat()
        val wet = kotlin.math.sin(kotlin.math.PI / 4.0).toFloat()
        // loop position 0 holds the captured 1.0, the rest 0.4; the smoothing has settled by then
        assertEquals(0.4f * dry + 1f * wet, output[12_000], 5e-3f)
        assertEquals(0.4f * dry + 0.4f * wet, output[12_100], 5e-3f)
    }

    @Test
    fun repeaterLoopLengthComesFromTheBeatTable() {
        fun sampleAt(rate: Float, index: Int): Float {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(
                AutoMixEffectSettings(
                    repeaterOn = true,
                    repeaterRate = rate,
                    repeaterMix = 1f,
                    beatsPerMinute = 120f,
                )
            )
            var value = 0f
            for (frame in 0..index) value = dsp.process(if (frame == 0) 1f else 0f, 0)
            return value
        }
        // 120 bpm: 1 beat = 24 000 frames. rate 5 -> 0.25 beats = 6 000, rate 4 -> 0.5 beats = 12 000
        assertEquals(1f, sampleAt(5f, 6_000), 1e-4f)
        assertEquals(0f, sampleAt(4f, 6_000), 1e-4f)
        assertEquals(1f, sampleAt(4f, 12_000), 1e-4f)
    }

    @Test
    fun gaterRateIsABeatSyncedLfoIndex() {
        fun minimum(rate: Float, frames: Int): Float {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(
                AutoMixEffectSettings(
                    gaterOn = true,
                    gaterRateHz = rate,
                    gaterDepth = 1f,
                    gaterPulseWidth = 0.5f,
                    beatsPerMinute = 120f,
                )
            )
            var min = Float.MAX_VALUE
            for (frame in 0 until frames) min = minOf(min, dsp.process(1f, 0))
            return min
        }
        // index 7 -> LFO_BEATS[7] = 1 beat = 0.5 s at 120 bpm: one full gate cycle in 24 000 frames
        assertTrue("index 7 closes", minimum(7f, 24_000) < 0.05f)
        // index 0 -> 64 beats = 32 s: the sine only reaches ~0.1 in 24 000 frames, so the gate
        // (pw 0.5 -> lower -0.1, upper 0.1) stays open above 0.5
        assertTrue("index 0 stays open", minimum(0f, 24_000) > 0.45f)
    }

    @Test
    fun gaterAndRepeaterSamplerReadsTheirTracks() {
        val gaterOn = LaneTrack("REMIX_FX", "remixfx_gater_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val gaterRate = LaneTrack("REMIX_FX", "remixfx_gater_rate", listOf(AutomationPoint(0.0, 7.0), AutomationPoint(10.0, 7.0)))
        val gaterDepth = LaneTrack("REMIX_FX", "remixfx_gater_depth", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val repeaterOn = LaneTrack("REMIX_FX", "remixfx_repeater_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val repeaterRate = LaneTrack("REMIX_FX", "remixfx_repeater_rate", listOf(AutomationPoint(0.0, 2.0), AutomationPoint(10.0, 2.0)))
        val repeaterMix = LaneTrack("REMIX_FX", "remixfx_repeater_mix", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(
                gaterOn = gaterOn,
                gaterRate = gaterRate,
                gaterDepth = gaterDepth,
                repeaterOn = repeaterOn,
                repeaterRate = repeaterRate,
                repeaterMix = repeaterMix,
            ),
            incoming = AutoMixLaneEffect(),
        )
        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertFalse(start.gaterOn)
        assertFalse(start.repeaterOn)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertTrue(end.gaterOn)
        assertEquals(7f, end.gaterRateHz, 1e-3f)
        assertEquals(1f, end.gaterDepth, 1e-3f)
        assertTrue(end.repeaterOn)
        assertEquals(2f, end.repeaterRate, 1e-3f)
        assertEquals(1f, end.repeaterMix, 1e-3f)
        assertEquals(120f, end.beatsPerMinute, 1e-3f)
    }

    @Test
    fun auxReverbTailsInTheWetBranch() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 0f,
                auxReverbDryWet = 1f,
                auxReverbSeconds = 2f,
            )
        )
        val output = FloatArray(20_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        // TahoeDsp27 beta44 wet-only AUX branch: AUReverb2 output (wetPercent 100 -> wet only,
        // which is 0 on the first frame) -> LP2 22 kHz (HP2 10 Hz default bypassed per G8) ->
        // wetGain; the main dry path is not added here. Tail after shortest ring (389 at 48 kHz).
        assertEquals(0f, output[0], 1e-4f)
        var energy = 0.0
        for (index in 1_200 until 6_000) energy += output[index] * output[index].toDouble()
        assertTrue("aux reverb wet energy " + energy, energy > 1e-4)
    }

    @Test
    fun auxReverbDryWetZeroBypassesDefaultHp2AndAppliesLp2WetBranch() {
        // TahoeDsp27 beta44 G8 (L613-620): default fx_hp_cutoff_frequency = 10 Hz fails the strict
        // hp2Fc > 10 rule so HP2 is bypassed; LP2 22 kHz runs because 22000 < sr*0.4995. At
        // fx_reverb_dry_wet = 0 AUReverb2 is a passthrough (out = send), so the wet output is
        // exactly the LP2-filtered send/delay signal and DC is preserved (not HP2-attenuated).
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                wetBranchEnabled = true,
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 0f,
                auxReverbDryWet = 0f,
                auxReverbSeconds = 2f,
            )
        )
        val output = FloatArray(20_000) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }

        val lp = AutoMixStyle8Filter.Section(
            AutoMixStyle8Filter.coefficients(
                AutoMixFilterKind.LOWPASS, 22000f, 0f, sampleRate.toDouble(),
            ),
        )
        val frame = FloatArray(1)
        for (index in output.indices) {
            frame[0] = if (index == 0) 1f else 0f
            lp.processInPlace(frame, 1)
            assertEquals("LP2-only wet branch frame " + index, frame[0], output[index], 1e-6f)
        }
        // DC passes without 10 Hz HP2 attenuation: after 100 ms of constant 1.0 it stays ~1.0.
        var dcOut = 0f
        repeat(4_800) {
            dcOut = dsp.process(1f, 0)
        }
        assertEquals("AUX default wet branch preserves DC (HP2 bypassed)", 1.0f, dcOut, 1e-3f)
    }

    @Test
    fun auxReverbSamplerScalesTheDryWetPercentage() {
        val dryWet = LaneTrack("AUX_REVERB", "fx_reverb_dry_wet", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 100.0)))
        val seconds = LaneTrack("AUX_REVERB", "fx_reverb_low_frequency_decay_time", listOf(AutomationPoint(0.0, 1.5), AutomationPoint(10.0, 4.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(auxReverbDryWet = dryWet, auxReverbSeconds = seconds),
            incoming = AutoMixLaneEffect(),
        )

        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertEquals(0f, start.auxReverbDryWet, 1e-4f)
        assertEquals(1.5f, start.auxReverbSeconds, 1e-3f)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(1f, end.auxReverbDryWet, 1e-4f)
        assertEquals(4f, end.auxReverbSeconds, 1e-3f)
    }

    @Test
    fun inputGainMutesTheInputButLeavesTheDelayTail() {
        fun outputWith(gainAt: (Int) -> Float): FloatArray {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            val base = AutoMixEffectSettings(
                dryGain = 0f, wetGain = 1f, sendGain = 1f, delayDryWet = 1f,
                delaySeconds = 0.01f, delayFeedback = 0.5f, delayLowPassHz = 20_000f,
            )
            dsp.apply(base.copy(inputGain = gainAt(0)))
            return FloatArray(1_500) { index ->
                if (index > 0 && gainAt(index) != gainAt(index - 1)) {
                    dsp.apply(base.copy(inputGain = gainAt(index)))
                }
                dsp.process(if (index == 0) 1f else 0f, 0)
            }
        }
        // Style 16 drops player_gain to 0 after a quarter of the transition: the input is muted
        // but the delay was already fed, so its echo still comes out (out_gain is the deck master).
        val dropped = outputWith { if (it < 100) 1f else 0f }
        assertTrue("echo after the input gain dropped: " + dropped[480], dropped[480] > 0.5f)
        assertTrue("second echo: " + dropped[960], dropped[960] > 0.2f)
        // muted from the start: nothing enters the delay at all
        val muted = outputWith { 0f }
        assertTrue("muted input: " + muted[480], kotlin.math.abs(muted[480]) < 1e-6f)
    }

    @Test
    fun lfoPhaseSyncRestartsTheGaterAndFlangerPhase() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        val settings = AutoMixEffectSettings(
            gaterOn = true, gaterRateHz = 7f, gaterDepth = 1f, gaterPulseWidth = 0.5f,
            beatsPerMinute = 120f, lfoPhaseSync = false,
        )
        dsp.apply(settings)
        // run into the closed part of the gate (sin(phase) < -0.1 -> gain 0)
        var closedAt = -1
        for (index in 0 until 24_000) {
            if (dsp.process(1f, 0) < 0.01f) { closedAt = index; break }
        }
        assertTrue("gater closed at " + closedAt, closedAt > 100)
        // the sync flag rises: both LFO phases restart at 0 -> sin(0) = 0 -> open = 0.5 -> gain 0.5
        dsp.apply(settings.copy(lfoPhaseSync = true))
        assertEquals(0.5f, dsp.process(1f, 0), 0.02f)
        // the reset happens on the edge only: the gate keeps advancing and closes again
        var closedAfterSync = -1
        for (index in 0 until 24_000) {
            if (dsp.process(1f, 0) < 0.01f) { closedAfterSync = index; break }
        }
        assertTrue("gate closes again after the sync: " + closedAfterSync, closedAfterSync > 100)
    }

    @Test
    fun inputGainAndLfoPhaseSyncAreSampledFromTheLane() {
        val player = LaneTrack("INPUT_GAIN", "player_gain", listOf(AutomationPoint(0.0, 1.0), AutomationPoint(10.0, 0.0)))
        val sync = LaneTrack("REMIX_FX", "remixfx_lfo_phase_sync", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(playerGain = player, lfoPhaseSync = sync),
            incoming = AutoMixLaneEffect(),
        )
        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertEquals(1f, start.inputGain, 1e-4f)
        assertFalse(start.lfoPhaseSync)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(0f, end.inputGain, 1e-4f)
        assertTrue(end.lfoPhaseSync)
        // default settings keep a unity input gain and no sync
        assertEquals(1f, AutoMixEffectSettings().inputGain, 0f)
        assertFalse(AutoMixEffectSettings().lfoPhaseSync)
    }

    @Test
    fun gaterNoiseLayerFollowsTheTahoeFormula() {
        fun nextNoise(seed: Int): Pair<Int, Float> {
            var x = seed
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            return x to (x shr 8) * (1.0f / 8388608.0f)
        }
        val (_, first) = nextNoise(0x13579BDF)
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                gaterOn = true, gaterRateHz = 7f, gaterDepth = 1f, gaterPulseWidth = 0.5f,
                gaterNoiseLevel = 1f, gaterNoiseCutoff = 1f, beatsPerMinute = 120f,
            )
        )
        // noiseGain = 10^(3*(1*1-1)) = 1; at phase 0 the gate is half open (gain 0.5) and the
        // low-pass with cutoff 1 passes the first xorshift sample unchanged.
        val output = FloatArray(64) { dsp.process(0f, 0) }
        assertEquals(0.5f * first, output[0], 1e-5f)
        for (value in output) assertTrue("noise runaway " + value, kotlin.math.abs(value) < 2f)

        // noiseLevel 0 -> no noise layer at all, a silent input stays silent
        val quiet = AutoMixEffectDsp()
        quiet.configure(sampleRate, 1)
        quiet.apply(
            AutoMixEffectSettings(
                gaterOn = true, gaterRateHz = 7f, gaterDepth = 1f, gaterNoiseLevel = 0f,
                gaterNoiseCutoff = 0f, beatsPerMinute = 120f,
            )
        )
        assertTrue(kotlin.math.abs(quiet.process(0f, 0)) < 1e-6f)
    }

    @Test
    fun gaterNoiseParametersAreSampledFromTheLane() {
        val level = LaneTrack("REMIX_FX", "remixfx_gater_noise_level", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val cutoff = LaneTrack("REMIX_FX", "remixfx_gater_noise_cutoff", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 0.5)))
        val effects = AutoMixStyleEffects(
            durationSeconds = 10.0,
            outgoing = AutoMixLaneEffect(gaterNoiseLevel = level, gaterNoiseCutoff = cutoff),
            incoming = AutoMixLaneEffect(),
        )
        val start = autoMixEffectAt(0f, effects, effects.outgoing)!!
        assertEquals(0f, start.gaterNoiseLevel, 1e-4f)
        assertEquals(0f, start.gaterNoiseCutoff, 1e-4f)
        val end = autoMixEffectAt(1f, effects, effects.outgoing)!!
        assertEquals(1f, end.gaterNoiseLevel, 1e-4f)
        assertEquals(0.5f, end.gaterNoiseCutoff, 1e-4f)
        // a lane that never mentions them uses the native eval fallback 0.5 for both
        val fallback = AutoMixLaneEffect(gaterOn = level)
        val sampled = autoMixEffectAt(0.5f, AutoMixStyleEffects(10.0, fallback, AutoMixLaneEffect()), fallback)!!
        assertEquals(0.5f, sampled.gaterNoiseLevel, 1e-4f)
        assertEquals(0.5f, sampled.gaterNoiseCutoff, 1e-4f)
    }

    // --- task-38: the lane filters now sit at their native nodes inside AutoMixEffectDsp ---

    @Test
    fun remixFiltersRunAfterTheRepeater() {
        // TahoeDsp27.processSubBlock L395-435: repeater captures/plays back ahead of Filter A/B.
        // With G2's 10 ms crossfade, the direct path applies (repeater -> crossfaded Filter A).
        // Pre-repeater filtering instead bakes the filter into the captured loop so the loop
        // start replays ~1.0 of looped dry-ish sample rather than the freshly filtered b0.
        val effectSettings = AutoMixEffectSettings(
            repeaterOn = true,
            repeaterRate = 4f, // REPEATER_BEATS[4] = 0.5 beat = 12 000 frames at 120 bpm
            repeaterMix = 1f,
            beatsPerMinute = 120f,
        )
        val filterSettings = AutoMixFilterSettings(remixFilterAHz = 1_000f, remixFilterAType = 0)
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(effectSettings)
        dsp.applyFilters(filterSettings)

        val repeaterOnly = AutoMixEffectDsp()
        repeaterOnly.configure(sampleRate, 1)
        repeaterOnly.apply(effectSettings)
        val postFilterRef = AutoMixFilterDsp()
        postFilterRef.configure(sampleRate, 1)
        postFilterRef.apply(filterSettings)

        val preFilterRef = AutoMixFilterDsp()
        preFilterRef.configure(sampleRate, 1)
        preFilterRef.apply(filterSettings)
        val wrongOrderRepeater = AutoMixEffectDsp()
        wrongOrderRepeater.configure(sampleRate, 1)
        wrongOrderRepeater.apply(effectSettings)

        val loopFrames = 12_000
        var loopActual = 0f
        var loopWrongOrder = 0f
        for (index in 0 until loopFrames + 200) {
            val input = if (index == 0) 1f else 0f
            val expected = postFilterRef.processRemix(repeaterOnly.process(input, 0), 0)
            val actual = dsp.process(input, 0)
            assertEquals("repeater -> crossfaded Filter A frame $index", expected, actual, 1e-5f)
            val wrongOrder = wrongOrderRepeater.process(preFilterRef.processRemix(input, 0), 0)
            if (index == 0) {
                // First sample is still ~dry because the 10 ms mix starts at fxFadeAlpha.
                assertTrue("first sample crossfades rather than instant full LP: $actual", actual > 0.99f)
            }
            if (index == loopFrames) {
                loopActual = actual
                loopWrongOrder = wrongOrder
            }
        }
        assertTrue(
            "post-repeater filter gives filtered b0-scale replay ($loopActual) unlike pre-repeater ($loopWrongOrder)",
            kotlin.math.abs(loopActual - loopWrongOrder) > 0.5f,
        )
    }

    @Test
    fun remixFiltersRunBeforeTheGater() {
        // AURemixFX: Filter A/B run ahead of the gater (TahoeDsp27 L428-451). The reference feeds
        // the filtered impulse into a gater-only DSP; a filter placed after the gater would not
        // match (the gate is time-varying, so the two orders do not commute).
        val gaterSettings = AutoMixEffectSettings(
            gaterOn = true,
            gaterRateHz = 15f, // REMIX_LFO_BEATS[15] = 0.0625 beat -> 1 500 frames at 120 bpm
            gaterDepth = 1f,
            gaterPulseWidth = 0.5f,
            beatsPerMinute = 120f,
        )
        val combined = AutoMixEffectDsp()
        combined.configure(sampleRate, 1)
        combined.apply(gaterSettings)
        combined.applyFilters(AutoMixFilterSettings(remixFilterAHz = 1_000f, remixFilterAType = 0))
        val gaterOnly = AutoMixEffectDsp()
        gaterOnly.configure(sampleRate, 1)
        gaterOnly.apply(gaterSettings)
        val filterRef = AutoMixFilterDsp()
        filterRef.configure(sampleRate, 1)
        filterRef.apply(AutoMixFilterSettings(remixFilterAHz = 1_000f, remixFilterAType = 0))
        for (index in 0 until 2_000) {
            val input = if (index == 0) 1f else 0f
            val filtered = filterRef.processRemix(input, 0)
            assertEquals("frame $index", gaterOnly.process(filtered, 0), combined.process(input, 0), 1e-5f)
        }
    }

    @Test
    fun mainFiltersRunAfterTheRemixSection() {
        // The main AUHP1/AULP1 sit after the whole AURemixFX section (TahoeDsp27 L494-510), so the
        // main low-pass filters the gated signal, not the gater's input.
        val gaterSettings = AutoMixEffectSettings(
            gaterOn = true,
            gaterRateHz = 15f,
            gaterDepth = 1f,
            gaterPulseWidth = 0.5f,
            beatsPerMinute = 120f,
        )
        val combined = AutoMixEffectDsp()
        combined.configure(sampleRate, 1)
        combined.apply(gaterSettings)
        combined.applyFilters(AutoMixFilterSettings(lowPassHz = 1_000f))
        val gaterOnly = AutoMixEffectDsp()
        gaterOnly.configure(sampleRate, 1)
        gaterOnly.apply(gaterSettings)
        val coefficients = AutoMixBiquadCoefficients.lowPass(1_000.0, 0.0, sampleRate)
        val filter = AutoMixBiquadState()
        for (index in 0 until 2_000) {
            val input = if (index == 0) 1f else 0f
            val gated = gaterOnly.process(input, 0)
            assertEquals("frame $index", filter.process(gated, coefficients), combined.process(input, 0), 1e-5f)
        }
    }

    @Test
    fun effectProcessorAppliesTheFilterStateAtTheRemixNodes() {
        // The processor takes the same AutoMixFilterState the controller writes and drives the
        // filter pair from inside the effect chain (MusicService no longer inserts
        // AutoMixFilterProcessor). Repeater + remix LP verifies the state is picked up and that the
        // loop is filtered once, after the repeater.
        val effectState = AutoMixEffectState()
        val filterState = AutoMixFilterState()
        effectState.apply(
            AutoMixEffectSettings(
                repeaterOn = true,
                repeaterRate = 4f,
                repeaterMix = 1f,
                beatsPerMinute = 120f,
            )
        )
        filterState.apply(AutoMixFilterSettings(remixFilterAHz = 1_000f, remixFilterAType = 0))
        val processor = AutoMixEffectProcessor(effectState, filterState)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
        val frames = 12_200
        val input = ByteBuffer.allocateDirect(frames * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        input.putFloat(1f)
        for (index in 1 until frames) input.putFloat(0f)
        input.flip()
        processor.queueInput(input)
        val output = processor.getOutput().order(ByteOrder.nativeOrder())
        val actual = FloatArray(frames) { output.float }
        val repeaterOnly = AutoMixEffectDsp()
        repeaterOnly.configure(sampleRate, 1)
        repeaterOnly.apply(
            AutoMixEffectSettings(
                repeaterOn = true,
                repeaterRate = 4f,
                repeaterMix = 1f,
                beatsPerMinute = 120f,
            ),
        )
        val filterRef = AutoMixFilterDsp()
        filterRef.configure(sampleRate, 1)
        filterRef.apply(AutoMixFilterSettings(remixFilterAHz = 1_000f, remixFilterAType = 0))
        for (index in 0 until frames) {
            val expected = filterRef.processRemix(repeaterOnly.process(if (index == 0) 1f else 0f, 0), 0)
            assertEquals("effect chain node sample $index", expected, actual[index], 1e-5f)
        }
        processor.reset()
    }

    // --- task-40: remix TapeDelay and AUFilter peak EQ (unreachable in the 27.2.1 style catalog) ---

    @Test
    fun tapeDelayAndPeakEqAreSampledFromTheLane() {
        val delayOn = LaneTrack("REMIX_FX", "remixfx_delay_on", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val delayRate = LaneTrack("REMIX_FX", "remixfx_delay_rate", listOf(AutomationPoint(0.0, 10.0), AutomationPoint(10.0, 23.0)))
        val delayFeedback = LaneTrack("REMIX_FX", "remixfx_delay_feedback", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 1.0)))
        val delayLevel = LaneTrack("REMIX_FX", "remixfx_delay_level", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 0.8)))
        val peakHz = LaneTrack("FILTER", "Fcf1", listOf(AutomationPoint(0.0, 2_500.0), AutomationPoint(10.0, 1_000.0)))
        val peakGain = LaneTrack("FILTER", "Fcg1", listOf(AutomationPoint(0.0, 0.0), AutomationPoint(10.0, 6.0)))
        val peakBandwidth = LaneTrack("FILTER", "Fbw1", listOf(AutomationPoint(0.0, 2.0), AutomationPoint(10.0, 1.0)))
        val lane = AutoMixLaneEffect(
            tapeDelayOn = delayOn,
            tapeDelayRate = delayRate,
            tapeDelayFeedback = delayFeedback,
            tapeDelayLevel = delayLevel,
            peakEqHz = peakHz,
            peakEqGainDb = peakGain,
            peakEqBandwidthOctaves = peakBandwidth,
        )
        val effects = AutoMixStyleEffects(10.0, lane, AutoMixLaneEffect())

        val start = autoMixEffectAt(0f, effects, lane)!!
        assertFalse(start.tapeDelayOn)
        assertEquals(10f, start.tapeDelayRate, 1e-3f)
        assertEquals(0f, start.tapeDelayFeedback, 1e-4f)
        assertEquals(0f, start.tapeDelayLevel, 1e-4f)
        assertEquals(2_500f, start.peakEqHz, 1e-2f)
        assertEquals(0f, start.peakEqGainDb, 1e-4f)
        assertEquals(2f, start.peakEqBandwidthOctaves, 1e-4f)

        val end = autoMixEffectAt(1f, effects, lane)!!
        assertTrue(end.tapeDelayOn)
        assertEquals(23f, end.tapeDelayRate, 1e-3f)
        // TahoeDsp27 L324 clamps remixfx_delay_feedback to 0.90 (a style value above it saturates).
        assertEquals(0.90f, end.tapeDelayFeedback, 1e-4f)
        assertEquals(0.8f, end.tapeDelayLevel, 1e-4f)
        assertEquals(1_000f, end.peakEqHz, 1e-2f)
        assertEquals(6f, end.peakEqGainDb, 1e-4f)
        assertEquals(1f, end.peakEqBandwidthOctaves, 1e-4f)

        // DSPGraph defaults: delay off at rate index 10, 0 feedback/level; peak EQ 2500 Hz / 0 dB / 2 oct
        val defaults = AutoMixEffectSettings()
        assertFalse(defaults.tapeDelayOn)
        assertEquals(10f, defaults.tapeDelayRate, 0f)
        assertEquals(0f, defaults.tapeDelayFeedback, 0f)
        assertEquals(0f, defaults.tapeDelayLevel, 0f)
        assertEquals(2_500f, defaults.peakEqHz, 0f)
        assertEquals(0f, defaults.peakEqGainDb, 0f)
        assertEquals(2f, defaults.peakEqBandwidthOctaves, 0f)
    }

    @Test
    fun tapeDelayReplaysAtTheDivisorTime() {
        // remixfx_delay_rate 10 -> TAPE_DELAY_DIVISORS[10] = 32/3 -> 4/(32/3) = 3/8 beat;
        // 120 bpm -> 0.1875 s = 9000 frames at 48 kHz. Level 1 makes the wet tap sqrt(2) * the
        // delayed sample (TahoeDsp27 L482) and feedback 0 keeps it a single echo.
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(AutoMixEffectSettings(tapeDelayOn = true, tapeDelayLevel = 1f, beatsPerMinute = 120f))
        val delayFrames = 9_000
        val output = FloatArray(delayFrames + 100) { index -> dsp.process(if (index == 0) 1f else 0f, 0) }
        assertEquals("dry impulse", 1f, output[0], 1e-6f)
        assertEquals("nothing before the tap", 0f, output[delayFrames - 1], 1e-6f)
        assertEquals("wet tap one delay later", 1.4142135f, output[delayFrames], 1e-4f)
    }

    @Test
    fun tapeDelayFeedbackIsDampedAtEightKilohertz() {
        // TahoeDsp27 L476-479: the feedback path is one-pole LP at min(8 kHz, 0.45 sr). The spec's
        // Core27Check.verifyRemixFilterType2AndTapeDelayDamping compares 400 Hz and 14 kHz tail
        // energies at rate 9 (0.5 beat = 12000 frames at 120 bpm), feedback 0.7, level 0.5 and
        // requires low > 1.8 * high.
        fun tailEnergy(freq: Double): Double {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(
                AutoMixEffectSettings(
                    tapeDelayOn = true,
                    tapeDelayRate = 9f,
                    tapeDelayFeedback = 0.7f,
                    tapeDelayLevel = 0.5f,
                    beatsPerMinute = 120f,
                )
            )
            val frames = sampleRate
            var energy = 0.0
            for (index in 0 until frames) {
                val input = if (index < sampleRate / 4) {
                    (0.25 * sin(2.0 * PI * freq * index / sampleRate)).toFloat()
                } else {
                    0f
                }
                val output = dsp.process(input, 0)
                if (index >= sampleRate / 2) energy += output * output.toDouble()
            }
            return energy
        }
        val low = tailEnergy(400.0)
        val high = tailEnergy(14_000.0)
        assertTrue("8 kHz damping: low=" + low + " high=" + high, low > high * 1.8)
    }

    @Test
    fun tapeDelayRunsAfterTheFlanger() {
        // The tape delay is inside AURemixFX after the flanger (TahoeDsp27 L453-485), so it must
        // receive the flanged signal: delay(flanger(x)), not flanger(delay(x)).
        val flangerSettings = AutoMixEffectSettings(
            flangerOn = true,
            flangerRate = 2f,
            flangerDepth = 0.5f,
            flangerCenter = 0.5f,
            flangerFeedback = 0.3f,
            flangerMix = 0.6f,
        )
        val delaySettings = AutoMixEffectSettings(
            tapeDelayOn = true,
            tapeDelayLevel = 1f,
            tapeDelayFeedback = 0.5f,
            beatsPerMinute = 120f,
        )
        val combined = AutoMixEffectDsp()
        combined.configure(sampleRate, 1)
        combined.apply(
            flangerSettings.copy(
                tapeDelayOn = true,
                tapeDelayLevel = 1f,
                tapeDelayFeedback = 0.5f,
                beatsPerMinute = 120f,
            )
        )
        val flangerOnly = AutoMixEffectDsp()
        flangerOnly.configure(sampleRate, 1)
        flangerOnly.apply(flangerSettings)
        val delayOnly = AutoMixEffectDsp()
        delayOnly.configure(sampleRate, 1)
        delayOnly.apply(delaySettings)
        for (index in 0 until 3_000) {
            val input = if (index == 0) 1f else 0f
            val expected = delayOnly.process(flangerOnly.process(input, 0), 0)
            assertEquals("frame $index", expected, combined.process(input, 0), 1e-5f)
        }
    }

    @Test
    fun tapeDelayRunsBeforeTheRemixReverb() {
        // TahoeDsp27 L472-491: the TapeDelay is before the remix AUReverb2, so the reference is
        // reverb(delay(x)); a delay after the reverb would not match.
        val delaySettings = AutoMixEffectSettings(
            tapeDelayOn = true,
            tapeDelayLevel = 1f,
            tapeDelayFeedback = 0.5f,
            beatsPerMinute = 120f,
        )
        val reverbSettings = AutoMixEffectSettings(
            reverbOn = true,
            reverbSend = 1f,
            reverbDry = 0f,
            reverbWet = 1f,
            reverbSeconds = 2f,
        )
        val combined = AutoMixEffectDsp()
        combined.configure(sampleRate, 1)
        combined.apply(
            delaySettings.copy(
                reverbOn = true,
                reverbSend = 1f,
                reverbDry = 0f,
                reverbWet = 1f,
                reverbSeconds = 2f,
            )
        )
        val delayOnly = AutoMixEffectDsp()
        delayOnly.configure(sampleRate, 1)
        delayOnly.apply(delaySettings)
        val reverbOnly = AutoMixEffectDsp()
        reverbOnly.configure(sampleRate, 1)
        reverbOnly.apply(reverbSettings)
        for (index in 0 until 3_000) {
            val input = if (index == 0) 1f else 0f
            val expected = reverbOnly.process(delayOnly.process(input, 0), 0)
            assertEquals("frame $index", expected, combined.process(input, 0), 1e-5f)
        }
    }

    @Test
    fun peakEqBoostsAtFcf1ByFcg1Db() {
        // AUFilter (TahoeDsp27 L239-244 / Biquad.configurePeak L694-704; Core27Check): Fcf1
        // 1000 Hz, Fcg1 6 dB, Fbw1 2 octaves -> ~2.0x at 1 kHz and ~flat at 100 Hz; 0 dB is the
        // identity.
        fun gainAt(frequency: Double, settings: AutoMixEffectSettings): Double {
            val dsp = AutoMixEffectDsp()
            dsp.configure(sampleRate, 1)
            dsp.apply(settings)
            val frames = sampleRate / 5
            var inputEnergy = 0.0
            var outputEnergy = 0.0
            for (index in 0 until frames) {
                val input = sin(2.0 * PI * frequency * index / sampleRate).toFloat()
                val output = dsp.process(input, 0)
                if (index >= frames / 2) {
                    inputEnergy += input * input.toDouble()
                    outputEnergy += output * output.toDouble()
                }
            }
            return sqrt(outputEnergy / inputEnergy)
        }
        val eq = AutoMixEffectSettings(peakEqHz = 1_000f, peakEqGainDb = 6f, peakEqBandwidthOctaves = 2f)
        val peak = gainAt(1_000.0, eq)
        assertTrue("6 dB peak at 1 kHz: " + peak, peak > 1.98 && peak < 2.01)
        val low = gainAt(100.0, eq)
        assertTrue("100 Hz mostly flat: " + low, low <= 1.05)
        val flat = gainAt(
            1_000.0,
            AutoMixEffectSettings(peakEqHz = 1_000f, peakEqGainDb = 0f, peakEqBandwidthOctaves = 2f),
        )
        assertEquals(1.0, flat, 1e-3)
    }

    @Test
    fun flushClearsTapeDelayAndPeakEqMemory() {
        val dsp = AutoMixEffectDsp()
        dsp.configure(sampleRate, 1)
        dsp.apply(
            AutoMixEffectSettings(
                tapeDelayOn = true,
                tapeDelayLevel = 1f,
                tapeDelayFeedback = 0.5f,
                peakEqHz = 1_000f,
                peakEqGainDb = 6f,
                peakEqBandwidthOctaves = 2f,
            )
        )
        // Charge both memories, flush, then silence must stay silent (no echo, no filter tail).
        dsp.process(1f, 0)
        dsp.flush()
        for (index in 0 until 20_000) {
            assertEquals("frame $index", 0f, dsp.process(0f, 0), 1e-6f)
        }
    }

    @Test
    fun effectProcessorEvaluatesAnArmedFilterScheduleEvery64FramesAtSongTime() {
        // Target TahoeDsp27.processSubBlock reconfigures its filters every 64 frames from the
        // block's song time. A single large Media3 buffer must produce the same output as a
        // 64-frame reference configured from the exact song-time ramps, including a high-pass
        // sweep that starts near Nyquist (the BM 8/9/12 click source when stepped per 20 ms).
        val ramps = listOf(
            ResolvedRamp("HI_PASS", "hp_cutoff_freq", 0.0, 8.0, 20_000.0, 10.0, Curve.EASE_OUT_2),
            ResolvedRamp("LOW_PASS", "lp_cutoff_freq", 0.0, 8.0, 1_200.0, 20_000.0, Curve.EASE_IN_4),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            outgoingRamps = ramps,
            incomingRamps = ramps,
        )
        val filterState = AutoMixFilterState()
        filterState.armSchedule(
            filters = filters,
            lane = filters.incoming,
            ramps = ramps,
            startMs = 0L,
            endMs = 8_000L,
        )
        val effectState = AutoMixEffectState()
        val processor = AutoMixEffectProcessor(effectState, filterState)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(
            AudioProcessor.StreamMetadata.Builder()
                .setPositionOffsetUs(0L)
                .build()
        )

        val frames = 4_800
        val input = FloatArray(frames * 2) { index ->
            val frame = index / 2
            (0.5 * sin(2.0 * PI * 440.0 * frame / sampleRate)).toFloat()
        }
        val buffer = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        input.forEach { buffer.putFloat(it) }
        buffer.flip()
        processor.queueInput(buffer)
        val output = processor.getOutput().order(ByteOrder.nativeOrder())
        val actual = FloatArray(frames * 2) { output.float }

        val reference = AutoMixFilterDsp()
        reference.configure(sampleRate, 2)
        val expected = FloatArray(frames * 2)
        var frame = 0
        while (frame < frames) {
            val chunk = minOf(64, frames - frame)
            val songMs = (frame + chunk / 2.0) * 1_000.0 / sampleRate
            reference.apply(autoMixFilterSettingsAtSongTime(ramps, songMs / 1_000.0))
            repeat(chunk) {
                expected[(frame + it) * 2] = reference.process(input[(frame + it) * 2], 0)
                expected[(frame + it) * 2 + 1] = reference.process(input[(frame + it) * 2 + 1], 1)
            }
            frame += chunk
        }
        for (index in actual.indices) {
            assertEquals("frame $index", expected[index], actual[index], 1e-5f)
        }
        // The sweep is active: a 20 kHz HP at the start and 1.2 kHz LP produce a clear change
        // versus bypass (interleaved frame 0 is zero for the sine input, so compare frame 1 left).
        assertTrue(abs(actual[2] - input[2]) > 1e-4f)
    }

    @Test
    fun effectProcessorBakesTheDsp27OutGainIntoPrebufferedPcm() {
        // CORE27 BeatMatched RECEIVE_MIXER out_gain runs inside TahoeDsp27 (held constant at the
        // 64-frame sub-block midpoint), not on the deck volume; a pre-buffered incoming lane
        // therefore already carries the opening 0 -> 1 gain instead of starting at unity.
        val ramps = listOf(
            ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 8.0, 0.0, 1.0, Curve.LINEAR),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            outgoingRamps = ramps,
            incomingRamps = ramps,
        )
        val filterState = AutoMixFilterState()
        filterState.armSchedule(
            filters = filters,
            lane = filters.incoming,
            ramps = ramps,
            startMs = 0L,
            endMs = 8_000L,
            outGainInDsp = true,
        )
        val processor = AutoMixEffectProcessor(AutoMixEffectState(), filterState)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.Builder().setPositionOffsetUs(0L).build())
        val frames = 4_800
        val buffer = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        repeat(frames) {
            buffer.putFloat(0.5f)
            buffer.putFloat(-0.5f)
        }
        buffer.flip()
        processor.queueInput(buffer)
        val output = processor.getOutput().order(ByteOrder.nativeOrder())
        var frame = 0
        while (frame < frames) {
            val chunk = minOf(64, frames - frame)
            val songMs = (frame + chunk / 2.0) * 1_000.0 / sampleRate
            val outGain = LaneExpander.evaluateParameter(ramps, "out_gain", songMs / 1_000.0, 1.0).toFloat()
            repeat(chunk) {
                assertEquals("L sample " + (frame + it), 0.5f * outGain, output.float, 1e-5f)
                assertEquals("R sample " + (frame + it), -0.5f * outGain, output.float, 1e-5f)
            }
            frame += chunk
        }
    }

    @Test
    fun effectProcessorRampsCore26OutGainPerFrameFromTheEndKey() {
        // CORE26 TahoeLaneDsp: filters at sub-block start, out_gain target at the sub-block end,
        // linear per-frame ramp from the previous gain. Reference implements that law on the same
        // 64-frame chunks; the first chunk starts at out_gain(songStart) = 0, not at unity.
        val ramps = listOf(
            ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 8.0, 0.0, 1.0, Curve.LINEAR),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            outgoingRamps = ramps,
            incomingRamps = ramps,
        )
        val filterState = AutoMixFilterState()
        filterState.armSchedule(
            filters = filters,
            lane = filters.incoming,
            ramps = ramps,
            startMs = 0L,
            endMs = 8_000L,
            outGainInDsp = true,
            gainRampPerFrame = true,
        )
        val processor = AutoMixEffectProcessor(AutoMixEffectState(), filterState)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.Builder().setPositionOffsetUs(0L).build())
        val frames = 4_800
        val buffer = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        repeat(frames) {
            buffer.putFloat(0.5f)
            buffer.putFloat(-0.5f)
        }
        buffer.flip()
        processor.queueInput(buffer)
        val output = processor.getOutput().order(ByteOrder.nativeOrder())

        var currentGain = LaneExpander.evaluateParameter(ramps, "out_gain", 0.0, 1.0).toFloat()
        var frame = 0
        while (frame < frames) {
            val chunk = minOf(64, frames - frame)
            val songEndMs = (frame + chunk) * 1_000.0 / sampleRate
            val endGain = LaneExpander.evaluateParameter(ramps, "out_gain", songEndMs / 1_000.0, 1.0).toFloat()
            val step = (endGain - currentGain) / chunk
            var gain = currentGain
            repeat(chunk) {
                assertEquals("L sample " + (frame + it), 0.5f * gain, output.float, 1e-5f)
                assertEquals("R sample " + (frame + it), -0.5f * gain, output.float, 1e-5f)
                gain += step
            }
            currentGain = endGain
            frame += chunk
        }
    }

    @Test
    fun cancelResetRampsTheBakedOutGainBackToUnityInsteadOfStepping() {
        // A cancelled BeatMatched transition has out_gain baked into the buffered PCM; after the
        // schedule is cleared, new PCM must not jump to unity. The processor recovers from the last
        // baked gain over 200 ms.
        val ramps = listOf(
            ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 8.0, 0.0, 1.0, Curve.LINEAR),
        )
        val filters = AutoMixStyleFilters(
            durationSeconds = 8.0,
            outgoing = AutoMixLaneFilter(),
            incoming = AutoMixLaneFilter(),
            outgoingRamps = ramps,
            incomingRamps = ramps,
        )
        val filterState = AutoMixFilterState()
        filterState.armSchedule(
            filters = filters,
            lane = filters.incoming,
            ramps = ramps,
            startMs = 0L,
            endMs = 8_000L,
            outGainInDsp = true,
        )
        val processor = AutoMixEffectProcessor(AutoMixEffectState(), filterState)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.Builder().setPositionOffsetUs(0L).build())

        fun feed(frames: Int): FloatArray {
            val buffer = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            repeat(frames) {
                buffer.putFloat(0.5f)
                buffer.putFloat(-0.5f)
            }
            buffer.flip()
            processor.queueInput(buffer)
            val output = processor.getOutput().order(ByteOrder.nativeOrder())
            return FloatArray(frames * 2) { output.float }
        }

        val before = feed(2_400) // 50 ms; baked gain is ~0.00625
        val lastBaked = before[before.size - 2]
        assertTrue("baked gain should still be small: " + lastBaked, lastBaked < 0.01f)

        filterState.reset(recoverOutGain = true)
        val recovery = feed(4_800) // first 100 ms of the 200 ms recovery
        val firstAfter = recovery[0]
        assertTrue("must not step to unity: " + firstAfter, firstAfter < 0.02f)
        assertTrue("recovery should rise: " + firstAfter, firstAfter >= lastBaked * 0.5f)

        val tail = feed(4_800) // recovery completes at 200 ms
        assertEquals("unity after recovery", 0.5f, tail[tail.size - 2], 1e-3f)
    }

    @Test
    fun auxDelayTapPositionIsEightTenthsSecondsAtEightKilohertz() {
        // P0-4(a) / Core27Check.verifyDynamicDelay geometry: 0.8 s * 8000 Hz = 6400 samples.
        val sr = 8_000
        val dsp = AutoMixEffectDsp()
        dsp.configure(sr, 2)
        dsp.apply(
            AutoMixEffectSettings(
                dryGain = 0f,
                wetGain = 1f,
                sendGain = 1f,
                delayDryWet = 1f,
                delaySeconds = 0.8f,
                delayFeedback = 0f,
                delayLowPassHz = 2_500f,
            )
        )
        val left = FloatArray(6_401)
        val right = FloatArray(6_401)
        val inFrame = FloatArray(2)
        val outFrame = FloatArray(2)
        for (index in 0 until 6_401) {
            inFrame[0] = if (index == 0) 1f else 0f
            inFrame[1] = inFrame[0]
            dsp.processFrame(inFrame, outFrame)
            left[index] = outFrame[0]
            right[index] = outFrame[1]
        }
        assertEquals("nothing at 6399 left", 0.0, left[6_399].toDouble(), 1e-6)
        assertEquals("nothing at 6399 right", 0.0, right[6_399].toDouble(), 1e-6)
        assertTrue("tap at 6400 left > 0: " + left[6_400], left[6_400] > 0f)
        assertEquals("raw tap amplitude at 6400", 1.0, left[6_400].toDouble(), 1e-4)
        assertEquals("raw tap amplitude right at 6400", 1.0, right[6_400].toDouble(), 1e-4)
    }

    @Test
    fun auxDelayWetMixUsesRawTapWhileFeedbackStaysLowPassDamped() {
        // P0-4(b) / D7-06 discriminator: LP cutoff 200 Hz would give only ~0.0258 on the first
        // sample of a one-pole LP impulse response, whereas the raw delay tap is 1.0.
        val base = AutoMixEffectSettings(
            dryGain = 0f,
            wetGain = 1f,
            sendGain = 1f,
            delayDryWet = 1f,
            delaySeconds = 0.1f, // 4800 frames at 48 kHz
            delayFeedback = 0f,
            delayLowPassHz = 200f,
        )
        val rawDsp = AutoMixEffectDsp()
        rawDsp.configure(sampleRate, 2)
        rawDsp.apply(base)
        val inFrame = FloatArray(2)
        val outFrame = FloatArray(2)
        val firstEcho = FloatArray(2)
        var sample4799 = 0f
        for (frame in 0..4_800) {
            inFrame[0] = if (frame == 0) 1f else 0f
            inFrame[1] = inFrame[0]
            rawDsp.processFrame(inFrame, outFrame)
            if (frame == 4_799) sample4799 = outFrame[0]
            if (frame == 4_800) {
                firstEcho[0] = outFrame[0]
                firstEcho[1] = outFrame[1]
            }
        }
        assertEquals(0f, sample4799, 1e-6f)
        assertEquals("wet mix reads un-LP'd raw delay tap L", 1.0f, firstEcho[0], 1e-4f)
        assertEquals("wet mix reads un-LP'd raw delay tap R", 1.0f, firstEcho[1], 1e-4f)

        // Feedback 0.5 with 200 Hz LP: second echo is damped by the feedback LP (first echo raw).
        val fbDsp = AutoMixEffectDsp()
        fbDsp.configure(sampleRate, 2)
        fbDsp.apply(base.copy(delayFeedback = 0.5f))
        var echo1 = 0f
        var echo2 = 0f
        for (frame in 0..9_600) {
            inFrame[0] = if (frame == 0) 1f else 0f
            inFrame[1] = inFrame[0]
            fbDsp.processFrame(inFrame, outFrame)
            if (frame == 4_800) echo1 = outFrame[0]
            if (frame == 9_600) echo2 = outFrame[0]
        }
        val lpAlpha = (1.0 - kotlin.math.exp(-2.0 * PI * 200.0 / sampleRate)).toFloat()
        assertEquals(1.0f, echo1, 1e-4f)
        assertTrue("second echo present but feedback-LP damped: $echo2", echo2 > 1e-3f && echo2 < 0.05f)
        // Ring value written at frame 4800 was LP output * 0.5 = lpAlpha * 0.5.
        assertEquals(lpAlpha * 0.5f, echo2, 1e-4f)
    }

    @Test
    fun gaterNoiseGainDependsOnNoiseLevelNotCutoff() {
        val gater = AutoMixGaterDsp()
        val sr = 48_000
        val noiseLevel = 0.5f
        val noiseCutoff = 0.5f
        val depth = 0.5f
        gater.apply(
            rateIndex = 7f,
            depth = depth,
            pulseWidth = 0.5f,
            noiseLevel = noiseLevel,
            noiseCutoff = noiseCutoff,
            beatsPerMinute = 120f,
            sampleRate = sr,
            on = true,
        )
        val expectedNoiseGain = 10.0.pow(3.0 * (noiseLevel - 1.0)).toFloat()
        val oldProductGain = 10.0.pow(3.0 * (noiseLevel * noiseCutoff - 1.0)).toFloat()
        val beatFrames = 60.0 * sr / 120.0
        val inc = 2.0 * PI / (REMIX_LFO_BEATS[7] * beatFrames)
        var phase = 0.0
        var seed = 0x13579BDF.toInt()
        var noiseLp = 0f
        for (frame in 0 until 64) {
            var x = seed
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            seed = x
            val noise = (x shr 8) * (1.0f / 8_388_608.0f)
            noiseLp += (noise - noiseLp) * noiseCutoff
            val open = ((sin(phase) - (-0.1)) / 0.2).coerceIn(0.0, 1.0)
            val gain = (1.0 - depth * (1.0 - open)).toFloat()
            val expected = noiseLp * expectedNoiseGain * gain
            val actual = gater.process(0f, 0)
            assertEquals("gater noise sample $frame", expected, actual, 1e-6f)
            phase += inc
            if (phase >= 2.0 * PI) phase -= 2.0 * PI
            gater.advance()
        }
        assertTrue(kotlin.math.abs(expectedNoiseGain - oldProductGain) > 0.01f)

        // Gate active follows rxGateOn (on): off produces exact dry even with depth/noise set.
        gater.apply(7f, 1f, 0.5f, 1f, 1f, 120f, sr, on = false)
        assertEquals(0.73f, gater.process(0.73f, 0), 0f)
    }

    @Test
    fun repeaterDryWetSmoothingUsesEightPointSevenMillisecondConstant() {
        val rep = AutoMixRepeaterDsp()
        rep.configure(sampleRate, 1)
        rep.apply(bpm = 120f, rate = 3f, mix = 1f, on = true)
        val alpha = (1.0 - kotlin.math.exp(-1.0 / (sampleRate * 0.0087))).toFloat()
        val alpha2ms = (1.0 - kotlin.math.exp(-1.0 / (sampleRate * 0.002))).toFloat()
        var refDry = 1f
        var refWet = 0f
        for (frame in 0 until 1_000) {
            refDry += alpha * (0f - refDry + 1e-10f)
            refWet += alpha * (1f - refWet + 1e-10f)
            if (kotlin.math.abs(0f - refDry) < 1e-5f) refDry = 0f
            if (kotlin.math.abs(1f - refWet) < 1e-5f) refWet = 1f
            rep.process(0f, 0)
            val (dry, wet) = rep.smoothedGains()
            assertEquals("dry smoother frame $frame", refDry, dry, 1e-6f)
            assertEquals("wet smoother frame $frame", refWet, wet, 1e-6f)
            if (frame == 0) {
                assertTrue("8.7 ms alpha ($wet) is much slower than old 2 ms ($alpha2ms)", wet < alpha2ms * 0.4f)
            }
        }
    }

    @Test
    fun repeaterWrapSpliceBlendsTowardHeadIdxNotFixedBufferZero() {
        // P1-7: loop head samples are non-uniform so buffer[headIdx] != buffer[0].
        val rep = AutoMixRepeaterDsp()
        rep.configure(sampleRate, 1)
        val bpm = 120f
        val rate = 3f // 1 beat = 24 000 frames
        val loopFrames = 24_000
        rep.apply(bpm, rate, 1f, true)

        fun captured(i: Int): Float = if (i < 120) 0.1f + i * 0.003f else 0.8f
        for (i in 0 until loopFrames) {
            assertEquals("capture passes live through $i", captured(i), rep.process(captured(i), 0), 1e-6f)
        }

        val xfade = minOf(loopFrames / 4, (sampleRate * 0.002).toInt())
        val remainList = listOf(48, 24, 1).sortedDescending() // positions ascending
        val outputs = HashMap<Int, Float>()
        val lastTarget = loopFrames - remainList.last()
        for (pos in 0..lastTarget) {
            val out = rep.process(0.123f, 0)
            for (remain in remainList) {
                if (pos == loopFrames - remain) outputs[remain] = out
            }
        }
        for (remain in remainList) {
            val headIdx = minOf(loopFrames - 1, xfade - remain)
            val w = (0.5 - 0.5 * kotlin.math.cos(PI * remain / xfade)).toFloat()
            val tailSample = captured(loopFrames - remain)
            val expected = tailSample * w + captured(headIdx) * (1f - w)
            val oldExpected = tailSample * w + captured(0) * (1f - w)
            val actual = outputs[remain]!!
            assertEquals("splice remain=$remain headIdx=$headIdx", expected, actual, 1e-4f)
            assertTrue(
                "test must discriminate headIdx from buffer[0] at remain=$remain: expected=$expected old=$oldExpected",
                kotlin.math.abs(expected - oldExpected) > 1e-2f,
            )
        }
    }

    @Test
    fun repeaterDynamicCapacityDoesNotTruncateFortyFiveBpmTwoBeatLoop() {
        // Core27Check 45 BPM 2-beat capacity vector: 8000 Hz, rate index 2 (2 beats) -> 21 333 frames.
        val sr = 8_000
        val rep = AutoMixRepeaterDsp()
        rep.configure(sr, 1)
        val bpm = 45f
        val rate = 2f
        val loopFrames = kotlin.math.round(2.0 * 60.0 * sr / bpm).toInt()
        assertEquals(21_333, loopFrames)
        rep.apply(bpm, rate, 1f, true)
        val total = loopFrames + 500
        var atTarget = 0f
        for (frame in 0 until total) {
            val input = if (frame in 100..119) 0.8f else 0f
            val out = rep.process(input, 0)
            if (frame == loopFrames + 110) atTarget = out
        }
        assertTrue("45 BPM 2-beat loop must replay without truncation, got $atTarget", atTarget >= 0.4f)
    }

    @Test
    fun core26GainScheduleSeedsGainImmediatelyWhenArmedAtNonZeroPosition() {
        // C26-15 / D7 gainSeeded: arming a new gain timeline after 128 processed frames starts
        // from the timeline gain at that position (0), not residual currentOutGain (1).
        val filterState = AutoMixFilterState()
        val processor = AutoMixEffectProcessor(AutoMixEffectState(), filterState)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.Builder().setPositionOffsetUs(0L).build())

        fun feed(frames: Int): FloatArray {
            val buffer = ByteBuffer.allocateDirect(frames * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            repeat(frames) { buffer.putFloat(1.0f) }
            buffer.flip()
            processor.queueInput(buffer)
            val output = processor.getOutput().order(ByteOrder.nativeOrder())
            return FloatArray(frames) { output.float }
        }
        feed(128)
        val startSec = 128.0 / sampleRate
        val ramps = listOf(
            ResolvedRamp("RECEIVE_MIXER", "out_gain", startSec, 1.0, 0.0, 1.0, Curve.LINEAR),
        )
        val emptyFilters = AutoMixStyleFilters(10.0, AutoMixLaneFilter(), AutoMixLaneFilter())
        filterState.armSchedule(
            filters = emptyFilters,
            lane = AutoMixLaneFilter(),
            ramps = ramps,
            startMs = 0L,
            endMs = 10_000L,
            outGainInDsp = true,
            gainRampPerFrame = true,
        )
        val out = feed(128)
        assertTrue("first sample must seed gain=0 at position 128, got " + out[0], kotlin.math.abs(out[0]) <= 1e-3f)
        processor.reset()
    }

    @Test
    fun core27OutGainAppliesAcrossStrictFilterWindowWithoutLegacyMargins() {
        // F3.4 / P2-1: Core27 applies schedule settings only when [blockStart, blockEnd] overlaps
        // [10 s, 20 s]; a block ending at 9.901 s or starting at 21 s is outside even though it
        // lies inside the old [9.85 s, 25 s] window.
        val ramps = listOf(
            ResolvedRamp("RECEIVE_MIXER", "out_gain", 0.0, 30.0, 0.5, 0.5, Curve.LINEAR),
        )
        val filters = AutoMixStyleFilters(30.0, AutoMixLaneFilter(), AutoMixLaneFilter())
        val filterState = AutoMixFilterState()
        filterState.armSchedule(
            filters = filters,
            lane = filters.outgoing,
            ramps = ramps,
            startMs = 10_000L,
            endMs = 20_000L,
            outGainInDsp = true,
            gainRampPerFrame = false,
        )
        val processor = AutoMixEffectProcessor(AutoMixEffectState(), filterState)
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))

        fun firstSampleAt(offsetUs: Long): Float {
            processor.flush(AudioProcessor.StreamMetadata.Builder().setPositionOffsetUs(offsetUs).build())
            val buffer = ByteBuffer.allocateDirect(64 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            repeat(64) { buffer.putFloat(1.0f) }
            buffer.flip()
            processor.queueInput(buffer)
            val output = processor.getOutput().order(ByteOrder.nativeOrder())
            val first = output.float
            output.clear()
            return first
        }

        // TahoeDsp27 applies out_gain at l * outGain for every sample by songSec, even when filters
        // are outside the strict window; filters remain bypassed there and non-out_gain ramps keep unity.
        assertEquals(0.5f, firstSampleAt(15_000_000L), 1e-5f) // inside [10, 20]
        assertEquals(0.5f, firstSampleAt(9_999_000L), 1e-5f) // [9999, 10000.333] overlaps 10 s
        assertEquals(0.5f, firstSampleAt(19_999_000L), 1e-5f) // [19999, 20000.333] overlaps 20 s
        assertEquals(0.5f, firstSampleAt(9_900_000L), 1e-5f) // outside window: out_gain still applies
        assertEquals(0.5f, firstSampleAt(21_000_000L), 1e-5f) // outside window: out_gain still applies
        assertEquals(0.5f, firstSampleAt(9_000_000L), 1e-5f) // far before window: ramp start value

        val noGainRamps = listOf(ResolvedRamp("HI_PASS", "Fcf1", 0.0, 30.0, 200.0, 200.0, Curve.LINEAR))
        filterState.armSchedule(
            filters = filters,
            lane = filters.outgoing,
            ramps = noGainRamps,
            startMs = 10_000L,
            endMs = 20_000L,
            outGainInDsp = true,
            gainRampPerFrame = false,
        )
        assertEquals(1.0f, firstSampleAt(9_000_000L), 1e-5f)
        assertEquals(1.0f, firstSampleAt(21_000_000L), 1e-5f)
        processor.reset()
    }

    @Test
    fun fadedOutOutgoingGainStaysAtZeroAfterScheduleEndOnBothCores() {
        for (perFrame in listOf(false, true)) {
            val ramps = listOf(
                ResolvedRamp("RECEIVE_MIXER", "out_gain", 10.0, 20.0, 1.0, 0.0, Curve.LINEAR),
            )
            val filters = AutoMixStyleFilters(
                durationSeconds = 10.0,
                outgoing = AutoMixLaneFilter(),
                incoming = AutoMixLaneFilter(),
                outgoingRamps = ramps,
                incomingRamps = ramps,
            )
            val filterState = AutoMixFilterState()
            filterState.armSchedule(
                filters = filters,
                lane = filters.outgoing,
                ramps = ramps,
                startMs = 10_000L,
                endMs = 20_000L,
                outGainInDsp = true,
                gainRampPerFrame = perFrame,
            )
            val processor = AutoMixEffectProcessor(AutoMixEffectState(), filterState)
            processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))

            fun gainAt(songMs: Long): Float {
                processor.flush(AudioProcessor.StreamMetadata.Builder().setPositionOffsetUs(songMs * 1_000L).build())
                val frames = 960
                val buffer = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
                repeat(frames) { buffer.putFloat(0.5f); buffer.putFloat(0.5f) }
                buffer.flip()
                processor.queueInput(buffer)
                val output = processor.getOutput().order(ByteOrder.nativeOrder())
                val arr = FloatArray(frames * 2)
                output.asFloatBuffer().get(arr)
                return arr.last() / 0.5f
            }

            assertEquals("mid ramp perFrame=" + perFrame, 0.5f, gainAt(15_000L), 0.02f)
            assertEquals("after end+50ms perFrame=" + perFrame, 0.0f, gainAt(20_050L), 0.01f)
            assertEquals("after end+300ms perFrame=" + perFrame, 0.0f, gainAt(20_300L), 0.01f)
            processor.reset()
        }
    }
}

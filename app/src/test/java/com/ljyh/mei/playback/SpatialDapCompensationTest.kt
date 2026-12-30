package com.ljyh.mei.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialDapCompensationTest {
    private val nonSpatialPlaying = listOf(TrackSpatialSnapshot(playing = true, spatialEligible = false))
    private val spatialPlaying = listOf(TrackSpatialSnapshot(playing = true, spatialEligible = true))
    private val pausedTrack = listOf(TrackSpatialSnapshot(playing = false, spatialEligible = false))
    private val noTracks = emptyList<TrackSpatialSnapshot>()

    @Test fun noCompensationWithoutSpatializerActivation() {
        val model = SpatialDapCompensationModel(2)
        val gains = model.update(10_000L, enabled = true, slotTracks = listOf(nonSpatialPlaying, nonSpatialPlaying))
        assertFalse(model.forceEnabled)
        assertEquals(1f, gains[0])
        assertEquals(1f, gains[1])
    }

    @Test fun spatialTrackActivatesCompensationOnlyOnNonSpatialSlotImmediately() {
        val model = SpatialDapCompensationModel(2)
        // Slot 0 = non-Atmos (NEVER) outgoing, slot 1 = Atmos (AUTO) incoming
        val gains = model.update(1_000L, enabled = true, slotTracks = listOf(nonSpatialPlaying, spatialPlaying))
        assertTrue(model.forceEnabled)
        assertEquals(SpatialDapCompensationMath.COMPENSATION_GAIN, gains[0], 1e-5f)
        assertEquals(1f, gains[1], 1e-5f) // Atmos slot itself is never boosted
        // +4 dB is ~1.585x linear amplitude
        assertEquals(1.584893f, SpatialDapCompensationMath.COMPENSATION_GAIN, 1e-4f)
    }

    @Test fun releasesExactlyAfter2000MsHoldAndCancelsIfSpatialResumesWithinWindow() {
        val model = SpatialDapCompensationModel(2)
        model.update(1_000L, enabled = true, slotTracks = listOf(nonSpatialPlaying, spatialPlaying))
        // Atmos outgoing pauses at t=1500ms (playState becomes non-playing)
        var gains = model.update(1_500L, enabled = true, slotTracks = listOf(nonSpatialPlaying, noTracks))
        assertTrue(model.forceEnabled) // still inside 2s hold
        assertEquals(SpatialDapCompensationMath.COMPENSATION_GAIN, gains[0], 1e-5f)

        // At t=3499ms (1999ms after last active at 1500ms) still held
        gains = model.update(2_999L, enabled = true, slotTracks = listOf(nonSpatialPlaying, noTracks))
        assertTrue(model.forceEnabled)

        // At t=3500ms (2000ms elapsed) releases back to unity
        gains = model.update(3_000L, enabled = true, slotTracks = listOf(nonSpatialPlaying, noTracks))
        assertFalse(model.forceEnabled)
        assertEquals(1f, gains[0], 0f)

        // Re-activate and interrupt hold window with another spatial track start
        model.update(5_000L, enabled = true, slotTracks = listOf(nonSpatialPlaying, spatialPlaying))
        model.update(5_100L, enabled = true, slotTracks = listOf(nonSpatialPlaying, noTracks)) // pause at 5100
        model.update(6_800L, enabled = true, slotTracks = listOf(nonSpatialPlaying, spatialPlaying)) // resumed at 6800 (<7100)
        gains = model.update(7_300L, enabled = true, slotTracks = listOf(nonSpatialPlaying, noTracks))
        assertTrue(model.forceEnabled) // timer restarted from 6800 -> 8800
        gains = model.update(8_801L, enabled = true, slotTracks = listOf(nonSpatialPlaying, noTracks))
        assertFalse(model.forceEnabled)
    }

    @Test fun switchDisabledOrTrackNonNeverFlagHandlesPrePromotionNeverTracksCorrectly() {
        val model = SpatialDapCompensationModel(2)
        // Track created with NEVER spatialization behavior (like 467969 at 14:30:03.872 on io 21, flags 0x8800)
        // does not count as spatialEligible and therefore does not keep Spatializer active.
        val gains = model.update(0L, enabled = true, slotTracks = listOf(nonSpatialPlaying, nonSpatialPlaying))
        assertFalse(model.forceEnabled)
        assertEquals(1f, gains[0])
        assertEquals(1f, gains[1])

        // With enabled=false preference, compensation is off even while Spatializer is force-enabled.
        val off = model.update(10L, enabled = false, slotTracks = listOf(nonSpatialPlaying, spatialPlaying))
        assertEquals(1f, off[0])
        assertEquals(1f, off[1])
        assertTrue(pausedTrack.none { it.playing })
    }

    @Test fun softKneeNeverExceedsCeilingAndIsContinuousAtKneeStart() {
        assertEquals(0.7f, SpatialDapCompensationMath.softKnee(0.7f), 1e-6f)
        assertTrue(kotlin.math.abs(SpatialDapCompensationMath.softKnee(0.7001f) - SpatialDapCompensationMath.softKnee(0.6999f)) < 0.001f)
        assertEquals(0.5f, SpatialDapCompensationMath.softKnee(0.5f), 0f)
        for (x in listOf(0.7f, 0.8f, 1.0f, 1.3f, 2.0f, 10f)) {
            assertTrue(SpatialDapCompensationMath.softKnee(x) <= 0.99f)
            assertTrue(SpatialDapCompensationMath.softKnee(x) >= 0.69f)
            assertEquals(-SpatialDapCompensationMath.softKnee(x), SpatialDapCompensationMath.softKnee(-x), 1e-6f)
        }
    }

    private fun SpatialDapCompensationMath.KNEE_CHECK(): Pair<Float, Float> {
        // continuity check at 0.70: softKnee(0.6999) vs softKnee(0.7001)
        return softKnee(0.699f) to softKnee(0.701f)
    }

    @Test fun processorScalesPcm16ByFourDbWhenCompensatingAndIsByteExactAtUnity() {
        var gain = 1f
        val proc = SpatialDapGainCompProcessor { gain }
        proc.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        val pcm = ShortArray(2000) { ((it * 31) % 12000 - 6000).toShort() }
        assertTrue(pcm.contentEquals(runPcm16(proc, pcm)))

        gain = SpatialDapCompensationMath.COMPENSATION_GAIN
        proc.flush()
        val out = runPcm16(proc, pcm)
        assertEquals((pcm[0] * SpatialDapCompensationMath.COMPENSATION_GAIN).toInt().toShort(), out[0])
        assertTrue(out.all { it in -32767..32767 })
    }

    @Test fun processorRampsSmoothlyAndSoftLimitsLoudPeaksUnderBoost() {
        var gain = 1f
        val proc = SpatialDapGainCompProcessor { gain }
        proc.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        proc.flush()
        gain = SpatialDapCompensationMath.COMPENSATION_GAIN

        // Feed loud signal (0.9 peak -> *1.585 = 1.42 would hard-clip without soft knee).
        val loud = FloatArray(48_000 * 2) { 0.9f }
        val out = runFloat(proc, loud)
        assertTrue(out.all { it.isFinite() && kotlin.math.abs(it) <= 1.0f })
        // Tail after 20ms ramp is > 0.9 (actual boost preserved on loud signal, not crushed to 0).
        assertTrue(out.last() > 0.98f)
        // Frame-by-frame ramp progresses monotonically in channel 0
        var prev = out[0]
        for (frame in 1 until 600) {
            assertTrue(out[frame * 2] >= prev - 1e-6f)
            prev = out[frame * 2]
        }
    }

    private fun runPcm16(proc: SpatialDapGainCompProcessor, input: ShortArray): ShortArray {
        val buf = ByteBuffer.allocateDirect(input.size * 2).order(ByteOrder.nativeOrder())
        buf.asShortBuffer().put(input)
        buf.limit(input.size * 2).position(0)
        proc.queueInput(buf)
        val out = ByteBuffer.allocate(input.size * 2).order(ByteOrder.nativeOrder())
        while (true) {
            val o = proc.output
            if (!o.hasRemaining()) break
            out.put(o)
        }
        out.flip()
        val res = ShortArray(input.size)
        out.asShortBuffer().get(res)
        return res
    }

    private fun runFloat(proc: SpatialDapGainCompProcessor, input: FloatArray): FloatArray {
        val buf = ByteBuffer.allocateDirect(input.size * 4).order(ByteOrder.nativeOrder())
        buf.asFloatBuffer().put(input)
        buf.limit(input.size * 4).position(0)
        proc.queueInput(buf)
        val outBytes = ByteArray(input.size * 4)
        var written = 0
        while (true) {
            val o = proc.output
            val n = o.remaining()
            if (n == 0) break
            val chunk = ByteArray(n)
            o.get(chunk)
            System.arraycopy(chunk, 0, outBytes, written, n)
            written += n
        }
        val bb = ByteBuffer.wrap(outBytes, 0, written).order(ByteOrder.nativeOrder())
        return FloatArray(written / 4) { bb.float }
    }
}

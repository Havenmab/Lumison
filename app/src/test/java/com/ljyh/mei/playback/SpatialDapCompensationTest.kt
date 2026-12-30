package com.ljyh.mei.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialDapCompensationTest {

    @Test fun noForceNoCompensation() {
        val timer = SpatializerHoldTimer()
        assertFalse(timer.update(10_000L, anySpatialActive = false))
        assertEquals(1f, SpatialDapCompensationMath.targetGain(timer.forceEnabled, slotNonSpatial = true))
    }

    @Test fun nonSpatialOnlyGetsCompensationWhileForceEnabled() {
        assertEquals(1f, SpatialDapCompensationMath.targetGain(forceEnabled = false, slotNonSpatial = true))
        assertEquals(1f, SpatialDapCompensationMath.targetGain(forceEnabled = true, slotNonSpatial = false))
        assertEquals(SpatialDapCompensationMath.COMPENSATION_GAIN,
            SpatialDapCompensationMath.targetGain(forceEnabled = true, slotNonSpatial = true))
        assertEquals(1.584893f, SpatialDapCompensationMath.COMPENSATION_GAIN, 1e-4f)
    }

    @Test fun releasesExactlyAfter2000MsHoldAndCancelsIfSpatialResumes() {
        val timer = SpatializerHoldTimer()
        assertTrue(timer.update(1_000L, true))
        // Stops being active at t=1500; last seen active poll was t=1000 -> release at t=3000
        assertTrue(timer.update(1_500L, false))
        assertTrue(timer.update(2_999L, false))
        assertFalse(timer.update(3_000L, false))

        timer.update(5_000L, true)
        assertTrue(timer.update(5_100L, false))
        assertTrue(timer.update(6_800L, true)) // resumed before 2000 ms expired
        assertTrue(timer.update(8_700L, false))
        assertFalse(timer.update(8_801L, false))
    }

    @Test fun smoothStepIsContinuousMonotonicAndHasZeroSlopeAtEnds() {
        assertEquals(0f, SpatialDapCompensationMath.smoothStep(0f), 0f)
        assertEquals(1f, SpatialDapCompensationMath.smoothStep(1f), 0f)
        assertEquals(0.5f, SpatialDapCompensationMath.smoothStep(0.5f), 1e-6f)
        var prev = -1f
        for (i in 0..1000) {
            val v = SpatialDapCompensationMath.smoothStep(i / 1000f)
            assertTrue(v in 0f..1f && v >= prev)
            prev = v
        }
        // Near 0 and 1 change is quadratic (tiny steps), not linear
        assertTrue(SpatialDapCompensationMath.smoothStep(0.01f) < 0.001f)
        assertTrue(SpatialDapCompensationMath.smoothStep(0.99f) > 0.999f)
    }

    @Test fun softKneeBoundedAndSymmetric() {
        assertEquals(0.7f, SpatialDapCompensationMath.softKnee(0.7f), 1e-6f)
        assertEquals(0.5f, SpatialDapCompensationMath.softKnee(0.5f), 0f)
        for (x in listOf(0.7f, 0.8f, 1.0f, 1.3f, 2.0f, 10f)) {
            assertTrue(SpatialDapCompensationMath.softKnee(x) <= 0.99f)
            assertEquals(-SpatialDapCompensationMath.softKnee(x), SpatialDapCompensationMath.softKnee(-x), 1e-6f)
        }
    }

    @Test fun processorUsesSharedStateHolderWithoutLambda() {
        val state = SpatialDapGainState(1f)
        val proc = SpatialDapGainCompProcessor(state)
        proc.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        val pcm = ShortArray(2000) { ((it * 31) % 12000 - 6000).toShort() }
        assertTrue(pcm.contentEquals(runPcm16(proc, pcm)))

        state.targetGain = SpatialDapCompensationMath.COMPENSATION_GAIN
        proc.flush()
        val out = runPcm16(proc, pcm)
        assertEquals((pcm[0] * SpatialDapCompensationMath.COMPENSATION_GAIN).toInt().toShort(), out[0])
    }

    @Test fun releaseRampIsSmoothWithNoSuddenStep() {
        val state = SpatialDapGainState(1f)
        val proc = SpatialDapGainCompProcessor(state)
        proc.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        state.targetGain = SpatialDapCompensationMath.COMPENSATION_GAIN
        proc.flush()

        // During release, max per-frame change stays small (smooth 250 ms S-curve, no jump).
        state.targetGain = 1f
        val out = runFloat(proc, FloatArray(48_000 * 2) { 0.3f })
        var prev = out[0]
        for (frame in 1 until (48_000 * 0.5).toInt()) {
            val cur = out[frame * 2]
            assertTrue(abs(cur - prev) < 0.01f)
            assertTrue(cur in 0.299f..0.48f)
            prev = cur
        }
        assertEquals(0.3f, out[48_000], 1e-5f) // fully back to unity after ramp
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

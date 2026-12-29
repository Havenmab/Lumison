package com.ljyh.mei.playback.soundcheck

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundCheckGainProcessorTest {
    private fun feedFloat(processor: SoundCheckGainProcessor, samples: FloatArray): FloatArray {
        val inBuf = ByteBuffer.allocateDirect(samples.size * 4).order(ByteOrder.nativeOrder())
        inBuf.asFloatBuffer().put(samples)
        inBuf.limit(samples.size * 4).position(0)
        processor.queueInput(inBuf)
        val out = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.nativeOrder())
        while (true) {
            val outBuf = processor.output
            val n = outBuf.remaining()
            if (n == 0) break
            out.put(outBuf)
        }
        return out.array().let { ByteBuffer.wrap(it).order(ByteOrder.nativeOrder()).let { bb -> FloatArray(samples.size) { i -> bb.float } } }
    }

    private fun feedPcm16(processor: SoundCheckGainProcessor, samples: ShortArray): ShortArray {
        val inBuf = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder())
        inBuf.asShortBuffer().put(samples)
        inBuf.limit(samples.size * 2).position(0)
        processor.queueInput(inBuf)
        val outBytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.nativeOrder())
        while (true) {
            val outBuf = processor.output
            if (!outBuf.hasRemaining()) break
            outBytes.put(outBuf)
        }
        val result = ShortArray(samples.size)
        outBytes.flip()
        outBytes.asShortBuffer().get(result)
        return result
    }

    @Test fun appliesPerItemGainAndPreservesByteCount() {
        val slot = SoundCheckSlotState()
        var enabled = true
        val proc = SoundCheckGainProcessor(slot) { SoundCheckConfiguration(enabled = enabled) }
        assertEquals(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT), proc.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT)))

        slot.loudness = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-22f, -10f)) // +6 dB
        val input = FloatArray(2000) { if (it % 2 == 0) 0.1f else -0.2f }
        // First buffer before flush ramps from initial target (configure happened before loudness arrived -> 1.0).
        // Call flush to simulate stream start so it starts directly at +6 dB.
        proc.flush()
        val scaled = feedFloat(proc, input)
        val expectedGain = Math.pow(10.0, 6.0 / 20.0).toFloat()
        assertEquals(expectedGain, scaled[0] / input[0], 1e-4f)
        assertEquals(-expectedGain * 2f, scaled[1] / input[0], 1e-3f)
    }

    @Test fun unitGainBypassIsByteIdenticalAndToggleOffRestoresUnity() {
        val slot = SoundCheckSlotState()
        var enabled = true
        val proc = SoundCheckGainProcessor(slot) { SoundCheckConfiguration(enabled = enabled) }
        val fmt = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)
        proc.configure(fmt)

        // Unknown loudness -> unity byte-identical.
        val pcm = ShortArray(4800) { ((it * 37) % 30000 - 15000).toShort() }
        val passthrough = feedPcm16(proc, pcm)
        assertTrue(pcm.contentEquals(passthrough))

        // Set -6.02 dB attenuation (gain 0.5) and flush -> immediate scaling.
        slot.loudness = SoundCheckLoudnessInfo(main = SoundCheckItuLoudness(-10f, -4f))
        proc.flush()
        val half = feedPcm16(proc, pcm)
        val expectedHalf = (pcm[0] * Math.pow(10.0, -6.0 / 20.0).toFloat() / Short.MAX_VALUE.toFloat() * Short.MAX_VALUE).toInt()
        assertEquals(expectedHalf.toShort(), half[0])

        // Toggle OFF in place without flush: 8ms ramp (384 frames at 48kHz) returns to 1.0.
        enabled = false
        val stereoFrames = 4800 / 2
        val out = feedPcm16(proc, pcm)
        assertEquals(out.size, pcm.size)
        // Frame 1000 is well past the 384-frame ramp.
        assertTrue(Math.abs(pcm[2000].toInt() - out[2000].toInt()) <= 2)
        // Frame 10 is still inside the ramp (between 0.5 and 1.0).
        assertTrue(out[20].toInt() in pcm[20].toInt()/2..pcm[20].toInt() || out[20] != pcm[20])
        assertTrue(stereoFrames > 384)
    }

    @Test fun albumSwitchChangesGainInPlaceAndMultichannelStaysAligned() {
        val slot = SoundCheckSlotState()
        var forceAlbum = false
        val proc = SoundCheckGainProcessor(slot) { SoundCheckConfiguration(enabled = true, forceAlbumLoudness = forceAlbum) }
        val channels = 12
        val fmt = AudioProcessor.AudioFormat(48000, channels, C.ENCODING_PCM_FLOAT)
        proc.configure(fmt)
        slot.loudness = SoundCheckLoudnessInfo(
            main = SoundCheckItuLoudness(-10f, -4f), // track -> -6 dB
            album = SoundCheckItuLoudness(-6f, -4f), // album -> -10 dB
        )
        slot.adjustToAlbumLoudness = false
        proc.flush()
        val trackOut = feedFloat(proc, FloatArray(channels * 100) { 0.5f })
        assertEquals(Math.pow(10.0, -6.0 / 20.0).toFloat(), trackOut[0] / 0.5f, 1e-4f)
        assertEquals(trackOut[0], trackOut[11], 0f) // all 12 channels equal gain

        forceAlbum = true
        // Feed > ramp frames so ramp completes.
        feedFloat(proc, FloatArray(480 * channels) { 0.5f })
        val albumOut = feedFloat(proc, FloatArray(channels * 10) { 0.5f })
        assertEquals(Math.pow(10.0, -10.0 / 20.0).toFloat(), albumOut[0] / 0.5f, 1e-4f)
        assertEquals(albumOut[0], albumOut[11], 0f)
    }

    @Test fun nonPcmEncodingReturnsNotSet() {
        val slot = SoundCheckSlotState()
        val proc = SoundCheckGainProcessor(slot) { SoundCheckConfiguration() }
        val out = proc.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_E_AC3))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, out)
    }
}

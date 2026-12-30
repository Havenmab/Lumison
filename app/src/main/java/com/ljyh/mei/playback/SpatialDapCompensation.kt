package com.ljyh.mei.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.tanh

/**
 * Pure-JVM model of the compensation for the system's non-spatialized output DAP gain cut.
 *
 * Verified against root logcat on HyperOS (Dolby DAP `DlbDap2Process` on `deep_buffer` `io 21`):
 *  - While system Spatializer is force-enabled by a spatializable track, the non-spatialized output's
 *    global DAP gets `set system gain: 0` (`vol = 0`). While Spatializer is OFF it gets `vol = 64` (+4 dB).
 *  - DAP `vol` (`dap_cpdp_system_gain_set`) uses 1/16 dB units (`FRAC_BITS = 4u`), so 64 -> 0 is a 4 dB cut.
 *  - System `forceEnable` turns ON immediately when a spatial track is active and turns OFF ~2000 ms
 *    after the last spatial track stops being active.
 */
internal object SpatialDapCompensationMath {
    /** Release hold after last spatial track stops, matching system force-spatializer release. */
    const val RELEASE_HOLD_MS = 2_000L

    /** +4 dB linear gain that restores `vol = 64` (+4 dB) while system DAP `vol` is at 0. */
    const val COMPENSATION_GAIN = 1.5848932f

    private const val KNEE_START = 0.70f
    private const val KNEE_CEIL = 0.99f
    private const val KNEE_SPAN = KNEE_CEIL - KNEE_START

    fun softKnee(sample: Float): Float {
        val magnitude = if (sample < 0f) -sample else sample
        if (magnitude <= KNEE_START) return sample
        val ratio = (magnitude - KNEE_START) / KNEE_SPAN
        val shaped = KNEE_START + KNEE_SPAN * tanh(ratio.toDouble()).toFloat()
        return if (sample < 0f) -shaped else shaped
    }

    /** Smoothstep (S-curve): zero slope at both ends avoids corner transients at ramp boundaries. */
    fun smoothStep(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return p * p * (3f - 2f * p)
    }

    fun targetGain(forceEnabled: Boolean, slotNonSpatial: Boolean): Float =
        if (forceEnabled && slotNonSpatial) COMPENSATION_GAIN else 1f
}

/** Mirrors system Spatializer force-enable hold with zero per-tick heap allocation. */
internal class SpatializerHoldTimer(private val holdMs: Long = SpatialDapCompensationMath.RELEASE_HOLD_MS) {
    var forceEnabled: Boolean = false
        private set
    private var lastSpatialActiveMs: Long = Long.MIN_VALUE / 2

    fun update(nowMs: Long, anySpatialActive: Boolean): Boolean {
        if (anySpatialActive) {
            lastSpatialActiveMs = nowMs
            forceEnabled = true
        } else if (nowMs - lastSpatialActiveMs >= holdMs) {
            forceEnabled = false
        }
        return forceEnabled
    }
}

/** Shared lock-free gain target holder (mutable Float field avoids boxed Float allocations). */
class SpatialDapGainState(@Volatile var targetGain: Float = 1f)

/**
 * Per-deck PCM gain stage restoring the 4 dB cut the system applies to non-spatialized output DAP
 * while Spatializer is active. Unity is byte-exact passthrough; changes ramp per sample with an
 * S-curve ([SpatialDapCompensationMath.smoothStep]) with no flush, seek or AudioTrack rebuild.
 */
class SpatialDapGainCompProcessor(
    private val gainState: SpatialDapGainState,
) : BaseAudioProcessor() {
    private var sampleRate = 48_000
    private var channelCount = 2
    private var encoding = C.ENCODING_INVALID
    private var frameBytes = 4

    private var currentGain = 1f
    private var targetGain = 1f
    private var rampStartGain = 1f
    private var rampFramesTotal = 1
    private var rampFramesLeft = 0
    private var rampIsRelease = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding
        val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        frameBytes = bytesPerSample * channelCount
        val initial = sanitizeTarget(gainState.targetGain)
        currentGain = initial
        targetGain = initial
        rampStartGain = initial
        rampFramesLeft = 0
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        refreshTarget()

        val output = replaceOutputBuffer(inputBuffer.remaining()).order(ByteOrder.nativeOrder())
        inputBuffer.order(ByteOrder.nativeOrder())

        if (rampFramesLeft == 0 && currentGain == 1f && targetGain == 1f) {
            output.put(inputBuffer)
            output.flip()
            return
        }

        val frames = if (frameBytes > 0) inputBuffer.remaining() / frameBytes else 0
        if (encoding == C.ENCODING_PCM_FLOAT) {
            repeat(frames) {
                val gain = nextFrameGain()
                val kneeWeight = kneeWeightFor(gain)
                repeat(channelCount) {
                    val scaled = inputBuffer.float * gain
                    output.putFloat(applyKneeBlend(scaled, kneeWeight).coerceIn(-1f, 1f))
                }
            }
        } else {
            repeat(frames) {
                val gain = nextFrameGain()
                val kneeWeight = kneeWeightFor(gain)
                repeat(channelCount) {
                    val sample = inputBuffer.short / Short.MAX_VALUE.toFloat()
                    val scaled = sample * gain
                    val rendered = applyKneeBlend(scaled, kneeWeight)
                    output.putShort((rendered.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
                }
            }
        }
        while (inputBuffer.hasRemaining()) output.put(inputBuffer.get())
        output.flip()
    }

    override fun onFlush() {
        val target = sanitizeTarget(gainState.targetGain)
        currentGain = target
        targetGain = target
        rampStartGain = target
        rampFramesLeft = 0
    }

    override fun onReset() {
        sampleRate = 48_000
        channelCount = 2
        encoding = C.ENCODING_INVALID
        frameBytes = 4
        currentGain = 1f
        targetGain = 1f
        rampStartGain = 1f
        rampFramesTotal = 1
        rampFramesLeft = 0
        rampIsRelease = false
    }

    private fun refreshTarget() {
        val newTarget = sanitizeTarget(gainState.targetGain)
        if (newTarget != targetGain) {
            rampStartGain = currentGain
            targetGain = newTarget
            rampIsRelease = newTarget < currentGain
            val durationMs = if (rampIsRelease) RELEASE_RAMP_MS else ATTACK_RAMP_MS
            rampFramesTotal = (sampleRate.toLong() * durationMs / 1_000L).toInt().coerceAtLeast(1)
            rampFramesLeft = rampFramesTotal
        }
    }

    private fun nextFrameGain(): Float {
        if (rampFramesLeft > 0) {
            rampFramesLeft--
            currentGain = if (rampFramesLeft == 0) {
                targetGain
            } else {
                val progress = 1f - rampFramesLeft.toFloat() / rampFramesTotal
                rampStartGain + (targetGain - rampStartGain) * SpatialDapCompensationMath.smoothStep(progress)
            }
        } else {
            currentGain = targetGain
        }
        return currentGain
    }

    private fun kneeWeightFor(gain: Float): Float =
        ((gain - 1f) / (SpatialDapCompensationMath.COMPENSATION_GAIN - 1f)).coerceIn(0f, 1f)

    private fun applyKneeBlend(scaled: Float, kneeWeight: Float): Float {
        if (kneeWeight <= 0f) return scaled
        return scaled + kneeWeight * (SpatialDapCompensationMath.softKnee(scaled) - scaled)
    }

    private fun sanitizeTarget(raw: Float): Float =
        if (raw.isFinite() && raw >= 1f && raw <= 2f) raw else 1f

    companion object {
        /** Fast but smooth engagement (~50 ms S-curve). */
        const val ATTACK_RAMP_MS = 50L

        /** Gentle 250 ms release glide that blends with DAP's parameter crossfade. */
        const val RELEASE_RAMP_MS = 250L
    }
}
